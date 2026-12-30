/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import com.huawei.it.ex.one.application.integration.agent.MessageSkillContext;
import com.huawei.it.ex.one.application.integration.agent.ProactiveDispatch;
import com.huawei.it.ex.one.application.integration.conversation.SessionRepository;
import com.huawei.it.ex.one.application.integration.memory.ChatMessageRepository;
import com.huawei.it.ex.one.application.integration.notification.AppMessageCommand;
import com.huawei.it.ex.one.application.integration.notification.AppMessageSender;
import com.huawei.it.ex.one.application.integration.notification.UserNotificationPublisher;
import com.huawei.it.ex.one.application.integration.proactive.ProactiveTaskReport;
import com.huawei.it.ex.one.application.integration.proactive.ProactiveTaskReporter;
import com.huawei.it.ex.one.application.service.agentdatapersistence.AgentDataPersistenceMetadata;
import com.huawei.it.ex.one.application.service.agentdatapersistence.AgentDataPersistencePolicy;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.domain.chat.ChatInteractionRequest;
import com.huawei.it.ex.one.domain.chat.ChatInteractionType;
import com.huawei.it.ex.one.domain.chat.ChatMessage;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.notification.UserNotification;
import com.huawei.it.ex.one.domain.notification.UserNotificationRecipient;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Map;
import java.util.Optional;

@Service
class ProactiveRunCompletionService implements AutoCloseable {
    private final SessionRepository sessions;
    private final ChatMessageRepository messages;
    private final UserNotificationPublisher notifications;
    private final AppMessageSender sender;
    private final ProactiveTaskReporter reporter;
    private final ProactiveDeliveryQueue reminders = new ProactiveDeliveryQueue("proactive-reminder");
    private final ProactiveDeliveryQueue reports = new ProactiveDeliveryQueue("proactive-report");

    ProactiveRunCompletionService(SessionRepository sessions, ChatMessageRepository messages,
                                   UserNotificationPublisher notifications, Optional<AppMessageSender> sender,
                                   Optional<ProactiveTaskReporter> reporter) {
        this.sessions = sessions;
        this.messages = messages;
        this.notifications = notifications;
        this.sender = sender.orElse(AppMessageSender.NOOP);
        this.reporter = reporter.orElse(ProactiveTaskReporter.NOOP);
    }

    record Result(ChatMessage question, ChatMessage answer, ChatInteractionRequest waiting, boolean async,
                  ProactiveDispatch.Target submitted) {
        static Result external(ChatMessage answer, boolean async, ChatRun run) {
            // ASYNC_WAITING proves that a DomainAgent accepted the request. A route alone proves nothing.
            String skill = async ? MessageSkillContext.runSkillId(run.metadata()) : null;
            return new Result(null, answer, null, async,
                    skill == null ? null : new ProactiveDispatch.Target(skill, true));
        }
    }

    // Called only by the terminal transaction winner. The visibility CAS must roll back with the terminal event.
    void complete(ChatRun run, ChatEvent event, ChatSession session, Result result) {
        if (!run.status().terminal() || !run.id().equals(event.runId()) || !run.sessionId().equals(session.id())
                || !sessions.reveal(run.tenantId(), run.userId(), run.sessionId(), event.sequence())) {
            throw new IllegalStateException("主动首问终态与会话公开条件不一致");
        }
        if (!result.async()) {
            notifications.publish(new UserNotificationRecipient(run.tenantId(), run.userId()),
                    new UserNotification("session.proactive.visible", Map.of(
                            "sessionId", run.sessionId(), "runId", run.id(), "status", run.status().name())));
        }
        AppMessageCommand reminder = sender == AppMessageSender.NOOP ? null : reminder(run, session, result.waiting());
        if (reminder == null && reporter == ProactiveTaskReporter.NOOP) {
            return;
        }
        Snapshot snapshot = reporter == ProactiveTaskReporter.NOOP ? null : snapshot(run, event, session, result);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                if (reminder != null) {
                    reminders.submit(() -> sender.send(reminder));
                }
                if (snapshot != null) {
                    reports.submit(() -> reporter.report(snapshot.report(question(snapshot))));
                }
            }
        });
    }

    private AppMessageCommand reminder(ChatRun run, ChatSession session, ChatInteractionRequest waiting) {
        String type = switch (run.status()) {
            case COMPLETED -> "TASK_COMPLETED";
            case FAILED -> "TASK_FAILED";
            case WAITING_USER -> "ACTION_REQUIRED";
            default -> null;
        };
        if (type == null) {
            return null;
        }
        String title = switch (run.status()) {
            case COMPLETED -> "任务已完成";
            case FAILED -> "任务执行失败";
            default -> "任务需要您处理";
        };
        String interaction = waiting == null ? null : waiting.id();
        String key = run.id() + ":" + type + (interaction == null ? "" : ":" + interaction);
        return new AppMessageCommand(run.tenantId(), run.userId(), run.id(), type, key, title, "请打开会话查看。",
                new AppMessageCommand.Target(session.id(), session.appId(), session.channel(),
                        run.assistantMessageId(), interaction));
    }

    private Snapshot snapshot(ChatRun run, ChatEvent event, ChatSession session, Result result) {
        Map<?, ?> origin = (Map<?, ?>) run.metadata().get(ProactiveRunContext.KEY);
        String last = result.submitted() == null ? null : result.submitted().skillId();
        boolean initial = result.submitted() != null && result.submitted().domainAgent()
                && origin.get("selectedSkillId").equals(last);
        boolean clarification = result.waiting() != null
                && result.waiting().interactionType() == ChatInteractionType.INTENT_CLARIFICATION;
        String error = errorCode(run.status(), event);
        String summary = run.status() == ChatRunStatus.FAILED ? "执行失败" : error == null ? null : "已取消";
        return new Snapshot(run.tenantId(), run.userId(), session.id(), session.title(), session.appId(),
                session.appName(), run.userMessageId(), result.question() == null ? null : result.question().content(),
                run.assistantMessageId(), content(run, result.answer()), last,
                initial ? text(origin, "selectedSkillName") : null, clarification, error, summary,
                new ProactiveRunContext(text(origin, "selectedSkillId"), text(origin, "selectedSkillName"),
                        text(origin, "employeeName"), text(origin, "employeeNumber"), text(origin, "entrance"),
                        text(origin, "subScreenId")), Boolean.TRUE.equals(origin.get("selectedSkillIsReject")));
    }

    private static String text(Map<?, ?> origin, String key) {
        return origin.get(key) instanceof String value ? value : null;
    }

    private String errorCode(ChatRunStatus status, ChatEvent event) {
        if (status == ChatRunStatus.FAILED) {
            Object code = event.payload().get("code");
            return code instanceof String value && value.matches("[A-Z0-9_]{1,64}") ? value : "RUN_FAILED";
        }
        return status == ChatRunStatus.CANCELLED ? "CANCELLED" : null;
    }

    private String content(ChatRun run, ChatMessage answer) {
        if (answer == null || run.status() == ChatRunStatus.WAITING_USER
                || !answer.id().equals(run.assistantMessageId())
                || AgentDataPersistenceMetadata.placeholderAssistant(answer.metadataJson())) {
            return null;
        }
        var policy = AgentDataPersistenceMetadata.readRunPolicy(run.metadata());
        return policy != null && policy.policy() == AgentDataPersistencePolicy.ASSISTANT_PLACEHOLDER
                ? null : answer.content();
    }

    // Callback/recovery can run on a different instance. Read only the immutable first question, never the answer.
    private String question(Snapshot s) {
        if (s.query() != null || s.questionId() == null) {
            return s.query();
        }
        return messages.findByOwnerAndId(s.tenant(), s.user(), s.questionId())
                .filter(m -> s.session().equals(m.sessionId()) && "user".equalsIgnoreCase(m.role()))
                .map(ChatMessage::content).orElse(null);
    }

    private record Snapshot(String tenant, String user, String session, String title, String appId, String appName,
                            String questionId, String query, String answerId, String content, String agentId,
                            String agentName, boolean clarification, String error, String summary,
                            ProactiveRunContext origin, boolean rejected) {
        ProactiveTaskReport report(String question) {
            return new ProactiveTaskReport(user, origin.employeeName(), origin.employeeNumber(), origin.entrance(),
                    appId, "系统事件", appName, session, questionId, question, "N", 1, "手工选择",
                    clarification ? "Y" : "N", agentName, agentId, answerId, content, error, summary,
                    origin.subScreenId(), title, origin.skillId(), origin.skillName(), rejected ? "Y" : "N");
        }
    }

    @Override
    public void close() {
        reminders.close();
        reports.close();
    }
}
