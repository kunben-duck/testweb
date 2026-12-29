/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import com.huawei.it.ex.one.application.service.agentdatapersistence.AgentDataPersistenceGate;
import com.huawei.it.ex.one.application.service.memory.ShortTermMemoryContextAssembler;
import com.huawei.it.ex.one.application.service.routing.IntentRoutingFailedException;
import com.huawei.it.ex.one.application.service.routing.RouteSignalApplicationService;
import com.huawei.it.ex.one.application.service.routing.RouteSignalFrame;
import com.huawei.it.ex.one.application.service.routing.RouteSignalRequest;
import com.huawei.it.ex.one.application.service.routing.RouteSignalResult;
import com.huawei.it.ex.one.application.service.runtime.AgentRuntimeExecutor;
import com.huawei.it.ex.one.application.service.runtime.RuntimeExecutionContext;
import com.huawei.it.ex.one.application.service.runtime.SystemResponseExecutor;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.domain.memory.MemoryContext;
import com.huawei.it.ex.one.domain.routing.RouteType;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.HashSet;
import java.util.Map;

/** Executes the existing Intent routing and selected Runtime dispatch workflow. */
final class ChatRuntimeDispatchCoordinator {
    private final RouteSignalApplicationService routeSignalService;
    private final ChatEventPersistenceCoordinator eventPersistenceCoordinator;
    private final InteractionEventFactory interactionEventFactory;
    private final AppliedRouteRecorder appliedRouteRecorder;
    private final RouteResolutionCoordinator routeResolutionCoordinator;
    private final DomainAgentRefusalCoordinator domainAgentRefusalCoordinator;
    private final SystemResponseExecutor systemResponseExecutor;
    private final AgentRuntimeExecutor agentRuntimeExecutor;
    private final RuntimeBindingDispatchCompensator bindingCompensator;
    private final AgentDataPersistenceGate persistenceGate;
    private final DomainAgentAttachmentValidationFailureExecutor attachmentFailureExecutor =
            new DomainAgentAttachmentValidationFailureExecutor();

    ChatRuntimeDispatchCoordinator(RouteSignalApplicationService routeSignalService,
                                   ChatEventPersistenceCoordinator eventPersistenceCoordinator,
                                   InteractionEventFactory interactionEventFactory,
                                   AppliedRouteRecorder appliedRouteRecorder,
                                   RouteResolutionCoordinator routeResolutionCoordinator,
                                   DomainAgentRefusalCoordinator domainAgentRefusalCoordinator,
                                   SystemResponseExecutor systemResponseExecutor,
                                   AgentRuntimeExecutor agentRuntimeExecutor,
                                   RuntimeBindingDispatchCompensator bindingCompensator) {
        this(routeSignalService, eventPersistenceCoordinator, interactionEventFactory,
                appliedRouteRecorder, routeResolutionCoordinator, domainAgentRefusalCoordinator,
                systemResponseExecutor, agentRuntimeExecutor, bindingCompensator, null);
    }

    ChatRuntimeDispatchCoordinator(RouteSignalApplicationService routeSignalService,
                                   ChatEventPersistenceCoordinator eventPersistenceCoordinator,
                                   InteractionEventFactory interactionEventFactory,
                                   AppliedRouteRecorder appliedRouteRecorder,
                                   RouteResolutionCoordinator routeResolutionCoordinator,
                                   DomainAgentRefusalCoordinator domainAgentRefusalCoordinator,
                                   SystemResponseExecutor systemResponseExecutor,
                                   AgentRuntimeExecutor agentRuntimeExecutor,
                                   RuntimeBindingDispatchCompensator bindingCompensator,
                                   AgentDataPersistenceGate persistenceGate) {
        this.routeSignalService = routeSignalService;
        this.eventPersistenceCoordinator = eventPersistenceCoordinator;
        this.interactionEventFactory = interactionEventFactory;
        this.appliedRouteRecorder = appliedRouteRecorder;
        this.routeResolutionCoordinator = routeResolutionCoordinator;
        this.domainAgentRefusalCoordinator = domainAgentRefusalCoordinator;
        this.systemResponseExecutor = systemResponseExecutor;
        this.agentRuntimeExecutor = agentRuntimeExecutor;
        this.bindingCompensator = bindingCompensator;
        this.persistenceGate = persistenceGate;
    }

    Flux<ChatEvent> execute(RoutePipelineRequest request) {
        return execute(request, () -> { });
    }

    Flux<ChatEvent> execute(RoutePipelineRequest request, Runnable initialPreparation) {
        // 失权执行者不得先改 Binding 再检查 owner；usingWhen 同时覆盖正常结束、异常和取消的清理。
        return Flux.usingWhen(
                Mono.just(request.bindingLifecycle()),
                ignored -> eventPersistenceCoordinator.requireCurrentOwnerRunning(
                                request.executionClaim(), "before-initial-preparation")
                        .thenMany(Flux.defer(() -> {
                            initialPreparation.run();
                            return executeRouteFrames(request);
                        })),
                ignored -> cleanupUnstartedBinding(request, "complete"),
                (ignored, failure) -> cleanupUnstartedBinding(request, "error"),
                ignored -> cleanupUnstartedBinding(request, "cancel"));
    }

    private Flux<ChatEvent> executeRouteFrames(RoutePipelineRequest request) {
        IntentResultPersistenceBarrier persistenceBarrier = new IntentResultPersistenceBarrier();
        // 直连或 Binding 已给出路由时不调用 Intent；其余请求才携带本 Run 的可信 userMessageId 识别。
        Flux<RouteSignalFrame> frames = Flux.defer(() -> {
            if (request.routeRef().get() != null) {
                return Flux.just(RouteSignalFrame.result(RouteSignalResult.of(request.routeRef().get())));
            }
            RouteSignalRequest signalRequest = new RouteSignalRequest(
                                request.runId(),
                                request.user(),
                                request.session(),
                                request.runCommand(),
                                request.attachments(),
                                request.memory(),
                                request.intentQuery(),
                                request.run() == null ? null : request.run().userMessageId());
            return RouteSwitchRerouteContext.authorized(request.runCommand())
                    ? routeSignalService.routeIntentWithProgress(signalRequest)
                    : routeSignalService.routeInitialWithProgress(signalRequest);
        });
        return frames.concatMap(frame -> executeFrame(request, frame, persistenceBarrier));
    }

    Flux<ChatEvent> executeResolved(
            RoutePipelineRequest request,
            RouteSignalResult routeSignal) {
        return Flux.usingWhen(
                Mono.just(request.bindingLifecycle()),
                ignored -> eventPersistenceCoordinator.requireCurrentOwnerRunning(
                                request.executionClaim(), "before-route")
                        .then(eventPersistenceCoordinator.requireCurrentOwnerRunning(
                                request.executionClaim(), "after-route"))
                        .thenMany(Flux.defer(() -> executeResolvedRoute(request, routeSignal, false))),
                ignored -> cleanupUnstartedBinding(request, "complete"),
                (ignored, failure) -> cleanupUnstartedBinding(request, "error"),
                ignored -> cleanupUnstartedBinding(request, "cancel"));
    }

    private Flux<ChatEvent> executeFrame(RoutePipelineRequest request,
                                         RouteSignalFrame frame,
                                         IntentResultPersistenceBarrier persistenceBarrier) {
        if (frame.eventFrame()) {
            return Flux.just(persistenceBarrier.guard(frame.event()));
        }
        if (frame.progressFrame()) {
            return Flux.just(interactionEventFactory.routeProgressEvent(
                    request.runId(), request.session().id(), frame.progress()));
        }
        // Intent 结果必须先成为可恢复事实，避免最终路由更新与事件 NOWAIT 栅栏竞争同一 run 行。
        return persistenceBarrier.awaitBeforeRoute()
                .then(eventPersistenceCoordinator.requireCurrentOwnerRunning(
                        request.executionClaim(), "after-route"))
                .thenMany(Flux.defer(() -> executeResolvedRoute(request, frame.result(), true)));
    }

    private Flux<ChatEvent> executeResolvedRoute(RoutePipelineRequest request,
                                                 RouteSignalResult routeSignal,
                                                 boolean recordIntentRecognition) {
        DomainAgentRerouteState rerouteState =
                domainAgentRefusalCoordinator.rerouteState(request.runCommand());
        if (rerouteState != null) {
            return continueAfterClarifiedDomainAgentRefusal(request, routeSignal, rerouteState);
        }
        if (routeSignal != null && routeSignal.failRunOnIntentFailure()) {
            appliedRouteRecorder.recordIntentSignal(
                    request.user(), request.runCommand(), request.run().id(), routeSignal, null);
            appliedRouteRecorder.completeWithoutRoute(request.user(), request.session().id());
            return Flux.error(new IntentRoutingFailedException(routeSignal.intentFailureReason()));
        }
        RouteResolutionCoordinator.RouteExecutionResolution resolution =
                resolveRoute(request, routeSignal);
        if (resolution.waitingIntentClarification()) {
            appliedRouteRecorder.bindIntentAgentProvider(request.runId());
            Map<String, Object> internalPayload = resolution.intentClarificationPayload();
            request.pendingInteractionPayloadRef().compareAndSet(null, internalPayload);
            return interactionEventFactory.intentClarificationWaitingBody(
                    request.runId(),
                    request.session().id(),
                    ShortTermMemoryContextAssembler.publicInteractionPayload(internalPayload));
        }
        return dispatchResolvedRuntime(request, resolution, recordIntentRecognition);
    }

    private RouteResolutionCoordinator.RouteExecutionResolution resolveRoute(
            RoutePipelineRequest request,
            RouteSignalResult routeSignal) {
        RouteResolutionCoordinator.RouteExecutionResolution resolution =
                routeResolutionCoordinator.resolve(
                        new RouteResolutionCoordinator.RouteResolutionRequest(
                                request.user(),
                                request.session(),
                                request.runCommand(),
                                request.attachments(),
                                request.memory(),
                                request.runId(),
                                request.runtimeBindingLeafId(),
                                request.routeRef().get(),
                                request.bindingRef().get(),
                                request.runtimeSessionModeRef().get(),
                                request.agentMode(),
                                request.bindingLifecycle(),
                                !request.documents().isEmpty(),
                                request.deferredDomainAgentBindingRef()),
                        routeSignal);
        request.routeRef().set(resolution.route());
        request.bindingRef().set(resolution.binding());
        request.runtimeSessionModeRef().set(resolution.runtimeSessionMode());
        return resolution;
    }

    private Flux<ChatEvent> dispatchResolvedRuntime(
            RoutePipelineRequest request,
            RouteResolutionCoordinator.RouteExecutionResolution resolution,
            boolean recordIntentRecognition) {
        Mono<AgentDataPersistenceGate.Decision> preflight = persistenceGate == null
                ? Mono.just(AgentDataPersistenceGate.Decision.allowed(request.persistenceState()))
                : persistenceGate.evaluate(
                        request.user(),
                        resolution.route(),
                        request.persistenceState(),
                        request.forwardHeaders(),
                        request.documents());
        return preflight.flatMapMany(decision -> decision.unsupportedAttachment()
                ? eventPersistenceCoordinator.requireCurrentOwnerRunning(
                                request.executionClaim(), "before-attachment-validation-rejection")
                        .thenMany(Flux.defer(() -> {
                            // 附件拒绝只确认最终选择；Binding 激活和 RouteMemory 补记等待完成事务，不启动 Runtime。
                            persistResolvedRoute(request, resolution, recordIntentRecognition);
                            appliedRouteRecorder.deferRouteMemoryDecision(
                                    request.pendingRouteMemoryDecisionRef(),
                                    new PendingRouteMemoryDecision(
                                            request.user(),
                                            request.session().id(),
                                            request.runId(),
                                            appliedRouteQuery(request, resolution),
                                            resolution.intent(),
                                            resolution.route()));
                            return attachmentFailureExecutor.execute(
                                    request.runId(), request.session().id(), decision.payload());
                        }))
                : dispatchValidatedRuntime(request, resolution, recordIntentRecognition));
    }

    private Flux<ChatEvent> dispatchValidatedRuntime(
            RoutePipelineRequest request,
            RouteResolutionCoordinator.RouteExecutionResolution resolution,
            boolean recordIntentRecognition) {
        if (request.deferredDomainAgentBindingRef().get() == null) {
            return Flux.defer(() -> {
                persistResolvedRoute(request, resolution, recordIntentRecognition);
                return dispatchPersistedRuntime(request, resolution);
            });
        }
        // 配置查询是异步间隔，返回时可能已被 Stop 抢占；物化 Binding 前重新检查执行权。
        return eventPersistenceCoordinator.requireCurrentOwnerRunning(
                        request.executionClaim(), "before-domain-agent-binding-materialization")
                .thenMany(Flux.defer(() -> {
                    RouteResolutionCoordinator.RouteExecutionResolution materialized =
                            routeResolutionCoordinator.materializeDeferredDomainAgentBinding(
                                    resolution,
                                    request.deferredDomainAgentBindingRef(),
                                    request.executionClaim(),
                                    request.bindingLifecycle());
                    request.bindingRef().set(materialized.binding());
                    persistResolvedRoute(request, materialized, recordIntentRecognition);
                    return dispatchPersistedRuntime(request, materialized);
                }));
    }

    private Flux<ChatEvent> dispatchPersistedRuntime(
            RoutePipelineRequest request,
            RouteResolutionCoordinator.RouteExecutionResolution resolution) {
        MemoryContext runtimeMemory = appliedRouteRecorder.recordAppliedRouteDecision(
                new AppliedRouteRecorder.AppliedRouteDecision(
                        request.user(),
                        request.session().id(),
                        request.runId(),
                        appliedRouteQuery(request, resolution),
                        resolution.intent(),
                        resolution.route(),
                        resolution.binding(),
                        request.memory()));
        ChatCommand runtimeCommand = routeResolutionCoordinator.runtimeCommand(
                new RouteResolutionCoordinator.RuntimeCommandRequest(
                        request.runCommand(),
                        request.routeMemoryQuery(),
                        request.documents(),
                        resolution.route(),
                        resolution.intent(),
                        request.runtimeMetadataOverride()));
        return eventPersistenceCoordinator.requireCurrentOwnerRunning(
                        request.executionClaim(), "before-runtime")
                .then(Mono.fromRunnable(() -> appliedRouteRecorder.markRuntimeDispatchStartedRequired(
                        request.run(),
                        resolution.route(),
                        resolution.binding(),
                        request.executionClaim(),
                        request.persistenceState())))
                .thenMany(Flux.defer(() -> executeRuntime(
                        request, resolution, runtimeCommand, runtimeMemory)));
    }

    private String appliedRouteQuery(
            RoutePipelineRequest request,
            RouteResolutionCoordinator.RouteExecutionResolution resolution) {
        return resolution.intent() == null
                ? request.routeMemoryQuery()
                : blankToDefault(request.intentRouteMemoryQuery(), request.routeMemoryQuery());
    }

    private void persistResolvedRoute(
            RoutePipelineRequest request,
            RouteResolutionCoordinator.RouteExecutionResolution resolution,
            boolean recordIntentRecognition) {
        appliedRouteRecorder.bindResolvedRouteRequired(
                request.run(), resolution.route(), resolution.binding(), request.executionClaim(),
                request.persistenceState());
        // 只有受 owner/fencing 保护的路由写入成功，才更新最终 skillId；它不等同于下游已接收请求。
        request.messageSkill().replace(resolution.route().invocationSkillId());
        if (recordIntentRecognition && resolution.intent() != null) {
            appliedRouteRecorder.recordIntent(
                    request.user(),
                    request.runCommand(),
                    request.run().id(),
                    resolution.intent(),
                    resolution.route(),
                    resolution.intentConfidenceThreshold() == null
                            ? 0.0
                            : resolution.intentConfidenceThreshold(),
                    resolution.intentLatencyMs());
        }
    }

    private Flux<ChatEvent> executeRuntime(
            RoutePipelineRequest request,
            RouteResolutionCoordinator.RouteExecutionResolution resolution,
            ChatCommand runtimeCommand,
            MemoryContext runtimeMemory) {
        Flux<ChatEvent> runtimeEvents = switch (resolution.route().type()) {
            case DOMAIN_AGENT -> domainAgentRefusalCoordinator.execute(new DomainAgentRunContext(
                    runtimeCommand,
                    request.runId(),
                    request.run().userMessageId(),
                    request.session(),
                    runtimeMemory,
                    resolution.route(),
                    request.user(),
                    request.routeRef(),
                    request.bindingRef(),
                    request.executionClaim(),
                    request.forwardHeaders(),
                    request.traceContext(),
                    resolution.intent(),
                    request.documents(),
                    new HashSet<>(),
                    0,
                    request.routeMemoryQuery(),
                    request.persistenceState(),
                    request.messageSkill(),
                    request.pendingInteractionPayloadRef(),
                    request.deferredDomainAgentBindingRef(),
                    request.pendingRouteMemoryDecisionRef()));
            case SYSTEM_RESPONSE -> systemResponseExecutor.execute(
                    runtimeCommand, request.runId(), resolution.intent(), resolution.route());
            case AGENT_RUNTIME -> agentRuntimeExecutor.execute(new RuntimeExecutionContext(
                    runtimeCommand,
                    request.runId(),
                    runtimeMemory,
                    resolution.intent(),
                    resolution.route(),
                    request.user(),
                    request.bindingRef().get(),
                    resolution.runtimeSessionMode(),
                    request.forwardHeaders(),
                    request.documents(),
                    request.run() == null ? null : request.run().userMessageId(),
                    request.traceContext()));
        };
        if (resolution.route().type() == RouteType.SYSTEM_RESPONSE) {
            return runtimeEvents;
        }
        return runtimeEvents.doOnSubscribe(ignored -> request.bindingLifecycle().markRuntimeSubscribed());
    }

    private Mono<Void> cleanupUnstartedBinding(RoutePipelineRequest request, String terminationSignal) {
        return bindingCompensator.cleanup(
                request.bindingLifecycle(),
                request.runId(),
                request.session().id(),
                request.bindingRef(),
                terminationSignal);
    }

    private Flux<ChatEvent> continueAfterClarifiedDomainAgentRefusal(
            RoutePipelineRequest request,
            RouteSignalResult routeSignal,
            DomainAgentRerouteState state) {
        DomainAgentRunContext context = new DomainAgentRunContext(
                request.runCommand(),
                request.runId(),
                request.run().userMessageId(),
                request.session(),
                request.memory(),
                null,
                request.user(),
                request.routeRef(),
                request.bindingRef(),
                request.executionClaim(),
                request.forwardHeaders(),
                request.traceContext(),
                null,
                request.documents(),
                state.rejectedDomainAgentIds(),
                state.rerouteCount(),
                request.routeMemoryQuery(),
                request.persistenceState(),
                request.messageSkill(),
                request.pendingInteractionPayloadRef(),
                request.deferredDomainAgentBindingRef(),
                request.pendingRouteMemoryDecisionRef(), request.pendingRouteSwitchAppliedEventRef());
        return domainAgentRefusalCoordinator.continueAfterClarification(
                new DomainAgentRefusalCoordinator.ClarifiedContinuation(
                        context,
                        routeSignal,
                        request.intentRouteMemoryQuery(),
                        request.runtimeMetadataOverride(),
                        request.agentMode()),
                state);
    }

    private String blankToDefault(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }
}
