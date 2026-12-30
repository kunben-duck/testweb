/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import com.huawei.it.ex.one.application.integration.conversation.ChatRunExecutionRepository;
import com.huawei.it.ex.one.application.integration.conversation.ChatRunRepository;
import com.huawei.it.ex.one.application.integration.conversation.SessionRepository;
import com.huawei.it.ex.one.application.integration.notification.UserNotificationPublisher;
import com.huawei.it.ex.one.application.service.agentdatapersistence.AgentDataPersistenceState;
import com.huawei.it.ex.one.application.service.observation.TurnTraceCoordinator;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.domain.chat.ChatMessage;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.ChatRunExecutionStatus;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.chat.ErrorEvent;
import com.huawei.it.ex.one.domain.chat.MessageCompletedEvent;
import com.huawei.it.ex.one.domain.chat.RunCompletedEvent;
import com.huawei.it.ex.one.domain.chat.RuntimeEvent;
import com.huawei.it.ex.one.domain.notification.UserNotification;
import com.huawei.it.ex.one.domain.notification.UserNotificationRecipient;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Performs one async completion callback terminal CAS and related database writes. */
@Service
public class DomainAgentAsyncTaskCallbackCommitService {

    private TurnTraceCoordinator turns = TurnTraceCoordinator.DISABLED;
    private ProactiveRunCompletionService proactive;

    @Autowired
    void setProactiveCompletion(ProactiveRunCompletionService proactive) {
        this.proactive = proactive;
    }

    @Autowired(required = false)
    void setObservationSupport(TurnTraceCoordinator value) { this.turns = value; }

    private final ChatRunRepository runRepository;
    private final ChatRunExecutionRepository executionRepository;
    private final SessionRepository sessionRepository;
    private final SessionApplicationService sessionService;
    private final ChatStreamApplicationService streamService;
    private final ChatEventBatcher eventBatcher;
    private final ObjectMapper objectMapper;
    private final AgentDataPersistenceEventPolicy retentionPolicy = new AgentDataPersistenceEventPolicy();
    private UserNotificationPublisher notificationPublisher = (recipient, notification) -> { };

    @Autowired
    void setNotificationPublisher(UserNotificationPublisher notificationPublisher) {
        this.notificationPublisher = notificationPublisher;
    }

    public DomainAgentAsyncTaskCallbackCommitService(
            ChatRunRepository runRepository,
            ChatRunExecutionRepository executionRepository,
            SessionRepository sessionRepository,
            SessionApplicationService sessionService,
            ChatStreamApplicationService streamService,
            ChatEventBatcher eventBatcher,
            ObjectMapper objectMapper) {
        this.runRepository = runRepository;
        this.executionRepository = executionRepository;
        this.sessionRepository = sessionRepository;
        this.sessionService = sessionService;
        this.streamService = streamService;
        this.eventBatcher = eventBatcher;
        this.objectMapper = objectMapper;
    }

    @Transactional(timeoutString = "${financeex.chat-run.external-terminal-transaction-timeout-seconds:10}")
    public CommitResult commit(PreparedCallback callback) {
        ChatRun initial = runRepository.findById(callback.runId()).orElse(null);
        if (!DomainAgentAsyncTaskMetadata.isAsyncRunning(initial)
                || initial.status() != ChatRunStatus.RUNNING) {
            return CommitResult.rejected(initial);
        }
        String assistantMessageId = requiredAssistantMessageId(initial);
        List<ChatEvent> ordered = callbackEvents(callback, initial, assistantMessageId);
        ChatSession session = lockCallbackSession(initial);
        // 删除提交与后台 Stop 之间仍可能收到回调，必须依据锁后状态阻止消息写入。
        if ("DELETED".equals(session.status())) {
            return CommitResult.rejected(initial);
        }

        Instant finishedAt = Instant.now();
        RunDuration duration = RunDuration.forRun(initial, finishedAt);
        ChatRunStatus terminalStatus = callback.completed()
                ? ChatRunStatus.COMPLETED : ChatRunStatus.FAILED;
        // CAS 同时检查 RUNNING、ASYNC_WAITING 和截止时间；Stop、超时及重复回调只有一方可提交。
        boolean claimed = claimCallbackTerminal(initial, terminalStatus, finishedAt);
        if (!claimed) {
            return CommitResult.rejected(runRepository.findById(initial.id()).orElse(initial));
        }
        ChatRun claimedRun = runRepository.findById(initial.id())
                .orElseThrow(() -> new IllegalStateException("DomainAgent async callback run reload failed"));
        assistantMessageId = firstNonBlank(assistantMessageId, claimedRun.assistantMessageId());
        ChatMessage existing = sessionService.requireAssistantForInternalUpdate(session, assistantMessageId);
        AgentDataPersistenceState persistenceState =
                AgentDataPersistenceState.fromRunMetadata(initial.metadata(), null);
        AssistantAssembly assembly = assemble(callback, existing, persistenceState);
        List<PublishedEvent> sequenced = sequenceAndPersist(
                ordered.stream().map(duration::decorate).toList(), persistenceState);
        ChatEvent terminal = sequenced.getLast().event();

        ChatMessage saved = updateAssistant(callback,
                new AssistantUpdateContext(session, initial, existing, assembly, duration));
        ChatRun metadataCleared = claimedRun.withMetadataSnapshot(
                DomainAgentAsyncTaskMetadata.clearRunMetadata(claimedRun.metadata()));
        runRepository.save(turns.decorate(metadataCleared));
        ChatRun committedRun = runRepository.finalizeExternalTerminal(
                new ChatRunRepository.ExternalTerminalFinalize(
                        initial.id(), initial.tenantId(), initial.userId(), initial.sessionId(),
                        terminalStatus, terminal.sequence(), initial.cancelReason(), finishedAt));
        executionRepository.markTerminal(initial.id(), callback.completed()
                ? ChatRunExecutionStatus.COMPLETED : ChatRunExecutionStatus.FAILED);
        updateVisibility(committedRun, terminal, session, saved);
        notifyAsyncFinished(initial, terminalStatus);
        turns.committed(committedRun, terminal.payload().get("code") instanceof String code ? code : null,
                callback.completed() ? existing.id() : null);
        return new CommitResult(true, committedRun, existing.id(), List.copyOf(sequenced));
    }

    private void updateVisibility(ChatRun run, ChatEvent terminal, ChatSession session, ChatMessage saved) {
        if (ProactiveRunContext.active(run)) {
            proactive.complete(run, terminal, session, ProactiveRunCompletionService.Result.external(saved, true, run));
        } else {
            sessionService.advanceLatestMessageSeq(
                    new UserContext(run.tenantId(), run.userId(), run.userId()), session, terminal.sequence());
        }
    }

    private void notifyAsyncFinished(ChatRun initial, ChatRunStatus terminalStatus) {
        notificationPublisher.publish(new UserNotificationRecipient(initial.tenantId(), initial.userId()),
                new UserNotification("session.async.finished", Map.of(
                        "sessionId", initial.sessionId(), "runId", initial.id(), "status", terminalStatus.name())));
    }

    private ChatSession lockCallbackSession(ChatRun initial) {
        if (ProactiveRunContext.active(initial)) {
            return sessionService.lockSessionForAsyncTerminal(initial.tenantId(), initial.userId(), initial.sessionId());
        }
        ChatSession session = sessionRepository.findByTenantIdAndUserIdAndId(
                        initial.tenantId(), initial.userId(), initial.sessionId())
                .orElseThrow(() -> new IllegalStateException("DomainAgent async callback session is unavailable"));
        return sessionService.lockAndReloadForMessageMutation(initial.tenantId(), initial.userId(), session);
    }

    private boolean claimCallbackTerminal(ChatRun initial, ChatRunStatus terminalStatus, Instant finishedAt) {
        return runRepository.tryClaimExternalTerminal(
                new ChatRunRepository.ExternalTerminalClaim(
                        initial.id(), initial.tenantId(), initial.userId(), initial.sessionId(),
                        terminalStatus, initial.cancelReason(), finishedAt,
                        ChatRunRepository.ExternalTerminalGuard.ASYNC_CALLBACK,
                        null, null, null, null));
    }

    private List<ChatEvent> callbackEvents(
            PreparedCallback callback,
            ChatRun run,
            String assistantMessageId) {
        String status = callback.completed() ? "COMPLETED" : "FAILED";
        Map<String, Object> finishedPayload = new LinkedHashMap<>();
        finishedPayload.put("source", "domain-agent");
        finishedPayload.put("sourceType", "agent.async_finished");
        finishedPayload.put("status", status);
        finishedPayload.put("asyncTask", true);
        finishedPayload.put("messageReady", true);
        finishedPayload.put("assistantMessageId", assistantMessageId);
        finishedPayload.put("feedbackTargetMessageId", assistantMessageId);

        List<ChatEvent> events = new ArrayList<>();
        if (callback.resultProvided()) {
            events.add(asyncResultStarted(callback, run, assistantMessageId));
            events.addAll(callback.businessEvents());
        }
        events.add(new RuntimeEvent(
                run.id(), run.sessionId(), 0L, Instant.now(), "run.async_finished",
                Map.copyOf(finishedPayload)));
        events.add(MessageCompletedEvent.of(run.id(), run.sessionId(), Map.of(
                "messageReady", true,
                "assistantMessageId", assistantMessageId,
                "feedbackTargetMessageId", assistantMessageId,
                "asyncTask", true)));
        if (callback.completed()) {
            events.add(RunCompletedEvent.of(run.id(), run.sessionId(), Map.of(
                    "status", status,
                    "asyncTask", true,
                    "messageReady", true,
                    "assistantMessageId", assistantMessageId,
                    "feedbackTargetMessageId", assistantMessageId)));
        } else {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("code", "DOMAIN_AGENT_ASYNC_FAILED");
            payload.put("message", "DomainAgent后台任务执行失败");
            payload.put("asyncTask", true);
            payload.put("messageReady", true);
            payload.put("assistantMessageId", assistantMessageId);
            payload.put("feedbackTargetMessageId", assistantMessageId);
            if (callback.error() != null) {
                payload.put("error", callback.error());
            }
            events.add(ErrorEvent.of(
                    run.id(), run.sessionId(), "DOMAIN_AGENT_ASYNC_FAILED",
                    "DomainAgent后台任务执行失败", payload));
        }
        return List.copyOf(events);
    }

    private ChatEvent asyncResultStarted(PreparedCallback callback, ChatRun run, String assistantMessageId) {
        Map<String, Object> startedPayload = new LinkedHashMap<>();
        startedPayload.put("source", "domain-agent");
        startedPayload.put("sourceType", "agent.async_result_started");
        startedPayload.put("status", "ASYNC_RESULT_STARTED");
        startedPayload.put("resultMode", callback.resultMode());
        startedPayload.put("messageReady", true);
        startedPayload.put("assistantMessageId", assistantMessageId);
        startedPayload.put("feedbackTargetMessageId", assistantMessageId);
        return new RuntimeEvent(
                run.id(), run.sessionId(), 0L, Instant.now(), "run.async_result_started",
                Map.copyOf(startedPayload));
    }

    private List<PublishedEvent> sequenceAndPersist(
            List<ChatEvent> events,
            AgentDataPersistenceState persistenceState) {
        List<PublishedEvent> result = new ArrayList<>(events.size());
        List<ChatEvent> segment = new ArrayList<>();
        AgentDataPersistenceEventPolicy.EventRetention current = null;
        for (ChatEvent event : events) {
            AgentDataPersistenceEventPolicy.EventRetention next = retentionPolicy.retention(event, persistenceState);
            if (current != null && current != next) {
                appendSegment(segment, current, result);
                segment = new ArrayList<>();
            }
            current = next;
            segment.add(event);
        }
        appendSegment(segment, current, result);
        return List.copyOf(result);
    }

    private void appendSegment(
            List<ChatEvent> segment,
            AgentDataPersistenceEventPolicy.EventRetention retention,
            List<PublishedEvent> result) {
        if (segment == null || segment.isEmpty()) {
            return;
        }
        boolean persisted = retention == AgentDataPersistenceEventPolicy.EventRetention.PERSISTED;
        // 拆批限制单条 SQL 大小，但所有批次仍在同一回调事务内；不能在批次间发布未提交结果。
        for (ChatEventBatcher.Batch batch : eventBatcher.partitionImmediately(segment)) {
            List<ChatEvent> sequenced;
            if (!persisted) {
                sequenced = streamService.sequenceLiveBatchWithoutExecutionGuard(batch.events());
            } else if (batch.databaseBatch()) {
                sequenced = streamService.appendBatchWithoutPublish(batch.events());
            } else {
                sequenced = List.of(streamService.appendWithoutPublish(batch.events().getFirst()));
            }
            sequenced.forEach(event -> result.add(new PublishedEvent(event, persisted)));
        }
    }

    private AssistantAssembly assemble(
            PreparedCallback callback,
            ChatMessage existing,
            AgentDataPersistenceState persistenceState) {
        AssistantAssembly assembly = new AssistantAssembly(persistenceState);
        if (callback.resultProvided()
                && "APPEND".equals(callback.resultMode())
                && !persistenceState.placeholderMode()
                && existing.content() != null
                && !existing.content().isEmpty()) {
            assembly.seedExistingDomainAgentContent();
        }
        callback.businessEvents().forEach(assembly::observe);
        return assembly;
    }

    private ChatMessage updateAssistant(
            PreparedCallback callback,
            AssistantUpdateContext context) {
        ChatSession session = context.session();
        ChatRun run = context.run();
        ChatMessage existing = context.existing();
        AssistantAssembly assembly = context.assembly();
        String metadata = DomainAgentAsyncTaskMetadata.mergeAssistantMetadata(
                objectMapper,
                existing.metadataJson(),
                callback.completed() ? "COMPLETED" : "FAILED",
                null);
        metadata = context.duration().mergeMetadata(objectMapper, metadata);
        if (!callback.resultProvided()) {
            // 仅完成通知只更新异步 metadata，不碰已保存的正文和 Parts。
            return sessionService.updateAssistantMetadataForInternalUse(session, existing, metadata);
        }
        boolean replace = "REPLACE".equals(callback.resultMode());
        String resultContent = assembly.finalContent();
        String content = assembly.persistenceState().placeholderMode()
                ? existing.content()
                : replace ? resultContent : nullToEmpty(existing.content()) + resultContent;
        return sessionService.updateAssistantAsyncResult(new AsyncAssistantResultUpdateCommand(
                run.tenantId(), run.userId(), session, existing, content, resultContent, run.id(),
                assembly.parts(), metadata,
                !assembly.persistenceState().placeholderMode() && assembly.appendAnswerPart(),
                replace));
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private record AssistantUpdateContext(
            ChatSession session,
            ChatRun run,
            ChatMessage existing,
            AssistantAssembly assembly,
            RunDuration duration) {
    }

    private String requiredAssistantMessageId(ChatRun run) {
        String messageId = firstNonBlank(
                DomainAgentAsyncTaskMetadata.assistantMessageId(run), run.assistantMessageId());
        if (messageId == null) {
            throw new IllegalStateException("DomainAgent async callback assistant message is unavailable");
        }
        return messageId;
    }

    private String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : second;
    }

    public record PreparedCallback(
            String runId,
            boolean completed,
            String resultMode,
            boolean resultProvided,
            List<ChatEvent> businessEvents,
            String error) {
        public PreparedCallback {
            resultMode = resultMode == null ? null : resultMode.trim().toUpperCase(java.util.Locale.ROOT);
            businessEvents = businessEvents == null ? List.of() : List.copyOf(businessEvents);
            if (resultProvided && !"APPEND".equals(resultMode) && !"REPLACE".equals(resultMode)) {
                throw new IllegalArgumentException("存在业务结果时resultMode仅支持APPEND或REPLACE");
            }
        }

        public PreparedCallback(String runId, boolean completed, String error) {
            this(runId, completed, null, false, List.of(), error);
        }
    }

    public record PublishedEvent(ChatEvent event, boolean persisted) {
    }

    public record CommitResult(
            boolean accepted,
            ChatRun run,
            String assistantMessageId,
            List<PublishedEvent> events) {
        private static CommitResult rejected(ChatRun run) {
            return new CommitResult(false, run, null, List.of());
        }
    }
}
