/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.routing;

import com.huawei.it.ex.one.application.config.IntentFailureStrategy;
import com.huawei.it.ex.one.application.config.RouteSignalProperties;
import com.huawei.it.ex.one.application.integration.agent.IntentExpertContext;
import com.huawei.it.ex.one.application.integration.agent.SelectedIntentContext;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHookPublisher;
import com.huawei.it.ex.one.application.integration.intent.IntentAgentRouteFrame;
import com.huawei.it.ex.one.application.integration.intent.IntentAgentRouteRequest;
import com.huawei.it.ex.one.application.integration.intent.IntentAgentRouteResult;
import com.huawei.it.ex.one.application.integration.intent.IntentAgentRuntime;
import com.huawei.it.ex.one.application.integration.intent.IntentRecognitionResult;
import com.huawei.it.ex.one.application.integration.usecase.UseCaseLibraryClient;
import com.huawei.it.ex.one.application.integration.usecase.UseCaseMatchRequest;
import com.huawei.it.ex.one.application.service.memory.RouteMemoryApplicationService;
import com.huawei.it.ex.one.application.service.memory.ShortTermMemoryContextAssembler;
import com.huawei.it.ex.one.common.error.SystemErrorCode;
import com.huawei.it.ex.one.common.error.SystemErrorLogEntry;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.AttachmentRef;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatRunMode;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.chat.RuntimeEvent;
import com.huawei.it.ex.one.domain.intent.IntentDecision;
import com.huawei.it.ex.one.domain.intent.IntentServiceIdentity;
import com.huawei.it.ex.one.domain.intent.TaskComplexity;
import com.huawei.it.ex.one.domain.memory.MemoryContext;
import com.huawei.it.ex.one.domain.memory.RouteMemoryContext;
import com.huawei.it.ex.one.domain.routing.RouteTarget;
import com.huawei.it.ex.one.domain.routing.RouteType;
import com.huawei.it.ex.one.domain.routing.RoutingPolicy;
import com.huawei.it.ex.one.domain.usecase.UseCaseMatchResult;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 可选路由信号编排服务。
 *
 * <p>该服务是 FinanceEXChatService 与外部用例库/意图服务之间的应用层防腐层。它确保两个外部
 * 信号都可通过配置关闭；关闭时不发起 HTTP 调用，异常时不阻断聊天主链路，而是降级到下一路由阶段或
 * Relay Runtime。</p>
 */
@Service
public class RouteSignalApplicationService {
    private ChatFlowHookPublisher hooks = ChatFlowHookPublisher.NOOP;

    @Autowired(required = false)
    void setFlowHooks(ChatFlowHookPublisher publisher) {
        this.hooks = publisher;
    }

    private static final AppLogger log = AppLoggerFactory.getLogger(RouteSignalApplicationService.class);

    private final UseCaseLibraryClient useCaseLibraryClient;
    private final IntentAgentRuntime intentAgentRuntime;
    private final RoutingPolicy routingPolicy;
    private final RouteSignalProperties properties;
    private final RouteMemoryApplicationService routeMemoryService;
    private final ShortTermMemoryContextAssembler shortTermMemoryAssembler;
    private final IntentRecognitionRecordService intentRecordService;

    /**
     * 创建可选路由信号编排服务。
     *
     * @param useCaseLibraryClient 用例库 HTTP 端口；仅在配置开启时调用。
     * @param intentAgentRuntime 意图路由 Agent；仅在配置开启时调用。
     * @param routingPolicy 纯领域路由策略。
     * @param properties 外部路由信号开关配置。
     */
    @Autowired
    public RouteSignalApplicationService(UseCaseLibraryClient useCaseLibraryClient, IntentAgentRuntime intentAgentRuntime,
                                         RoutingPolicy routingPolicy, RouteSignalProperties properties,
                                         RouteMemoryApplicationService routeMemoryService,
                                         ShortTermMemoryContextAssembler shortTermMemoryAssembler,
                                         IntentRecognitionRecordService intentRecordService) {
        this.useCaseLibraryClient = useCaseLibraryClient;
        this.intentAgentRuntime = intentAgentRuntime;
        this.routingPolicy = routingPolicy;
        this.properties = properties;
        this.routeMemoryService = routeMemoryService;
        this.shortTermMemoryAssembler = shortTermMemoryAssembler;
        this.intentRecordService = intentRecordService;
    }

    public RouteSignalApplicationService(UseCaseLibraryClient useCaseLibraryClient, IntentAgentRuntime intentAgentRuntime,
                                         RoutingPolicy routingPolicy, RouteSignalProperties properties,
                                         RouteMemoryApplicationService routeMemoryService,
                                         ShortTermMemoryContextAssembler shortTermMemoryAssembler) {
        this(useCaseLibraryClient, intentAgentRuntime, routingPolicy, properties, routeMemoryService,
                shortTermMemoryAssembler, null);
    }

    public RouteSignalApplicationService(UseCaseLibraryClient useCaseLibraryClient, IntentAgentRuntime intentAgentRuntime,
                                         RoutingPolicy routingPolicy, RouteSignalProperties properties,
                                         RouteMemoryApplicationService routeMemoryService) {
        this(useCaseLibraryClient, intentAgentRuntime, routingPolicy, properties, routeMemoryService, null);
    }

    public RouteSignalApplicationService(UseCaseLibraryClient useCaseLibraryClient, IntentAgentRuntime intentAgentRuntime,
                                         RoutingPolicy routingPolicy, RouteSignalProperties properties) {
        this(useCaseLibraryClient, intentAgentRuntime, routingPolicy, properties, null, null);
    }

    /**
     * 解析没有 active RuntimeBinding 可直接续接时的首轮路由。
     *
     * <p>默认情况下两个外部信号都关闭，方法会直接返回 Relay Runtime 路由。任一信号开启后，只调用开启
     * 的服务；服务失败按未命中处理，不向前端抛出外部依赖异常。</p>
     *
     * @param user 当前服务端身份上下文。
     * @param session 当前聊天会话。
     * @param command 本轮聊天命令。
     * @param attachments 本轮附件引用。
     * @param memory 本轮运行上下文快照。
     * @return 首轮路由信号结果。
     */
    public RouteSignalResult routeInitial(UserContext user, ChatSession session, ChatCommand command,
                                          List<AttachmentRef> attachments, MemoryContext memory) {
        return routeInitialWithProgress(user, session, command, attachments, memory)
                .filter(RouteSignalFrame::resultFrame)
                .map(RouteSignalFrame::result)
                .blockLast();
    }

    /**
     * 解析首轮路由，并在外部路由调用前先输出可落库的进度帧。
     *
     * <p>阻塞式 use-case/intent HTTP 调用放在 boundedElastic，避免占住 Servlet 或事件写入线程。</p>
     */
    public Flux<RouteSignalFrame> routeInitialWithProgress(UserContext user, ChatSession session, ChatCommand command,
                                                           List<AttachmentRef> attachments, MemoryContext memory) {
        return routeInitialWithProgress(new RouteSignalRequest(null, user, session, command, attachments, memory));
    }

    /**
     * 解析首轮路由，并允许 IntentAgent 返回带 runId/sessionId 的标准事件。
     */
    public Flux<RouteSignalFrame> routeInitialWithProgress(RouteSignalRequest request) {
        return Flux.defer(() -> routeInitialFrames(request));
    }

    /** 用户已确认重新识别时直接执行 Intent，不让用例库提前选择技能。 */
    public Flux<RouteSignalFrame> routeIntentWithProgress(RouteSignalRequest request) {
        return Flux.defer(() -> intentOrFallbackFrames(request));
    }

    private Flux<RouteSignalFrame> routeInitialFrames(RouteSignalRequest request) {
        UserContext user = request.user();
        ChatSession session = request.session();
        ChatCommand command = request.command();
        List<AttachmentRef> attachments = request.attachments();
        MemoryContext memory = request.memory();
        // 聚合专家必须使用自己的 Intent 范围，不能被通用用例库提前路由到范围外技能。
        if ((command == null || command.intentExpertScope() == null)
                && properties.useCaseLibraryEnabled()) {
            return Flux.just(RouteSignalFrame.progress(progress("use_case_matching",
                            "正在匹配可用能力", Map.of())))
                    .concatWith(Mono.fromCallable(() -> routingPolicy.decideFromUseCase(
                                    matchUseCase(user, session, command, attachments, memory)))
                            .subscribeOn(Schedulers.boundedElastic())
                            .flatMapMany(useCaseRoute -> useCaseRoute.type() == RouteType.DOMAIN_AGENT
                                    ? Flux.just(RouteSignalFrame.result(RouteSignalResult.of(useCaseRoute)))
                                    : intentOrFallbackFrames(request)));
        }

        return intentOrFallbackFrames(request);
    }

    private Flux<RouteSignalFrame> intentOrFallbackFrames(RouteSignalRequest request) {
        String runId = request.runId();
        UserContext user = request.user();
        ChatSession session = request.session();
        ChatCommand command = request.command();
        MemoryContext memory = request.memory();
        if (properties.intentEnabled()) {
            ChatCommand intentCommand = commandWithMessage(command, request.intentQuery());
            String routeTrigger = routeTrigger(intentCommand);
            Map<String, Object> lastRejectReason = lastIntentRejectReason(intentCommand);
            IntentRouteRequest routeRequest = new IntentRouteRequest(
                    user, session, intentCommand, memory, routeTrigger, lastRejectReason, runId);
            MemoryContext intentMemory = memoryWithRouteContext(routeRequest);
            // messageId 来自已受理 Run 的 user 消息；进度事件和最终决策分别沿原事件/路由通道返回。
            var intentRequest = new IntentAgentRouteRequest(
                    user, session, intentCommand, intentMemory, runId, routeTrigger, request.userMessageId());
            hooks.beforeIntent(intentRequest);
            return intentAgentRuntime.route(intentRequest)
                    .concatMap(frame -> toRouteSignalFrames(routeRequest, intentMemory, frame))
                    .onErrorResume(ex -> {
                        String reason = "intent agent stream failed: "
                                + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
                        log.warn(SystemErrorLogEntry.builder(SystemErrorCode.INTENT_DECISION_STREAM_FAILED,
                                        "IntentDecision event stream failed; applying configured failure strategy")
                                .sessionId(session.id())
                                .operation("intent.stream")
                                .attribute("failureStrategy", properties.intentFailureStrategy())
                                .build(), ex);
                        return intentFailureFrames(routeRequest, degradedIntent(reason), 0L, reason);
                    });
        }

        RouteTarget fallback = scopedRoute(
                RouteTarget.agentRuntime("route-signal", 0.0,
                        "use case library and intent service disabled or not matched"),
                command);
        return Flux.just(RouteSignalFrame.result(RouteSignalResult.of(fallback)));
    }

    private ChatCommand commandWithMessage(ChatCommand command, String message) {
        if (command == null || Objects.equals(command.message(), message)) {
            return command;
        }
        return new ChatCommand(command.commandId(), command.tenantId(), command.userId(), command.sessionId(),
                command.conversationId(), command.channel(), message, command.attachments(), command.metadata(),
                command.targetType(), command.targetId(), command.runMode(), command.parentMessageId(),
                command.editedMessageId(), command.regeneratedMessageId(), command.routeTrigger(),
                command.interactionId(), command.approved(), command.scope(), command.questionnaireAnswers(),
                command.appId(), command.appName(), command.agentMode(), command.interactionAction(),
                command.language(), command.intentAccessName(), command.intentExpertScope());
    }

    private Flux<RouteSignalFrame> toRouteSignalFrames(IntentRouteRequest request, MemoryContext intentMemory,
                                                       IntentAgentRouteFrame frame) {
        if (frame.eventFrame()) {
            return Flux.just(RouteSignalFrame.event(frame.event()));
        }
        return intentResultFrames(request, intentMemory, frame.result());
    }

    private Flux<RouteSignalFrame> intentResultFrames(IntentRouteRequest request, MemoryContext intentMemory,
                                                      IntentAgentRouteResult agentResult) {
        IntentRecognitionResult result = agentResult == null ? null : agentResult.recognitionResult();
        long latencyMs = agentResult == null ? 0L : agentResult.latencyMs();
        if (result == null) {
            return intentFailureFrames(request, null, latencyMs, "intent agent returned empty result");
        }
        if (result.status() == IntentRecognitionResult.Status.FAILED_OR_DEGRADED) {
            return intentFailureFrames(request, result.decision(), latencyMs, intentFailureReason(result.decision()));
        }
        if (result.waitingClarification()) {
            return waitingClarificationFrames(request, intentMemory, result, latencyMs);
        }
        IntentDecision intent = result == null ? null : result.decision();
        if (intent != null && intent.complexity() == TaskComplexity.NEED_CLARIFICATION) {
            if (clarificationRoundLimitReached(request)) {
                RouteSignalResult routeResult = RouteSignalResult.ofIntent(RouteTarget.agentRuntime(IntentAgentRuntime.PROVIDER, 0.0,
                        "intent clarification max rounds exceeded"),
                        intent, latencyMs, routingPolicy.intentConfidenceThreshold());
                return intentResultAndRouteFrames(request, routeResult, intent, latencyMs, "DEGRADED");
            }
            Map<String, Object> clarificationPayload = intentClarificationPayload(
                    request.command(), result, request.routeTrigger(), intentMemory);
            return Flux.just(RouteSignalFrame.result(RouteSignalResult.waitingIntentClarification(
                    clarificationPayload,
                    latencyMs,
                    routingPolicy.intentConfidenceThreshold(),
                    result.intentSessionId(),
                    result.intentRequestId())));
        }
        RouteTarget route = scopedRoute(
                routingPolicy.decideFromIntent(request.command(), intentMemory, intent, request.user()),
                request.command());
        RouteSignalResult routeResult = RouteSignalResult.ofIntent(route,
                intent, latencyMs, routingPolicy.intentConfidenceThreshold());
        return intentResultAndRouteFrames(request, routeResult, intent, latencyMs,
                routeAction(result, intent, route));
    }

    private Flux<RouteSignalFrame> waitingClarificationFrames(IntentRouteRequest request, MemoryContext intentMemory,
                                                              IntentRecognitionResult result, long latencyMs) {
        recordAmbiguousIntent(request, result, latencyMs);
        // 澄清不是可执行路由；交由等待终态创建 Interaction，不能在这里启动候选 Runtime。
        if (clarificationRoundLimitReached(request)) {
            RouteSignalResult routeResult = RouteSignalResult.of(RouteTarget.agentRuntime(IntentAgentRuntime.PROVIDER, 0.0,
                    "intent clarification max rounds exceeded"));
            return intentResultAndRouteFrames(request, routeResult, null, latencyMs, "DEGRADED");
        }
        Map<String, Object> payload = intentClarificationPayload(
                request.command(), result, request.routeTrigger(), intentMemory);
        return Flux.just(RouteSignalFrame.result(RouteSignalResult.waitingIntentClarification(
                payload,
                latencyMs,
                routingPolicy.intentConfidenceThreshold(),
                result.intentSessionId(),
                result.intentRequestId())));
    }

    private void recordAmbiguousIntent(IntentRouteRequest request, IntentRecognitionResult result, long latencyMs) {
        if (intentRecordService == null || result.auditRawResponse().isEmpty()) {
            return;
        }
        try {
            intentRecordService.recordAmbiguousAsync(
                    new IntentRecognitionRecordSnapshot.IntentRecognitionRecordInput(
                            request.user(), request.command(), request.runId(), null, null,
                            routingPolicy.intentConfidenceThreshold(), latencyMs), result);
        } catch (RuntimeException failure) {
            log.warn(SystemErrorLogEntry.builder(SystemErrorCode.INTERNAL_EXECUTION_FAILED,
                            "Ambiguous intent audit failed; continuing normal routing")
                    .runId(request.runId()).operation("intent-record.ambiguous")
                    .attribute("failureType", failure.getClass().getName()).build());
        }
    }

    private Flux<RouteSignalFrame> intentFailureFrames(IntentRouteRequest request, IntentDecision intent,
                                                       long latencyMs, String reason) {
        IntentDecision failureIntent = intent == null ? degradedIntent(reason) : intent;
        IntentFailureStrategy strategy = properties.intentFailureStrategy();
        RouteTarget route = strategy == IntentFailureStrategy.RELAY_FALLBACK
                ? RouteTarget.agentRuntime(IntentAgentRuntime.PROVIDER, 0.0,
                "intent routing failed, fallback to relay")
                : null;
        route = scopedRoute(route, request.command());
        RouteSignalResult routeResult = RouteSignalResult.intentFailure(
                route, failureIntent, latencyMs, routingPolicy.intentConfidenceThreshold(),
                new RouteSignalResult.IntentFailure(strategy, reason));
        return intentResultAndRouteFrames(request, routeResult, failureIntent, latencyMs, "DEGRADED");
    }

    private IntentDecision degradedIntent(String reason) {
        return new IntentDecision(
                "finance.runtime.degraded",
                "意图服务不可用",
                TaskComplexity.COMPLEX,
                0.0,
                false,
                null,
                Map.of(),
                List.of(),
                Map.of("source", "intent-agent-degraded", "reason", blankToDefault(reason, "intent routing failed")));
    }

    private boolean clarificationRoundLimitReached(IntentRouteRequest request) {
        if (routeMemoryService == null) {
            return false;
        }
        int inlineRounds = inlineClarificationHistory(request.command()).size();
        int persistedRounds = routeMemoryService.activeClarificationCount(request.user(), request.session().id());
        return Math.max(inlineRounds, persistedRounds) >= routeMemoryService.maxClarificationRounds();
    }

    private RouteSignalProgress progress(String stage, String message, Map<String, Object> attributes) {
        return RouteSignalProgress.of(stage, message, attributes);
    }

    private RuntimeEvent intentResultEvent(IntentRouteRequest request, RouteSignalResult routeResult,
                                           IntentDecision intent, long latencyMs, String routeAction) {
        if (request == null || request.runId() == null || request.runId().isBlank()
                || request.session() == null || request.session().id() == null || request.session().id().isBlank()) {
            return null;
        }
        RouteTarget route = routeResult == null ? null : routeResult.route();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source", IntentAgentRuntime.PROVIDER);
        payload.put("sourceType", "intent-result");
        payload.put("stage", "intent_result");
        payload.put("message", "已完成意图识别");
        payload.put("routeAction", blankToDefault(routeAction, "UNKNOWN"));
        payload.put("routeTrigger", request.routeTrigger() == null ? "" : request.routeTrigger());
        payload.put("latencyMs", latencyMs);
        if (request.command() != null && request.command().intentExpertScope() != null) {
            payload.put("sourceExpert", IntentExpertContext.sourceExpert(
                    request.command().intentExpertScope()));
        }
        appendIntentResultFields(payload, intent);
        appendIntentRouteFields(payload, route);
        appendIntentFailureFields(payload, routeResult);
        return RuntimeEvent.progress(request.runId(), request.session().id(), Map.copyOf(payload));
    }

    private void appendIntentResultFields(Map<String, Object> payload, IntentDecision intent) {
        if (intent != null) {
            payload.put("intentCode", blankToDefault(intent.intentCode(), ""));
            payload.put("intentId", blankToDefault(firstText(intent.slots().get("intentId"), intent.intentCode()), ""));
            payload.put("intentName", blankToDefault(intent.intentName(), ""));
            payload.put("confidence", intent.confidence());
            if (intent.candidateDomainAgentId() != null && !intent.candidateDomainAgentId().isBlank()) {
                payload.put("skillId", intent.candidateDomainAgentId());
            }
        }
    }

    private void appendIntentRouteFields(Map<String, Object> payload, RouteTarget route) {
        if (route != null && route.type() != null) {
            payload.put("routeType", route.type().name());
            payload.put("routeSource", blankToDefault(route.routeSource(), IntentAgentRuntime.PROVIDER));
            if (route.type() == RouteType.DOMAIN_AGENT) {
                payload.put("targetProvider", "domain-agent");
                payload.put("targetId", blankToDefault(route.selectedAgentCode(), ""));
            } else if (route.type() == RouteType.AGENT_RUNTIME) {
                payload.put("targetProvider", "relay");
            } else {
                payload.put("targetProvider", "system");
            }
        }
    }

    private void appendIntentFailureFields(Map<String, Object> payload, RouteSignalResult routeResult) {
        if (routeResult != null && routeResult.intentFailure()) {
            payload.put("failureStrategy", routeResult.intentFailureStrategy().name());
            if (routeResult.failRunOnIntentFailure()) {
                payload.put("targetProvider", "none");
                payload.put("suggestedAction", "SELECT_DOMAIN_AGENT");
            }
        }
    }

    private RouteTarget scopedRoute(RouteTarget route, ChatCommand command) {
        if (route == null || command == null || command.intentExpertScope() == null) {
            return route;
        }
        return new RouteTarget(
                route.type(),
                route.selectedAgentCode(),
                IntentExpertContext.ROUTE_SOURCE,
                route.score(),
                route.reason(),
                route.runtimeProfile(),
                route.runtimeRoleName(),
                route.relayOutputMode(),
                route.invocationSkillId());
    }

    private Flux<RouteSignalFrame> intentResultAndRouteFrames(IntentRouteRequest request, RouteSignalResult routeResult,
                                                              IntentDecision intent, long latencyMs, String routeAction) {
        RuntimeEvent event = intentResultEvent(request, routeResult, intent, latencyMs, routeAction);
        return event == null
                ? Flux.just(RouteSignalFrame.result(routeResult))
                : Flux.just(RouteSignalFrame.event(event), RouteSignalFrame.result(routeResult));
    }

    private String routeAction(IntentRecognitionResult result, IntentDecision intent, RouteTarget route) {
        if (result != null && result.status() == IntentRecognitionResult.Status.FAILED_OR_DEGRADED) {
            return "DEGRADED";
        }
        Object fromSlots = intent == null || intent.slots() == null ? null : intent.slots().get("routeAction");
        if (fromSlots != null && !String.valueOf(fromSlots).isBlank()) {
            return String.valueOf(fromSlots);
        }
        if (route != null && route.type() == RouteType.DOMAIN_AGENT) {
            return "ROUTE_SINGLE";
        }
        return route != null && route.type() == RouteType.AGENT_RUNTIME ? "NO_MATCH" : "UNKNOWN";
    }

    private String intentFailureReason(IntentDecision intent) {
        if (intent == null) {
            return "intent agent returned no decision";
        }
        String reason = firstText(intent.raw().get("reason"), intent.raw().get("message"));
        return blankToDefault(reason, "intent routing failed");
    }

    private UseCaseMatchResult matchUseCase(UserContext user, ChatSession session, ChatCommand command,
                                            List<AttachmentRef> attachments, MemoryContext memory) {
        try {
            return useCaseLibraryClient.match(new UseCaseMatchRequest(
                    user.tenantId(), user.ownerUserId(), session.id(), command.message(), attachments, memory,
                    SelectedIntentContext.removeReserved(command.metadata())));
        } catch (RuntimeException ex) {
            log.warn(SystemErrorLogEntry.builder(SystemErrorCode.INTERNAL_EXECUTION_FAILED,
                            "Use case route signal failed; degrading to the next route stage")
                    .sessionId(session.id())
                    .operation("use-case.route")
                    .build(), ex);
            return UseCaseMatchResult.notMatched("use case library failed: " + ex.getMessage());
        }
    }

    private MemoryContext memoryWithRouteContext(IntentRouteRequest request) {
        String excludedRunId = RouteMemoryApplicationService.TRIGGER_DOMAIN_REJECT.equals(request.routeTrigger())
                ? firstText(request.runId()) : null;
        RouteMemoryContext context;
        if (routeMemoryService == null) {
            context = new RouteMemoryContext(request.routeTrigger(), List.of(), request.lastRejectReason());
        } else if (excludedRunId == null) {
            context = routeMemoryService.loadForIntent(request.user(), request.session().id(),
                    request.routeTrigger(), request.lastRejectReason());
        } else {
            context = routeMemoryService.loadForIntent(request.user(), request.session().id(),
                    request.routeTrigger(), request.lastRejectReason(), excludedRunId);
        }
        // 本轮拒答路由可能尚未异步落库；不再补入无法逐条确认来源的内存 route，防止过滤后重新混入。
        if (excludedRunId == null) {
            context = mergeInlineRouteHistory(context, request.memory());
        }
        context = mergeInlineClarificationHistory(context, request.command());
        MemoryContext memory = request.memory() == null ? MemoryContext.empty() : request.memory();
        if (shortTermMemoryAssembler == null) {
            return memory.withRouteMemory(context);
        }
        return memory.withRouteMemory(shortTermMemoryAssembler.projectIntent(
                memory,
                context,
                request.routeTrigger(),
                request.runId(),
                request.command() == null ? Map.of() : request.command().metadata()).routeMemory());
    }

    private RouteMemoryContext mergeInlineRouteHistory(RouteMemoryContext context, MemoryContext memory) {
        if (memory == null || memory.routeMemory() == null || memory.routeMemory().history() == null) {
            return context;
        }
        List<Map<String, Object>> inlineRoutes = memory.routeMemory().history().stream()
                .filter(this::isRouteHistoryItem)
                .toList();
        if (inlineRoutes.isEmpty()) {
            return context;
        }
        List<Map<String, Object>> history = new java.util.ArrayList<>();
        if (context != null && context.history() != null) {
            history.addAll(context.history());
        }
        inlineRoutes.forEach(item -> RouteMemoryContext.appendHistory(history, item));
        trimOldestRoutes(history);
        return new RouteMemoryContext(
                context == null ? RouteMemoryApplicationService.TRIGGER_FIRST_TURN : context.routeTrigger(),
                history,
                context == null ? Map.of() : context.lastIntentRejectReason(),
                memory.routeMemory().latestRouteSourceRunId() == null
                        ? context == null ? null : context.latestRouteSourceRunId()
                        : memory.routeMemory().latestRouteSourceRunId());
    }

    private void trimOldestRoutes(List<Map<String, Object>> history) {
        int maxRoutes = routeMemoryService == null
                ? Integer.MAX_VALUE
                : routeMemoryService.maxRouteHistorySize();
        int routeCount = (int) history.stream()
                .filter(this::isRouteHistoryItem)
                .count();
        for (int index = 0; routeCount > maxRoutes && index < history.size();) {
            if (isRouteHistoryItem(history.get(index))) {
                history.remove(index);
                routeCount--;
            } else {
                index++;
            }
        }
    }

    private boolean isRouteHistoryItem(Map<String, Object> item) {
        String type = item == null ? "" : String.valueOf(item.get("type"));
        return "route".equals(type) || "NO_MATCH".equals(type);
    }

    private RouteMemoryContext mergeInlineClarificationHistory(RouteMemoryContext context, ChatCommand command) {
        List<Map<String, Object>> inlineClarifications = inlineClarificationHistory(command);
        if (inlineClarifications.isEmpty()) {
            return context;
        }
        List<Map<String, Object>> history = new java.util.ArrayList<>();
        if (context != null && context.history() != null) {
            context.history().stream()
                    .filter(item -> !"clarify".equals(String.valueOf(item.get("type"))))
                    .forEach(history::add);
        }
        history.addAll(inlineClarifications);
        return new RouteMemoryContext(
                context == null ? RouteMemoryApplicationService.TRIGGER_CLARIFY_ANSWER : context.routeTrigger(),
                history,
                context == null ? Map.of() : context.lastIntentRejectReason(),
                context == null ? null : context.latestRouteSourceRunId());
    }

    private String routeTrigger(ChatCommand command) {
        String trigger = command == null ? null : command.routeTrigger();
        if ("intent_clarification".equals(trigger)) {
            return RouteMemoryApplicationService.TRIGGER_CLARIFY_ANSWER;
        }
        if (RouteMemoryApplicationService.TRIGGER_DOMAIN_REJECT.equals(trigger)
                || RouteMemoryApplicationService.TRIGGER_USER_CORRECTION.equals(trigger)
                || RouteMemoryApplicationService.TRIGGER_CLARIFY_ANSWER.equals(trigger)
                || RouteMemoryApplicationService.TRIGGER_FALLBACK_FOLLOWUP.equals(trigger)) {
            return trigger;
        }
        if (command != null && command.runMode() == ChatRunMode.NEXT
                && (command.parentMessageId() == null || command.parentMessageId().isBlank())) {
            return RouteMemoryApplicationService.TRIGGER_FIRST_TURN;
        }
        return RouteMemoryApplicationService.TRIGGER_FALLBACK_FOLLOWUP;
    }

    private Map<String, Object> lastIntentRejectReason(ChatCommand command) {
        Map<String, Object> metadata = command == null || command.metadata() == null ? Map.of() : command.metadata();
        Map<String, Object> explicit = map(metadata.get("lastIntentRejectReason"));
        if (explicit.isEmpty()) {
            explicit = map(map(metadata.get("conversationContext")).get("lastIntentRejectReason"));
        }
        if (explicit.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> reason = new LinkedHashMap<>();
        String lastIntent = firstText(explicit.get("lastIntent"),
                explicit.get("lastDomainAgentId"),
                explicit.get("domainAgentId"));
        String domainRejectMessage = firstText(explicit.get("domainRejectMessage"),
                explicit.get("message"),
                explicit.get("reason"));
        if (lastIntent != null) {
            reason.put("lastIntent", lastIntent);
        }
        String lastIntentId = IntentServiceIdentity.text(explicit.get("lastIntentId"));
        if (lastIntentId != null) {
            reason.put("lastIntentId", lastIntentId);
        }
        if (domainRejectMessage != null) {
            reason.put("domainRejectMessage", domainRejectMessage);
        }
        return reason.isEmpty() ? Map.of() : Map.copyOf(reason);
    }

    private Map<String, Object> intentClarificationPayload(
            ChatCommand command,
            IntentRecognitionResult result,
            String routeTrigger,
            MemoryContext intentMemory) {
        Map<String, Object> payload = new java.util.LinkedHashMap<>(result.normalizedClarificationPayload());
        payload.putIfAbsent("source", IntentAgentRuntime.PROVIDER);
        payload.put("sourceType", "intent-clarification-request");
        payload.put("interactionType", "INTENT_CLARIFICATION");
        payload.put("originalQuery", blankToDefault(originalIntentQuery(command), ""));
        payload.put("clarifyTriggerQuery", command == null ? "" : blankToDefault(command.message(), ""));
        List<Map<String, Object>> clarificationHistory = inlineClarificationHistory(command);
        if (!clarificationHistory.isEmpty()) {
            payload.put("clarificationHistory", clarificationHistory);
        }
        if (result.intentSessionId() != null && !result.intentSessionId().isBlank()) {
            payload.put("intentSessionId", result.intentSessionId());
        }
        if (result.intentRequestId() != null && !result.intentRequestId().isBlank()) {
            payload.put("intentRequestId", result.intentRequestId());
        }
        if (shortTermMemoryAssembler != null) {
            shortTermMemoryAssembler.privateMessagesForClarification(
                            intentMemory,
                            routeTrigger,
                            command == null ? Map.of() : command.metadata())
                    .ifPresent(messages -> payload.put(
                            ShortTermMemoryContextAssembler.PRIVATE_INTENT_MESSAGES_KEY, messages));
        }
        return Map.copyOf(payload);
    }

    private String originalIntentQuery(ChatCommand command) {
        Map<String, Object> intentClarification = intentClarification(command);
        return firstText(intentClarification.get("originalQuery"), command == null ? null : command.message());
    }

    private List<Map<String, Object>> inlineClarificationHistory(ChatCommand command) {
        Object value = intentClarification(command).get("clarificationHistory");
        if (!(value instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        boolean trustedClarificationContinuation = trustedClarificationContinuation(command);
        return list.stream()
                .filter(Map.class::isInstance)
                .map(item -> historyClarification(map(item), trustedClarificationContinuation))
                .filter(item -> !item.isEmpty())
                .toList();
    }

    private Map<String, Object> historyClarification(
            Map<String, Object> source,
            boolean trustedClarificationContinuation) {
        Map<String, Object> history = new LinkedHashMap<>();
        history.put("type", "clarify");
        String query = firstText(source.get("query"), source.get("originalQuery"), source.get("clarifyTriggerQuery"));
        String question = firstText(source.get("clarifyQuestion"),
                map(source.get("clarification")).get("clarifyQuestion"),
                source.get("question"));
        String type = firstText(source.get("clarificationType"),
                source.get("type"),
                map(source.get("clarification")).get("type"));
        String answer = firstText(source.get("answer"), source.get("answerText"));
        if (query != null) {
            history.put("query", query);
        }
        if (question != null) {
            history.put("clarifyQuestion", question);
        }
        if (type != null && !"clarify".equals(type)) {
            history.put("clarificationType", type);
        }
        if (answer != null) {
            history.put("answer", answer);
        }
        if (trustedClarificationContinuation && ambiguousClarification(source)) {
            List<Map<String, Object>> candidateIntents = candidateIntents(source.get("candidateIntents"));
            if (!candidateIntents.isEmpty()) {
                history.put("candidateIntents", candidateIntents);
            }
        }
        return history.size() <= 1 ? Map.of() : Map.copyOf(history);
    }

    private boolean trustedClarificationContinuation(ChatCommand command) {
        String trigger = command == null ? null : command.routeTrigger();
        return RouteMemoryApplicationService.TRIGGER_CLARIFY_ANSWER.equals(trigger)
                || "intent_clarification".equals(trigger);
    }

    private boolean ambiguousClarification(Map<String, Object> source) {
        String type = firstText(
                source.get("clarificationType"),
                map(source.get("clarification")).get("type"));
        return "AMBIGUOUS_ROUTE".equalsIgnoreCase(type);
    }

    private List<Map<String, Object>> candidateIntents(Object value) {
        if (!(value instanceof List<?> candidates)) {
            return List.of();
        }
        return candidates.stream()
                .filter(Map.class::isInstance)
                .map(this::candidateIntent)
                .filter(candidate -> !candidate.isEmpty())
                .toList();
    }

    private Map<String, Object> candidateIntent(Object value) {
        Map<String, Object> source = map(value);
        Map<String, Object> candidate = new LinkedHashMap<>();
        String intentId = normalizedText(source.get("intentId"));
        String intentName = normalizedText(source.get("intentName"));
        if (intentId != null) {
            candidate.put("intentId", intentId);
        }
        if (intentName != null) {
            candidate.put("intentName", intentName);
        }
        return candidate.isEmpty() ? Map.of() : Map.copyOf(candidate);
    }

    private Map<String, Object> intentClarification(ChatCommand command) {
        Map<String, Object> metadata = command == null || command.metadata() == null ? Map.of() : command.metadata();
        return map(metadata.get("intentClarification"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> source ? new LinkedHashMap<>((Map<String, Object>) source) : Map.of();
    }

    private String firstText(Object... values) {
        if (values == null) {
            return null;
        }
        for (Object value : values) {
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value);
            }
        }
        return null;
    }

    private String blankToDefault(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private String normalizedText(Object value) {
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value).trim();
    }

    private record IntentRouteRequest(UserContext user,
                                      ChatSession session,
                                      ChatCommand command,
                                      MemoryContext memory,
                                      String routeTrigger,
                                      Map<String, Object> lastRejectReason,
                                      String runId) {
    }

}
