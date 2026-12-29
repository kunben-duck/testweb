/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import com.huawei.it.ex.one.application.facade.DocumentFacade;
import com.huawei.it.ex.one.application.facade.ResolvedChatAttachments;
import com.huawei.it.ex.one.application.integration.agent.IntentExpertContext;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.service.agentdatapersistence.AgentDataPersistenceGate;
import com.huawei.it.ex.one.application.service.runtime.AgentRuntimeExecutor;
import com.huawei.it.ex.one.application.service.runtime.DeferredDomainAgentBinding;
import com.huawei.it.ex.one.application.service.runtime.RuntimeBindingApplicationService;
import com.huawei.it.ex.one.application.service.runtime.RuntimeExecutionContext;
import com.huawei.it.ex.one.common.trace.TraceContext;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.domain.chat.ChatInteractionRequest;
import com.huawei.it.ex.one.domain.chat.ChatMessage;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.ChatRunMessagePlan;
import com.huawei.it.ex.one.domain.chat.ChatRunMode;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.chat.RunExecutionClaim;
import com.huawei.it.ex.one.domain.chat.RuntimeEvent;
import com.huawei.it.ex.one.domain.intent.IntentDecision;
import com.huawei.it.ex.one.domain.memory.MemoryContext;
import com.huawei.it.ex.one.domain.routing.RouteTarget;
import com.huawei.it.ex.one.domain.routing.RouteType;
import com.huawei.it.ex.one.domain.routing.SensitiveInformationAccessNameResolver;
import com.huawei.it.ex.one.domain.runtime.AgentModeProfile;
import com.huawei.it.ex.one.domain.runtime.RuntimeBinding;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/** Executes the existing user-confirmed route switch continuation workflow. */
final class RouteSwitchContinuationCoordinator {
    private final RouteSwitchContextResolver contextResolver;
    private final InteractionRunLifecycle lifecycle;
    private final AppliedRouteRecorder appliedRouteRecorder;
    private final InteractionEventFactory interactionEventFactory;
    private final ChatEventPersistenceCoordinator eventPersistenceCoordinator;
    private final DomainAgentRefusalCoordinator refusalCoordinator;
    private final AgentRuntimeExecutor runtimeExecutor;
    private final AgentDataPersistenceGate persistenceGate;
    private final RunMemoryContextAssembler memoryAssembler;
    private final DocumentFacade documentFacade;
    private final RuntimeBindingApplicationService runtimeBindingService;
    private final DomainAgentAttachmentValidationFailureExecutor attachmentFailureExecutor =
            new DomainAgentAttachmentValidationFailureExecutor();

    RouteSwitchContinuationCoordinator(
            RuntimeBindingApplicationService runtimeBindingService,
            InteractionRunLifecycle lifecycle,
            AppliedRouteRecorder appliedRouteRecorder,
            InteractionEventFactory interactionEventFactory,
            ChatEventPersistenceCoordinator eventPersistenceCoordinator,
            DomainAgentRefusalCoordinator refusalCoordinator,
            AgentRuntimeExecutor runtimeExecutor) {
        this(runtimeBindingService, lifecycle, appliedRouteRecorder, interactionEventFactory,
                eventPersistenceCoordinator, refusalCoordinator, runtimeExecutor, null);
    }

    RouteSwitchContinuationCoordinator(
            RuntimeBindingApplicationService runtimeBindingService,
            InteractionRunLifecycle lifecycle,
            AppliedRouteRecorder appliedRouteRecorder,
            InteractionEventFactory interactionEventFactory,
            ChatEventPersistenceCoordinator eventPersistenceCoordinator,
            DomainAgentRefusalCoordinator refusalCoordinator,
            AgentRuntimeExecutor runtimeExecutor,
            AgentDataPersistenceGate persistenceGate) {
        this(runtimeBindingService, lifecycle, appliedRouteRecorder, interactionEventFactory,
                eventPersistenceCoordinator, refusalCoordinator, runtimeExecutor, persistenceGate, null);
    }

    RouteSwitchContinuationCoordinator(
            RuntimeBindingApplicationService runtimeBindingService,
            InteractionRunLifecycle lifecycle,
            AppliedRouteRecorder appliedRouteRecorder,
            InteractionEventFactory interactionEventFactory,
            ChatEventPersistenceCoordinator eventPersistenceCoordinator,
            DomainAgentRefusalCoordinator refusalCoordinator,
            AgentRuntimeExecutor runtimeExecutor,
            AgentDataPersistenceGate persistenceGate,
            RunMemoryContextAssembler memoryAssembler) {
        this(runtimeBindingService, lifecycle, appliedRouteRecorder, interactionEventFactory,
                eventPersistenceCoordinator, refusalCoordinator, runtimeExecutor, persistenceGate,
                memoryAssembler, new SensitiveInformationAccessNameResolver(""));
    }

    RouteSwitchContinuationCoordinator(
            RuntimeBindingApplicationService runtimeBindingService,
            InteractionRunLifecycle lifecycle,
            AppliedRouteRecorder appliedRouteRecorder,
            InteractionEventFactory interactionEventFactory,
            ChatEventPersistenceCoordinator eventPersistenceCoordinator,
            DomainAgentRefusalCoordinator refusalCoordinator,
            AgentRuntimeExecutor runtimeExecutor,
            AgentDataPersistenceGate persistenceGate,
            RunMemoryContextAssembler memoryAssembler,
            SensitiveInformationAccessNameResolver sensitiveInformationResolver) {
        this(runtimeBindingService, lifecycle, appliedRouteRecorder, interactionEventFactory,
                eventPersistenceCoordinator, refusalCoordinator, runtimeExecutor, persistenceGate,
                memoryAssembler, sensitiveInformationResolver, null);
    }

    RouteSwitchContinuationCoordinator(
            RuntimeBindingApplicationService runtimeBindingService,
            InteractionRunLifecycle lifecycle,
            AppliedRouteRecorder appliedRouteRecorder,
            InteractionEventFactory interactionEventFactory,
            ChatEventPersistenceCoordinator eventPersistenceCoordinator,
            DomainAgentRefusalCoordinator refusalCoordinator,
            AgentRuntimeExecutor runtimeExecutor,
            AgentDataPersistenceGate persistenceGate,
            RunMemoryContextAssembler memoryAssembler,
            SensitiveInformationAccessNameResolver sensitiveInformationResolver,
            DocumentFacade documentFacade) {
        this.contextResolver = new RouteSwitchContextResolver(
                runtimeBindingService, sensitiveInformationResolver);
        this.runtimeBindingService = runtimeBindingService;
        this.lifecycle = lifecycle;
        this.appliedRouteRecorder = appliedRouteRecorder;
        this.interactionEventFactory = interactionEventFactory;
        this.eventPersistenceCoordinator = eventPersistenceCoordinator;
        this.refusalCoordinator = refusalCoordinator;
        this.runtimeExecutor = runtimeExecutor;
        this.persistenceGate = persistenceGate;
        this.memoryAssembler = memoryAssembler;
        this.documentFacade = documentFacade;
    }

    Flux<ChatEvent> execute(Request request) {
        ChatInteractionRequest interaction = request.claim().request();
        boolean beforeIntent = RouteSwitchRerouteContext.beforeIntent(interaction);
        RouteSwitchRerouteContext reroute = beforeIntent ? RouteSwitchRerouteContext.require(interaction) : null;
        RouteSwitchInput input = contextResolver.input(
                interaction, request.claim());
        RuntimeEvent responseEvent = interactionEventFactory.routeSwitchResponseEvent(
                request.runId(),
                request.session().id(),
                interaction,
                request.claim().responsePayload());
        RouteTarget route = beforeIntent
                ? RouteTarget.domainAgent(input.currentTargetId(), reroute.state().currentRouteSource(),
                1.0, "pending confirmed intent reroute")
                : contextResolver.target(interaction, input);
        ChatRunMessagePlan messagePlan = switchMessagePlan(request, interaction, input);
        AtomicReference<RuntimeBinding> bindingRef = new AtomicReference<>();
        CreateChatRunContext createContext = new CreateChatRunContext(
                request.runId(),
                request.user(),
                request.session().id(),
                route,
                null,
                beforeIntent ? IntentExpertContext.withScope(
                        lifecycle.metadata(interaction), reroute.expertScope()) : lifecycle.metadata(interaction),
                ChatRunMode.NEXT,
                interaction.userMessageId(),
                interaction.userMessageId(),
                request.startAttempt() == null ? null : request.startAttempt().channel());
        ChatRun run = beforeIntent
                ? lifecycle.createConfirmedReroute(createContext, interaction, reroute.expertScope())
                : lifecycle.create(createContext, interaction);
        lifecycle.trackRun(
                request.startAttempt(), run, "after-domain-switch-run-create");
        RunExecutionClaim executionClaim;
        try {
            executionClaim = lifecycle.startExecution(run, interaction);
        } catch (RuntimeException ex) {
            return lifecycle.failInitialization(run, interaction, ex);
        }
        lifecycle.trackExecution(
                request.startAttempt(),
                executionClaim,
                "after-domain-switch-execution-create");
        return executeStarted(request, new SwitchStart(interaction, beforeIntent, reroute, input, responseEvent,
                route, messagePlan, bindingRef, executionClaim));
    }

    private ChatRunMessagePlan switchMessagePlan(Request request, ChatInteractionRequest interaction,
                                                  RouteSwitchInput input) {
        ChatMessage userMessage = new ChatMessage(
                interaction.userMessageId(),
                request.user().tenantId(),
                request.user().ownerUserId(),
                request.session().id(),
                "user",
                input.originalQuery(),
                null,
                Instant.now());
        return new ChatRunMessagePlan(
                ChatRunMode.NEXT,
                interaction.userMessageId(),
                userMessage,
                null);
    }

    private record SwitchStart(ChatInteractionRequest interaction, boolean beforeIntent,
                               RouteSwitchRerouteContext reroute, RouteSwitchInput input, RuntimeEvent responseEvent,
                               RouteTarget route, ChatRunMessagePlan messagePlan,
                               AtomicReference<RuntimeBinding> bindingRef, RunExecutionClaim executionClaim) { }

    private Flux<ChatEvent> executeStarted(Request request, SwitchStart started) {
        AtomicReference<RouteTarget> routeRef = new AtomicReference<>(started.route());
        AtomicReference<Map<String, Object>> pendingInteractionPayloadRef = new AtomicReference<>();
        AssistantAssembly assistant = new AssistantAssembly(started.beforeIntent() ? started.reroute().persistenceState() : null);
        AtomicReference<DeferredDomainAgentBinding> deferredDomainAgentBindingRef = new AtomicReference<>();
        AtomicReference<PendingRouteMemoryDecision> pendingRouteMemoryDecisionRef = new AtomicReference<>();
        AtomicReference<PendingRouteSwitchAppliedEvent> pendingRouteSwitchAppliedEventRef =
                new AtomicReference<>();
        RunEventPipelineContext pipelineContext = new RunEventPipelineContext(
                request.user(),
                request.session(),
                started.messagePlan(),
                routeRef,
                started.bindingRef(),
                assistant,
                request.runId(),
                started.executionClaim(),
                pendingInteractionPayloadRef,
                started.interaction(),
                request.startAttempt(),
                documentIds(request.resolvedAttachments()),
                deferredDomainAgentBindingRef,
                pendingRouteMemoryDecisionRef,
                pendingRouteSwitchAppliedEventRef);
        StartedSwitchContext context = new StartedSwitchContext(
                request,
                started.interaction(),
                started.input(),
                started.route(),
                started.responseEvent(),
                started.executionClaim(),
                routeRef,
                started.bindingRef(),
                assistant,
                pendingInteractionPayloadRef,
                deferredDomainAgentBindingRef,
                pendingRouteMemoryDecisionRef,
                pendingRouteSwitchAppliedEventRef);
        try {
            return eventPersistenceCoordinator.executeAfterRunStarted(
                    pipelineContext, () -> executeAfterStart(context));
        } catch (RuntimeException ex) {
            return lifecycle.failContinuation(pipelineContext, ex);
        }
    }

    private Flux<ChatEvent> executeAfterStart(StartedSwitchContext context) {
        if (RouteSwitchRerouteContext.beforeIntent(context.interaction()) && context.input().approved()) {
            return executeConfirmedReroute(context);
        }
        // Gate 先于 Binding 变更；通过后的 DomainAgent 切换仍需在短事务内再次验证执行权。
        Mono<AgentDataPersistenceGate.Decision> preflight = !context.input().approved() || persistenceGate == null
                ? Mono.just(AgentDataPersistenceGate.Decision.allowed(
                        context.assistant().persistenceState()))
                : persistenceGate.evaluate(
                        context.request().user(),
                        context.route(),
                        context.assistant().persistenceState(),
                        context.request().forwardHeaders(),
                        context.request().resolvedAttachments().documents());
        return preflight.flatMapMany(decision -> decision.unsupportedAttachment()
                ? eventPersistenceCoordinator.requireCurrentOwnerRunning(
                                context.executionClaim(), "before-route-switch-attachment-rejection")
                        .thenMany(Flux.defer(() -> executeUnsupportedAttachment(context, decision)))
                : Flux.defer(() -> executeAfterPolicy(context)));
    }

    private Flux<ChatEvent> executeConfirmedReroute(StartedSwitchContext context) {
        Sinks.One<Void> confirmed = Sinks.one();
        // concat 的发出顺序不是提交顺序，必须等响应卡片 ACK 后才能更新 Run 或开始 Intent。
        return Flux.concat(Flux.just(new PersistenceAcknowledgedEvent(context.responseEvent(), confirmed)),
                confirmed.asMono().then(eventPersistenceCoordinator.requireCurrentOwnerRunning(
                                context.executionClaim(), "before-confirmed-intent"))
                        .thenMany(Flux.defer(() -> confirmedRerouteBody(context))));
    }

    private Flux<ChatEvent> confirmedRerouteBody(StartedSwitchContext context) {
        Request request = context.request();
        RouteSwitchRerouteContext saved = RouteSwitchRerouteContext.require(context.interaction());
        RuntimeBinding binding = runtimeBindingService.resumeForConfirmedReroute(
                context.interaction(), context.executionClaim(), saved.state().currentTargetId());
        context.bindingRef().set(binding);
        appliedRouteRecorder.bindResolvedRouteRequired(request.runId(), context.route(), binding,
                context.executionClaim(), context.assistant().persistenceState());
        ChatCommand command = new ChatCommand(null, request.user().tenantId(), request.user().ownerUserId(),
                request.session().id(), null, request.session().channel(), saved.originalQuery(),
                request.resolvedAttachments().attachments(), runtimeMetadata(request), null, null,
                ChatRunMode.NEXT, context.interaction().assistantMessageId(), null, null, null,
                null, null, null, Map.of(), null, null, request.agentMode(), null, null,
                saved.expertScope() == null ? request.intentAccessName() : saved.expertScope().intentAccessName(),
                saved.expertScope());
        MemoryContext memory = memoryAssembler == null ? MemoryContext.empty() : memoryAssembler.assemble(
                command, request.session().currentLeafMessageId(), context.interaction().userMessageId());
        DomainAgentRunContext source = new DomainAgentRunContext(command, request.runId(),
                context.interaction().userMessageId(), request.session(), memory, context.route(), request.user(),
                context.routeRef(), context.bindingRef(), context.executionClaim(), request.forwardHeaders(),
                request.traceContext(), null, request.resolvedAttachments().documents(),
                saved.state().rejectedDomainAgentIds(), saved.state().rerouteCount(), saved.routeQuery(),
                context.assistant().persistenceState(), context.assistant().messageSkill(),
                context.pendingInteractionPayloadRef(), context.deferredDomainAgentBindingRef(),
                context.pendingRouteMemoryDecisionRef(), context.pendingRouteSwitchAppliedEventRef());
        return refusalCoordinator.rerouteConfirmed(source, saved.state(), context.interaction().id(), request.agentMode());
    }

    private Flux<ChatEvent> executeUnsupportedAttachment(
            StartedSwitchContext context,
            AgentDataPersistenceGate.Decision decision) {
        Request request = context.request();
        DeferredDomainAgentBinding deferred =
                contextResolver.prepareDomainAgentBindingForUnsupportedAttachment(
                        context.interaction(),
                        context.input(),
                        new RouteSwitchBindingRequest(
                                request.user(),
                                request.session(),
                                request.runId(),
                                request.agentMode(),
                                context.executionClaim()));
        RuntimeBinding binding = deferred.candidate();
        context.deferredDomainAgentBindingRef().set(deferred);
        context.bindingRef().set(binding);
        appliedRouteRecorder.bindResolvedRouteRequired(
                request.runId(), context.route(), binding, context.executionClaim(),
                context.assistant().persistenceState());
        context.assistant().messageSkill().replace(context.route().invocationSkillId());
        IntentDecision switchIntent = appliedRouteRecorder.routeSwitchIntent(
                context.interaction(), context.route());
        appliedRouteRecorder.deferRouteMemoryDecision(
                context.pendingRouteMemoryDecisionRef(),
                new PendingRouteMemoryDecision(
                        request.user(),
                        request.session().id(),
                        request.runId(),
                        context.input().candidateRouteQuery(),
                        switchIntent,
                        context.route()));
        // 确认已受理不等于切换已生效；成功标识与候选 Binding 在 run.completed 事务中一起提交。
        PendingRouteSwitchAppliedEvent pendingAppliedEvent = new PendingRouteSwitchAppliedEvent(
                interactionEventFactory.routeSwitchAppliedEvent(
                        request.runId(),
                        request.session().id(),
                        context.interaction(),
                        context.route(),
                        binding),
                binding.id());
        if (!context.pendingRouteSwitchAppliedEventRef().compareAndSet(null, pendingAppliedEvent)) {
            throw new IllegalStateException("Route-switch applied event is already pending for run: "
                    + request.runId());
        }
        return Flux.concat(
                Flux.just(context.responseEvent()),
                attachmentFailureExecutor.execute(
                        request.runId(), request.session().id(), decision.payload()));
    }

    private Flux<ChatEvent> executeAfterPolicy(StartedSwitchContext context) {
        Request request = context.request();
        ChatCommand command = context.input().approved()
                ? runtimeCommand(request, context.interaction(), context.input(), context.route())
                : null;
        RouteSwitchBindingSelection selection = contextResolver.selectBinding(
                context.interaction(),
                context.input(),
                new RouteSwitchBindingRequest(
                        request.user(),
                        request.session(),
                        request.runId(),
                        request.agentMode(),
                        context.executionClaim()));
        RuntimeBinding binding = selection.binding();
        context.bindingRef().set(binding);
        if (context.input().approved()) {
            appliedRouteRecorder.bindResolvedRouteRequired(
                    context.request().runId(), context.route(), binding, context.executionClaim(),
                    context.assistant().persistenceState());
            context.assistant().messageSkill().replace(context.route().invocationSkillId());
        } else {
            // 拒绝切换不会启动下游，保留原有 best-effort 诊断更新语义。
            appliedRouteRecorder.bindResolvedRoute(
                    context.request().runId(), context.route(), binding);
        }
        Flux<ChatEvent> body = context.input().approved()
                ? approvedBody(context, selection, command)
                : declinedBody(context.request(), context.interaction());
        return Flux.concat(Flux.just(context.responseEvent()), body);
    }

    private Flux<ChatEvent> approvedBody(
            StartedSwitchContext context,
            RouteSwitchBindingSelection selection,
            ChatCommand command) {
        Request request = context.request();
        ChatInteractionRequest interaction = context.interaction();
        RouteSwitchInput input = context.input();
        RouteTarget route = context.route();
        RuntimeBinding binding = selection.binding();
        IntentDecision switchIntent = appliedRouteRecorder.routeSwitchIntent(interaction, route);
        MemoryContext sourceMemory = memoryAssembler == null
                ? MemoryContext.empty()
                : memoryAssembler.assemble(
                        command, request.session().currentLeafMessageId(), interaction.userMessageId());
        MemoryContext runtimeMemory = appliedRouteRecorder.recordAppliedRouteDecision(
                new AppliedRouteRecorder.AppliedRouteDecision(
                        request.user(),
                        request.session().id(),
                        request.runId(),
                        input.candidateRouteQuery(),
                        switchIntent,
                        route,
                        binding,
                        sourceMemory));
        ApprovedSwitchContext approved = new ApprovedSwitchContext(
                context, selection, command, runtimeMemory, switchIntent);
        Flux<ChatEvent> body = route.type() == RouteType.DOMAIN_AGENT
                ? executeDomainAgent(approved)
                : executeRelay(approved);
        return Flux.concat(
                Flux.just(interactionEventFactory.routeSwitchAppliedEvent(
                        request.runId(),
                        request.session().id(),
                        interaction,
                        route,
                        binding)),
                body);
    }

    private ChatCommand runtimeCommand(Request request,
                                       ChatInteractionRequest interaction,
                                       RouteSwitchInput input,
                                       RouteTarget route) {
        return new ChatCommand(
                null,
                request.user().tenantId(),
                request.user().ownerUserId(),
                request.session().id(),
                null,
                null,
                input.originalQuery(),
                request.resolvedAttachments().attachments(),
                runtimeMetadata(request),
                route.type() == RouteType.DOMAIN_AGENT ? "DOMAIN_AGENT" : null,
                route.type() == RouteType.DOMAIN_AGENT ? input.candidateTargetId() : null,
                ChatRunMode.NEXT,
                interaction.assistantMessageId(),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                request.agentMode(),
                null,
                null,
                request.intentAccessName(),
                null);
    }

    private Map<String, Object> responseMetadata(ChatInteractionClaimResult claim) {
        Object value = claim == null || claim.responsePayload() == null
                ? null
                : claim.responsePayload().get("metadata");
        if (!(value instanceof Map<?, ?> metadata) || metadata.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        metadata.forEach((key, item) -> {
            if (key instanceof String name && item != null) {
                copy.put(name, item);
            }
        });
        return copy.isEmpty() ? Map.of() : Map.copyOf(copy);
    }

    private Flux<ChatEvent> executeDomainAgent(ApprovedSwitchContext approved) {
        StartedSwitchContext context = approved.startedSwitch();
        Request request = context.request();
        DomainAgentRunContext domainContext = new DomainAgentRunContext(
                approved.command(),
                request.runId(),
                context.interaction().userMessageId(),
                request.session(),
                approved.runtimeMemory(),
                context.route(),
                request.user(),
                context.routeRef(),
                context.bindingRef(),
                context.executionClaim(),
                request.forwardHeaders(),
                request.traceContext(),
                approved.switchIntent(),
                request.resolvedAttachments().documents(),
                new HashSet<>(),
                0,
                context.input().candidateRouteQuery(),
                context.assistant().persistenceState(),
                context.assistant().messageSkill(),
                context.pendingInteractionPayloadRef(),
                context.deferredDomainAgentBindingRef(),
                context.pendingRouteMemoryDecisionRef());
        return eventPersistenceCoordinator.requireCurrentOwnerRunning(
                        context.executionClaim(), "before-route-switch-domain-agent")
                .then(Mono.fromRunnable(() -> appliedRouteRecorder.markRuntimeDispatchStartedRequired(
                        request.runId(),
                        context.route(),
                        context.bindingRef().get(),
                        context.executionClaim(),
                        context.assistant().persistenceState())))
                .thenMany(Flux.defer(() -> refusalCoordinator.execute(domainContext)));
    }

    private Flux<ChatEvent> executeRelay(ApprovedSwitchContext approved) {
        StartedSwitchContext context = approved.startedSwitch();
        Request request = context.request();
        return eventPersistenceCoordinator.requireCurrentOwnerRunning(
                        context.executionClaim(), "before-route-switch-relay")
                .then(Mono.fromRunnable(() -> appliedRouteRecorder.markRuntimeDispatchStartedRequired(
                        request.runId(),
                        context.route(),
                        context.bindingRef().get(),
                        context.executionClaim(),
                        context.assistant().persistenceState())))
                .thenMany(Flux.defer(() -> runtimeExecutor.execute(
                        new RuntimeExecutionContext(
                                approved.command(),
                                request.runId(),
                                approved.runtimeMemory(),
                                approved.switchIntent(),
                                context.route(),
                                request.user(),
                                approved.selection().binding(),
                                approved.selection().sessionMode(),
                                request.forwardHeaders(),
                                request.resolvedAttachments().documents(),
                                context.interaction().userMessageId(),
                                request.traceContext()))));
    }

    private Map<String, Object> runtimeMetadata(Request request) {
        Map<String, Object> metadata = responseMetadata(request.claim());
        if (request.resolvedAttachments().documents().isEmpty()) {
            return metadata;
        }
        if (documentFacade == null) {
            throw new IllegalStateException("路由切换附件缺少文档metadata组装器");
        }
        return documentFacade.replaceRuntimeDocumentMetadata(
                metadata, request.resolvedAttachments().documents());
    }

    private List<String> documentIds(ResolvedChatAttachments attachments) {
        if (attachments.documents().isEmpty()) {
            return List.of();
        }
        Map<String, Boolean> ids = new LinkedHashMap<>();
        attachments.documents().forEach(document -> {
            if (document != null && document.id() != null && !document.id().isBlank()) {
                ids.putIfAbsent(document.id(), Boolean.TRUE);
            }
        });
        return List.copyOf(ids.keySet());
    }

    private Flux<ChatEvent> declinedBody(
            Request request,
            ChatInteractionRequest interaction) {
        appliedRouteRecorder.completeWithoutRoute(
                request.user(), request.session().id());
        return Flux.just(interactionEventFactory.routeSwitchDeclinedEvent(
                request.runId(), request.session().id(), interaction));
    }

    record Request(
            UserContext user,
            ChatInteractionClaimResult claim,
            String runId,
            ChatSession session,
            RuntimeForwardHeaders forwardHeaders,
            TraceContext traceContext,
            RunStartAttempt startAttempt,
            AgentModeProfile agentMode,
            String intentAccessName,
            ResolvedChatAttachments resolvedAttachments
    ) {
        Request {
            resolvedAttachments = resolvedAttachments == null
                    ? ResolvedChatAttachments.empty()
                    : resolvedAttachments;
        }
    }

    private record StartedSwitchContext(
            Request request,
            ChatInteractionRequest interaction,
            RouteSwitchInput input,
            RouteTarget route,
            RuntimeEvent responseEvent,
            RunExecutionClaim executionClaim,
            AtomicReference<RouteTarget> routeRef,
            AtomicReference<RuntimeBinding> bindingRef,
            AssistantAssembly assistant,
            AtomicReference<Map<String, Object>> pendingInteractionPayloadRef,
            AtomicReference<DeferredDomainAgentBinding> deferredDomainAgentBindingRef,
            AtomicReference<PendingRouteMemoryDecision> pendingRouteMemoryDecisionRef,
            AtomicReference<PendingRouteSwitchAppliedEvent> pendingRouteSwitchAppliedEventRef
    ) {
    }

    private record ApprovedSwitchContext(
            StartedSwitchContext startedSwitch,
            RouteSwitchBindingSelection selection,
            ChatCommand command,
            MemoryContext runtimeMemory,
            IntentDecision switchIntent
    ) {
    }
}
