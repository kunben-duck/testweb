/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore.Acquisition;
import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore.Candidate;
import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore.Completion;
import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore.Due;
import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore.Stop;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Claim;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Result;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;

import jakarta.annotation.PreDestroy;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@ConditionalOnProperty(prefix = "financeex.workbench", name = {"enabled", "calendar.enabled"}, havingValue = "true")
public class WorkbenchCalendarScheduler {
    private static final AppLogger LOG = AppLoggerFactory.getLogger(WorkbenchCalendarScheduler.class);

    private final WorkbenchProperties workbench;
    private final WorkbenchCalendarProperties config;
    private final ScheduledActivityStore store;
    private final WorkbenchCalendarChatPort chat;
    private final TransactionTemplate transaction;
    private final String instance = UUID.randomUUID().toString();
    private final AtomicBoolean active = new AtomicBoolean();
    private volatile Disposable subscription;

    public WorkbenchCalendarScheduler(WorkbenchProperties workbench, WorkbenchCalendarProperties config,
            ScheduledActivityStore store, WorkbenchCalendarChatPort chat, PlatformTransactionManager transactions) {
        this.workbench = workbench;
        this.config = config;
        this.store = store;
        this.chat = chat;
        this.transaction = new TransactionTemplate(transactions);
    }

    @Scheduled(fixedDelayString = "#{@workbenchCalendarProperties.scanInterval.toMillis()}")
    public void scan() {
        if (!workbench.isEnabled() || !config.isEnabled() || !active.compareAndSet(false, true)) return;
        subscription = Mono.fromRunnable(this::runBatch).subscribeOn(Schedulers.boundedElastic())
                .doFinally(signal -> active.set(false))
                .subscribe(ignored -> { }, ex -> LOG.warn("Calendar scan failed: {}", ex.getClass().getSimpleName()));
    }

    @PreDestroy
    void close() {
        Disposable work = subscription;
        if (work != null) work.dispose();
    }

    void runBatch() {
        if (!workbench.isEnabled() || !config.isEnabled()) return;
        for (Candidate key : store.scan(config.getBatchSize())) {
            try {
                Claim claim = transaction.execute(status -> claim(key));
                if (claim != null) dispatch(claim);
            } catch (RuntimeException failure) {
                // A failed local commit is recovered by the next scan or lease expiry.
                // Database/adapter exception messages can contain the query or credentials.
                LOG.warn("Calendar scheduling failed. activityId={}, type={}", key.activityId(),
                        failure.getClass().getSimpleName());
            }
        }
    }

    private Claim claim(Candidate key) {
        Due row = store.lockDue(key);
        if (row == null) return null;
        boolean first = "PENDING".equals(row.dispatchStatus());
        Instant deadline = row.triggerAt().plus(config.getFirstSendGrace());

        // Any reference (even an incomplete pair) fences off all further chat starts.
        if (row.possiblySent()) return stop(key, "VERIFYING", "TASK_RESULT_UNCONFIRMED");
        if (row.dbNow().isAfter(deadline)) return stop(key, "MISSED", "FIRST_SEND_GRACE_EXPIRED");
        if (row.attemptCount() >= config.getMaxClaimAttempts()) return stop(key, "FAILED", "CLAIM_LIMIT");
        if (first != (row.triggerId() == null) || blank(row.taskDetail()) || blank(row.agentId())) {
            return stop(key, "FAILED", "INVALID_DISPATCH_SNAPSHOT");
        }

        String skill = row.dispatchSkillId();
        String source = null;
        if (first) {
            skill = workbench.getAgentSkillMappings().getOrDefault(key.tenantId(), Map.of()).get(row.agentId());
            if (skill != null) {
                source = "AGENT_MAPPING";
            } else {
                skill = row.creationChatSkillId();
                source = "CREATION_CHAT";
            }
        }
        if (blank(skill)) return stop(key, "FAILED", "MISSING_DISPATCH_SKILL");
        String trigger = first ? CalendarTriggerId.create() : row.triggerId();
        Acquisition acquisition = new Acquisition(key, first, trigger, skill, source, instance,
                row.dbNow().plus(config.getLeaseDuration()));
        if (store.acquire(acquisition) != 1) return null;
        return new Claim(key.tenantId(), key.appId(), key.activityId(), trigger, row.arrangerId(),
                row.delegationRef(), skill, row.taskDetail(), instance, row.leaseVersion() + 1, deadline);
    }

    private Claim stop(Candidate key, String status, String error) {
        store.stop(new Stop(key, status, error));
        return null;
    }

    private void dispatch(Claim claim) {
        Result result;
        if (blank(claim.arrangerUserId()) || blank(claim.delegationRef())) {
            result = Result.AUTH_REQUIRED;
        } else {
            try {
                result = chat.dispatch(claim);
            } catch (RuntimeException uncertain) {
                // Admission may have committed. Do not re-enter chat on an unknown outcome.
                result = Result.VERIFYING;
            }
        }
        if (result == null) result = Result.VERIFYING;
        switch (result) {
            case STALE_CLAIM -> { /* Only the current lease owner may write. */ }
            case ADMITTED -> finish(claim, "DISPATCHING", null, config.getResultTimeout().toMillis());
            case ALREADY_ADMITTED, VERIFYING -> finish(claim, "VERIFYING", "DISPATCH_UNCONFIRMED", 0);
            case AUTH_REQUIRED -> finish(claim, "AUTH_REQUIRED", "DELEGATION_REQUIRED", 0);
            case MISSED -> finish(claim, "MISSED", "FIRST_SEND_GRACE_EXPIRED", 0);
        }
    }

    private void finish(Claim claim, String status, String error, long waitMillis) {
        store.finish(new Completion(claim, status, error, waitMillis));
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
