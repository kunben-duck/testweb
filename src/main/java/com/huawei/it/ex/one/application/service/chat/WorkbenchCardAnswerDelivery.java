/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.args;

import com.huawei.it.ex.one.application.integration.conversation.ChatInteractionRequestRepository;
import com.huawei.it.ex.one.application.integration.conversation.ChatRunRepository;
import com.huawei.it.ex.one.application.integration.notification.UserNotificationPublisher;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchCardAnswerStore;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchCardAnswers;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.notification.UserNotification;
import com.huawei.it.ex.one.domain.notification.UserNotificationRecipient;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** Never take a session lock in a task writer. Deliver each coalesced change in its own short transaction. */
@Service
@ConditionalOnProperty(prefix = "financeex.workbench", name = "enabled", havingValue = "true")
public class WorkbenchCardAnswerDelivery {
    private static final AppLogger LOG = AppLoggerFactory.getLogger(WorkbenchCardAnswerDelivery.class);
    private final WorkbenchCardAnswerStore store;
    private final WorkbenchCardAnswers cards;
    private final SessionApplicationService sessions;
    private final ChatRunRepository runs;
    private final ChatInteractionRequestRepository interactions;
    private final UserNotificationPublisher notifications;
    private final TransactionTemplate tx;
    private final AtomicBoolean active = new AtomicBoolean();

    public WorkbenchCardAnswerDelivery(WorkbenchCardAnswerStore store, WorkbenchCardAnswers cards,
            SessionApplicationService sessions, ChatRunRepository runs, ChatInteractionRequestRepository interactions,
            UserNotificationPublisher notifications, PlatformTransactionManager transactions) {
        this.store = store;
        this.cards = cards;
        this.sessions = sessions;
        this.runs = runs;
        this.interactions = interactions;
        this.notifications = notifications;
        this.tx = new TransactionTemplate(transactions);
    }

    @TransactionalEventListener
    public void afterCommit(WorkbenchCardAnswers.Queued queued) {
        schedule();
    }

    @Scheduled(fixedDelayString = "${financeex.workbench.dispatch-interval:3000}")
    public void schedule() {
        if (!active.compareAndSet(false, true)) return;
        Mono.fromRunnable(this::drain).subscribeOn(Schedulers.boundedElastic())
                .doFinally(signal -> active.set(false))
                .subscribe(ignored -> { }, ex -> LOG.warn("Workbench answer scan failed: {}", ex.getClass().getSimpleName()));
    }

    public void drain() {
        for (var candidate : store.dueAnswers(args("now", Instant.now()))) {
            var key = new HashMap<>(candidate);
            key.put("now", Instant.now());
            try {
                tx.executeWithoutResult(ignored -> deliver(key));
            } catch (RuntimeException ex) {
                LOG.warn("Workbench answer delivery failed: {}", ex.getClass().getSimpleName());
                defer(key, 30);
            }
        }
    }

    private void deliver(Map<String, Object> key) {
        String tenant = (String) key.get("tenant_id");
        String user = (String) key.get("user_id");
        String sessionId = (String) key.get("session_id");
        ChatSession session = tenant == null ? null : sessions.lockSessionForAsyncTerminal(tenant, user, sessionId);
        var row = store.lockAnswer(key);
        if (row == null) return;
        String message = (String) row.get("message_id");
        if (session == null || "DELETED".equals(session.status())) {
            finish(key, message, null);
            return;
        }
        var snapshot = cards.snapshot(key);
        if (Objects.equals(snapshot.hash(), row.get("view_hash"))) {
            finish(key, message, snapshot.hash());
            return;
        }
        if (message == null) {
            if (runs.findActiveBySession(tenant, user, sessionId).isPresent()
                    || interactions.findWaitingBySession(tenant, user, sessionId).isPresent()) {
                defer(key, 5);
                return;
            }
            var reference = key.get("group_id") == null ? WorkbenchCardAnswers.reference() : WorkbenchCardAnswers.groupReference();
            message = sessions.saveAssistantMessage(new AssistantMessageSaveCommand(tenant, user, session,
                    "", null, session.currentLeafMessageId(), null, List.of(reference),
                    null, null, false, session.channel())).id();
        }
        key.put("messageId", message);
        key.put("payloadJson", snapshot.payloadJson());
        if (store.replaceAnswerPayload(key) != 1) throw new IllegalStateException("Private answer Part missing");
        finish(key, message, snapshot.hash());
        notifications.publish(new UserNotificationRecipient(tenant, user),
                new UserNotification(WorkbenchCardAnswers.UPDATED, Map.of("sessionId", sessionId, "messageId", message)));
    }

    private void finish(Map<String, Object> key, String message, String hash) {
        key.put("messageId", message);
        key.put("viewHash", hash);
        if (store.finishAnswer(key) != 1) throw new IllegalStateException("Workbench answer association missing");
    }

    private void defer(Map<String, Object> key, int seconds) {
        key.put("retryAt", Instant.now().plusSeconds(seconds));
        store.deferAnswer(key);
    }
}
