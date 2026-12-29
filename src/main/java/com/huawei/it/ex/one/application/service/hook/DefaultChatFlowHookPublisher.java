/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.hook;

import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeInteractionResponseRequest;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeRequest;
import com.huawei.it.ex.one.application.integration.hook.BeforeIntentHookEvent;
import com.huawei.it.ex.one.application.integration.hook.BeforeSkillInvokeHookEvent;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHook;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHookContext;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHookPublisher;
import com.huawei.it.ex.one.application.integration.hook.IntentRecordedHookEvent;
import com.huawei.it.ex.one.application.integration.hook.RunAsyncWaitingHookEvent;
import com.huawei.it.ex.one.application.integration.hook.RunFinishedHookEvent;
import com.huawei.it.ex.one.application.integration.hook.RunStartedHookEvent;
import com.huawei.it.ex.one.application.integration.intent.IntentAgentRouteRequest;
import com.huawei.it.ex.one.domain.chat.ChatInteractionRequest;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;
import com.huawei.it.ex.one.domain.intent.IntentRecognitionRecord;
import com.huawei.it.ex.one.domain.observation.ObservationMetadata;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** 同步提取白名单字段，事务回调和工作队列仅持有脱离业务上下文的不可变事件。 */
public final class DefaultChatFlowHookPublisher implements ChatFlowHookPublisher, SmartInitializingSingleton,
        AutoCloseable {
    private static final int MAX_QUEUE_CAPACITY = 4096;
    private static final int MAX_TOTAL_QUEUE_CAPACITY = 16384;

    private final HookDiagnostics diagnostics = new HookDiagnostics("publisher");
    private final int capacity;
    private final long maxWaitNanos;
    private final ClassLoader loader;
    private final LongSupplier clock;
    private final long reportIntervalNanos;
    private volatile List<HookWorker> workers = List.of();
    private Supplier<List<ChatFlowHook>> listeners;
    private ScheduledExecutorService reporter;
    private boolean closed;

    public DefaultChatFlowHookPublisher(List<ChatFlowHook> hooks, int capacity, Duration queueWaitTimeout) {
        this(() -> hooks, capacity, queueWaitTimeout, DefaultChatFlowHookPublisher.class.getClassLoader());
        afterSingletonsInstantiated();
    }

    public DefaultChatFlowHookPublisher(Supplier<List<ChatFlowHook>> listeners, int capacity, Duration queueWaitTimeout,
                                        ClassLoader loader) {
        this(listeners, capacity, queueWaitTimeout, loader, System::nanoTime, Duration.ofMinutes(1));
    }

    DefaultChatFlowHookPublisher(Supplier<List<ChatFlowHook>> listeners, int capacity, Duration queueWaitTimeout,
                                 ClassLoader loader, LongSupplier clock, Duration reportInterval) {
        if (capacity <= 0 || capacity > MAX_QUEUE_CAPACITY) {
            throw new IllegalArgumentException("financeex.chat-flow-hook.queue-capacity must be between 1 and "
                    + MAX_QUEUE_CAPACITY + ", got " + capacity);
        }
        if (!queueWaitTimeout.isPositive()) {
            throw new IllegalArgumentException("Chat flow hook queue wait timeout must be positive");
        }
        this.listeners = listeners;
        this.capacity = capacity;
        this.maxWaitNanos = queueWaitTimeout.toNanos();
        this.loader = loader;
        this.clock = clock;
        this.reportIntervalNanos = reportInterval.toNanos();
    }

    @Override
    public void afterSingletonsInstantiated() {
        Supplier<List<ChatFlowHook>> source;
        synchronized (this) {
            source = listeners;
            listeners = null;
        }
        if (source != null) {
            // 不持有发布器的生命周期锁解析 Spring Bean。
            install(source.get());
        }
    }

    private synchronized void install(List<ChatFlowHook> hooks) {
        if (closed || hooks.isEmpty()) {
            return;
        }
        // 每个 Worker 都会预分配队列数组，必须在创建第一个 Worker 前校验总容量。
        int listenerCount = hooks.size();
        long totalCapacity = (long) capacity * listenerCount;
        if (totalCapacity > MAX_TOTAL_QUEUE_CAPACITY) {
            throw new IllegalArgumentException("financeex.chat-flow-hook.queue-capacity=" + capacity
                    + " with " + listenerCount + " listeners requires " + totalCapacity
                    + " queue slots, maximum is " + MAX_TOTAL_QUEUE_CAPACITY);
        }
        var created = new ArrayList<HookWorker>();
        try {
            for (ChatFlowHook hook : hooks) {
                created.add(new HookWorker(hook, created.size() + 1, capacity, maxWaitNanos, loader, clock));
            }
            reporter = Executors.newSingleThreadScheduledExecutor(
                    new HookThreadFactory("chat-flow-hook-diagnostics", loader, diagnostics));
            reporter.scheduleWithFixedDelay(this::report, reportIntervalNanos, reportIntervalNanos,
                    TimeUnit.NANOSECONDS);
            workers = List.copyOf(created);
        } catch (RuntimeException | LinkageError failure) {
            created.forEach(HookWorker::close);
            close();
            throw failure;
        }
    }

    private void report() {
        diagnostics.report();
        workers.forEach(HookWorker::report);
    }

    @Override
    public void runStarted(ChatRun run) {
        capture(() -> afterCommit(new RunStartedHookEvent(context(run), run.runMode(), run.userMessageId(),
                run.startedAt(), run.routeType(), run.agentCode()), ChatFlowHook::onRunStarted));
    }

    @Override
    public void beforeIntent(IntentAgentRouteRequest request) {
        capture(() -> {
            var context = new ChatFlowHookContext(request.user().tenantId(), request.user().ownerUserId(),
                    request.session().id(), request.runId(), Instant.now(), null);
            var event = new BeforeIntentHookEvent(context, request.routeTrigger(), request.userMessageId());
            dispatch(event.getClass(), hook -> hook.onBeforeIntent(event));
        });
    }

    @Override
    public void intentRecorded(IntentRecognitionRecord record) {
        capture(() -> {
            var context = new ChatFlowHookContext(record.tenantId(), record.userId(), record.sessionId(),
                    record.runId(), Instant.now(), null);
            afterCommit(new IntentRecordedHookEvent(context, record.id(), record.intentId(), record.intentName(),
                    record.status(), record.confidence(), Boolean.TRUE.equals(record.accepted()), record.routeType(),
                    record.routeAgentCode(), record.latencyMs()), ChatFlowHook::onIntentRecorded);
        });
    }

    @Override
    public void beforeSkillInvoke(String provider, AgentRuntimeRequest request) {
        capture(() -> dispatchSkill(SkillInvocationSnapshot.query(provider, request)));
    }

    @Override
    public void beforeSkillInvoke(AgentRuntimeInteractionResponseRequest request, String routeSource,
                                  String userMessageId) {
        capture(() -> dispatchSkill(SkillInvocationSnapshot.questionnaire(request, routeSource, userMessageId)));
    }

    private void dispatchSkill(BeforeSkillInvokeHookEvent event) {
        if (event != null) {
            dispatch(event.getClass(), hook -> hook.onBeforeSkillInvoke(event));
        }
    }

    @Override
    public void runAsyncWaiting(ChatRun run, Instant expiresAt) {
        capture(() -> afterCommit(new RunAsyncWaitingHookEvent(context(run), run.assistantMessageId(),
                run.agentCode(), expiresAt), ChatFlowHook::onRunAsyncWaiting));
    }

    @Override
    public void runFinished(ChatRun saved, ChatRunStatus expected, long sequence, ChatInteractionRequest waiting) {
        capture(() -> {
            // 受保护的 UPDATE 可能回读到另一方提交的终态，不能将它当成本次事件的结果。
            if (!expected.terminal() || saved.status() != expected || saved.lastSeq() == null
                    || saved.lastSeq() != sequence) {
                return;
            }
            boolean hasInteraction = expected == ChatRunStatus.WAITING_USER && waiting != null
                    && saved.id().equals(waiting.sourceRunId());
            afterCommit(new RunFinishedHookEvent(context(saved), expected, saved.startedAt(), saved.finishedAt(),
                    durationMs(saved), saved.routeType(), saved.agentCode(), saved.runtimeProvider(),
                    saved.userMessageId(), saved.assistantMessageId(), hasInteraction ? waiting.id() : null,
                    hasInteraction ? waiting.interactionType() : null), ChatFlowHook::onRunFinished);
        });
    }

    private ChatFlowHookContext context(ChatRun run) {
        var trace = ObservationMetadata.read(run.metadata(), run.tenantId(), run.userId());
        String traceId = trace != null && run.id().equals(trace.runId()) && run.sessionId().equals(trace.sessionId())
                ? trace.traceId() : null;
        return new ChatFlowHookContext(run.tenantId(), run.userId(), run.sessionId(), run.id(), Instant.now(), traceId);
    }

    private Long durationMs(ChatRun run) {
        return run.startedAt() == null || run.finishedAt() == null ? null
                : Math.max(0L, Duration.between(run.startedAt(), run.finishedAt()).toMillis());
    }

    private void capture(Runnable prepare) {
        if (workers.isEmpty()) {
            return;
        }
        try {
            prepare.run();
        } catch (RuntimeException ignored) {
            diagnostics.dropped(HookDiagnostics.Reason.CAPTURE_FAILED);
        }
    }

    private <T> void afterCommit(T event, BiConsumer<ChatFlowHook, T> handler) {
        Consumer<ChatFlowHook> invocation = hook -> handler.accept(hook, event);
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            dispatch(event.getClass(), invocation);
            return;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            diagnostics.dropped(HookDiagnostics.Reason.NO_SYNCHRONIZATION);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                dispatch(event.getClass(), invocation);
            }
        });
    }

    private void dispatch(Class<?> eventType, Consumer<ChatFlowHook> invocation) {
        for (HookWorker worker : workers) {
            worker.offer(eventType, invocation);
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        listeners = null;
        var active = workers;
        workers = List.of();
        if (reporter != null) {
            reporter.shutdownNow();
            reporter = null;
        }
        active.forEach(HookWorker::close);
    }
}
