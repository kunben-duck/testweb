/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.IntentFailureStrategy;
import com.huawei.it.ex.one.application.config.MemoryProperties;
import com.huawei.it.ex.one.application.config.RouteMemoryProperties;
import com.huawei.it.ex.one.application.config.RouteSignalProperties;
import com.huawei.it.ex.one.application.integration.agent.SelectedIntentContext;
import com.huawei.it.ex.one.application.integration.hook.BeforeIntentHookEvent;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHookPublisher;
import com.huawei.it.ex.one.application.integration.intent.IntentRecognitionResult;
import com.huawei.it.ex.one.application.integration.intent.IntentService;
import com.huawei.it.ex.one.application.integration.memory.RouteMemoryRepository;
import com.huawei.it.ex.one.application.integration.usecase.UseCaseLibraryClient;
import com.huawei.it.ex.one.application.integration.usecase.UseCaseMatchRequest;
import com.huawei.it.ex.one.application.service.hook.RecordingChatFlowHook;
import com.huawei.it.ex.one.application.service.memory.RouteMemoryApplicationService;
import com.huawei.it.ex.one.application.service.memory.ShortTermMemoryContextAssembler;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.AttachmentRef;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatMessage;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.chat.IntentExpertScope;
import com.huawei.it.ex.one.domain.intent.IntentDecision;
import com.huawei.it.ex.one.domain.intent.TaskComplexity;
import com.huawei.it.ex.one.domain.memory.ConversationMemoryMessage;
import com.huawei.it.ex.one.domain.memory.MemoryContext;
import com.huawei.it.ex.one.domain.memory.RouteMemoryContext;
import com.huawei.it.ex.one.domain.memory.RouteMemoryItem;
import com.huawei.it.ex.one.domain.memory.RouteMemoryItemStatus;
import com.huawei.it.ex.one.domain.memory.RouteMemoryItemType;
import com.huawei.it.ex.one.domain.routing.RouteType;
import com.huawei.it.ex.one.domain.routing.RoutingPolicy;
import com.huawei.it.ex.one.domain.routing.RuntimeProfile;
import com.huawei.it.ex.one.domain.routing.SensitiveInformationAccessNameResolver;
import com.huawei.it.ex.one.domain.usecase.UseCaseMatchResult;
import com.huawei.it.ex.one.infrastructure.runtime.intentagent.BlockingIntentAgentRuntime;

import reactor.test.StepVerifier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
class RouteSignalApplicationServiceTest {
    private final UserContext user = new UserContext("tenant1", "user1", "tester");
    private final ChatSession session = new ChatSession("session1", "tenant1", "user1",
            "测试会话", "ACTIVE", "web", Instant.now(), Instant.now());
    private final ChatCommand command = new ChatCommand("cmd1", "tenant1", "user1", "session1",
            null, "web", "帮我报销一张发票", List.of(), Map.of());
    private final MemoryContext memory = MemoryContext.empty();

    @Test
    void capturesEachLogicalIntentAtSubscriptionBeforeTheCallIncludingReroute() throws Exception {
        try (var hooks = new RecordingChatFlowHook()) {
            List<Instant> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
            var service = service(false, true, request -> UseCaseMatchResult.notMatched("disabled"),
                    (input, context, owner) -> {
                        calls.add(Instant.now());
                        return simpleDomainAgentIntent();
                    });
            service.setFlowHooks(hooks.publisher);
            var initial = service.routeInitialWithProgress(new RouteSignalRequest("run1", user, session,
                    command, List.of(), memory, "original query", "message"));
            hooks.assertEmpty();
            assertThat(calls).isEmpty();
            initial.blockLast();
            var rejection = new ChatCommand("cmd2", "tenant1", "user1", "session1", null,
                    "web", "query", List.of(), Map.of(), null, null,
                    com.huawei.it.ex.one.domain.chat.ChatRunMode.NEXT, null, null, null, "domain_reject");
            service.routeIntentWithProgress(new RouteSignalRequest("run1", user, session,
                    rejection, List.of(), memory)).blockLast();
            assertThat(calls).hasSize(2);
            var first = hooks.next(BeforeIntentHookEvent.class);
            assertThat(first.context().occurredAt()).isBeforeOrEqualTo(calls.getFirst());
            assertThat(first.context().runId()).isEqualTo("run1");
            assertThat(first.userMessageId()).isEqualTo("message");
            var reroute = hooks.next(BeforeIntentHookEvent.class);
            assertThat(reroute.context().occurredAt()).isBeforeOrEqualTo(calls.getLast());
            assertThat(reroute.routeTrigger()).isEqualTo("domain_reject");
            hooks.assertEmpty();
        }
    }

    @Test
    void confirmedIntentEntryBypassesUseCaseEvenWhenEnabled() {
        AtomicInteger useCases = new AtomicInteger();
        AtomicInteger intents = new AtomicInteger();
        RouteSignalApplicationService service = service(true, true, request -> {
            useCases.incrementAndGet();
            throw new AssertionError("use case must not be called");
        }, (input, context, owner) -> {
            intents.incrementAndGet();
            return simpleDomainAgentIntent();
        });
        RouteSignalResult result = service.routeIntentWithProgress(new RouteSignalRequest(
                        "run-confirmed", user, session, command, List.of(), memory))
                .filter(RouteSignalFrame::resultFrame).map(RouteSignalFrame::result).blockLast();
        assertThat(result.route().type()).isEqualTo(RouteType.DOMAIN_AGENT);
        assertThat(useCases).hasValue(0);
        assertThat(intents).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void domainRejectDoesNotReintroduceInlineRoutesWhenDatabaseHistoryIsUnavailable(boolean expert) {
        Map<String, Object> rejectReason = Map.of("lastIntent", "技能B", "lastIntentId", "intent-b",
                "domainRejectMessage", "不在处理范围");
        ChatCommand rejection = new ChatCommand("cmd-reject", "tenant1", "user1", "session1", null,
                "web", "原问题", List.of(), Map.of("lastIntentRejectReason", rejectReason), null, null,
                com.huawei.it.ex.one.domain.chat.ChatRunMode.NEXT, null, null, null, "domain_reject");
        if (expert) {
            rejection = rejection.withIntentExpertScope(new IntentExpertScope("expert-a", "专家A", "entry-a"));
        }
        MemoryContext inline = memory.withRouteMemory(new RouteMemoryContext("first_turn", List.of(
                Map.of("type", "route", "query", "原问题", "intent", "技能A"),
                Map.of("type", "route", "query", "原问题", "intent", "技能B")), Map.of(), "run-current"));
        AtomicReference<MemoryContext> captured = new AtomicReference<>();
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"), (input, context, owner) -> {
                    captured.set(context);
                    return simpleDomainAgentIntent();
                });

        RouteSignalResult result = service.routeInitialWithProgress(new RouteSignalRequest(
                        "run-current", user, session, rejection, List.of(), inline))
                .filter(RouteSignalFrame::resultFrame).map(RouteSignalFrame::result).blockLast();

        assertThat(result.route().type()).isEqualTo(RouteType.DOMAIN_AGENT);
        assertThat(captured.get().routeMemory().history()).isEmpty();
        assertThat(captured.get().routeMemory().latestRouteSourceRunId()).isNull();
        assertThat(captured.get().routeMemory().routeTrigger()).isEqualTo("domain_reject");
        assertThat(captured.get().routeMemory().lastIntentRejectReason()).isEqualTo(rejectReason);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void domainRejectUsesFilteredDatabaseHistoryAndKeepsClarificationsAndShortTermRules(boolean databaseFails) {
        RouteMemoryRepository repository = mock(RouteMemoryRepository.class);
        RouteMemoryProperties properties = new RouteMemoryProperties();
        properties.setTopK(2);
        if (databaseFails) {
            when(repository.findRecentRoutes("tenant1", "user1", "session1", 2, "run-current"))
                    .thenThrow(new IllegalStateException("database unavailable"));
        } else {
            when(repository.findRecentRoutes("tenant1", "user1", "session1", 2, "run-current"))
                    .thenReturn(List.of(new RouteMemoryItem("route1", "tenant1", "user1", "session1",
                            RouteMemoryItemType.ROUTE, RouteMemoryItemStatus.ACTIVE, "查询经营数据",
                            "intent-old", "经营分析", "skill-old", "intent-agent", null, null,
                            "run-route", null, Map.of(), null, Instant.EPOCH, Instant.EPOCH)));
            when(repository.findActiveClarifications("tenant1", "user1", "session1")).thenReturn(List.of());
        }
        RouteMemoryApplicationService routeMemoryService = new RouteMemoryApplicationService(repository, null, properties);
        MemoryProperties memoryProperties = new MemoryProperties();
        memoryProperties.getShortTerm().setEnabled(true);
        ShortTermMemoryContextAssembler assembler = new ShortTermMemoryContextAssembler(memoryProperties,
                values -> values.stream().mapToInt(value -> value.content().length()).sum(),
                new com.fasterxml.jackson.databind.ObjectMapper());
        Map<String, Object> reason = Map.of("lastIntent", "技能A", "domainRejectMessage", "不支持");
        Map<String, Object> clarification = Map.of("type", "clarify", "query", "原问题",
                "clarifyQuestion", "哪个期间？", "answer", "本月");
        ChatCommand rejection = new ChatCommand("cmd-reject", "tenant1", "user1", "session1", null,
                "web", "本轮问题", List.of(), Map.of("lastIntentRejectReason", reason,
                "intentClarification", Map.of("clarificationHistory", List.of(clarification))), null, null,
                com.huawei.it.ex.one.domain.chat.ChatRunMode.NEXT, null, null, null, "domain_reject");
        MemoryContext sourceMemory = new MemoryContext(List.of(
                message("m1", null, "run-route", "user", "查询经营数据", 1),
                message("m2", "m1", "run-route", "assistant", "经营数据如下", 2),
                message("m3", "m2", "run-follow", "user", "华南区域呢", 3),
                message("m4", "m3", "run-follow", "assistant", "华南数据如下", 4),
                message("m5", "m4", "run-current", "user", "本轮问题", 5)), List.of(),
                new RouteMemoryContext("first_turn", List.of(
                        Map.of("type", "route", "query", "本轮问题", "intent", "技能A")), Map.of(), "run-current"),
                true, List.of());
        AtomicReference<MemoryContext> captured = new AtomicReference<>();
        RouteSignalApplicationService service = new RouteSignalApplicationService(
                request -> UseCaseMatchResult.notMatched("disabled"),
                new BlockingIntentAgentRuntime((input, context, owner) -> {
                    captured.set(context);
                    return simpleDomainAgentIntent();
                }), new RoutingPolicy(0.85), new RouteSignalProperties(false, true, IntentFailureStrategy.RELAY_FALLBACK),
                routeMemoryService, assembler);

        RouteSignalResult result = service.routeInitialWithProgress(new RouteSignalRequest(
                        "run-current", user, session, rejection, List.of(), sourceMemory))
                .filter(RouteSignalFrame::resultFrame).map(RouteSignalFrame::result).blockLast();

        assertThat(result.route().type()).isEqualTo(RouteType.DOMAIN_AGENT);
        RouteMemoryContext context = captured.get().routeMemory();
        assertThat(context.routeTrigger()).isEqualTo("domain_reject");
        assertThat(context.lastIntentRejectReason()).isEqualTo(reason);
        assertThat(context.history().getLast()).isEqualTo(clarification);
        verify(repository).findRecentRoutes("tenant1", "user1", "session1", 2, "run-current");
        if (databaseFails) {
            assertThat(context.history()).containsExactly(clarification);
            assertThat(context.latestRouteSourceRunId()).isNull();
        } else {
            assertThat(context.history()).hasSize(2);
            assertThat(context.latestRouteSourceRunId()).isEqualTo("run-route");
            assertThat(context.history().getFirst()).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "type", "route", "query", "查询经营数据", "intent", "经营分析",
                    "domainSessionMessages", List.of(new ConversationMemoryMessage("user", "华南区域呢"))));
            verify(repository).findActiveClarifications("tenant1", "user1", "session1");
        }
        verifyNoMoreInteractions(repository);
    }

    @ParameterizedTest
    @CsvSource({
            "SIMPLE,DOMAIN_AGENT,domain-agent,ROUTE_SINGLE,false",
            "SIMPLE,DOMAIN_AGENT,domain-agent,ROUTE_SINGLE,true",
            "COMPLEX,AGENT_RUNTIME,relay,NO_MATCH,false",
            "COMPLEX,AGENT_RUNTIME,relay,NO_MATCH,true",
            "UNSUPPORTED,SYSTEM_RESPONSE,system,UNKNOWN,false"
    })
    void intentResultPayloadKeepsAllFieldsAndExpertScope(
            TaskComplexity complexity, String routeType, String provider, String action, boolean expert) {
        IntentDecision intent = new IntentDecision("intent-code", "意图名称", complexity, 0.92,
                complexity == TaskComplexity.SIMPLE, complexity == TaskComplexity.SIMPLE ? "skill-a" : null,
                Map.of("intentId", "explicit-id"), List.of(), Map.of());
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"), (command, memory, user) -> intent);
        ChatCommand input = expert ? command.withIntentExpertScope(
                new IntentExpertScope("expert-a", "专家A", "expert_entry")) : command;

        List<RouteSignalFrame> frames = service.routeInitialWithProgress(new RouteSignalRequest(
                "run1", user, session, input, List.of(), memory)).collectList().block();
        Map<String, Object> payload = resultPayload(frames);
        Map<String, Object> expected = baseResultPayload(action, payload.get("latencyMs"));
        expected.put("intentCode", "intent-code");
        expected.put("intentId", "explicit-id");
        expected.put("intentName", "意图名称");
        expected.put("confidence", 0.92);
        expected.put("routeType", routeType);
        expected.put("routeSource", expert ? "intent-expert"
                : complexity == TaskComplexity.UNSUPPORTED ? "system" : "intent-agent");
        expected.put("targetProvider", provider);
        if (complexity == TaskComplexity.SIMPLE) {
            expected.put("skillId", "skill-a");
            expected.put("targetId", "skill-a");
        }
        if (expert) {
            expected.put("sourceExpert", Map.of("expertId", "expert-a", "expertName", "专家A",
                    "intentAccessName", "expert_entry"));
        }
        assertThat(payload).containsExactlyInAnyOrderEntriesOf(expected);
        assertThat(frames.getLast().resultFrame()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(IntentFailureStrategy.class)
    void failureResultKeepsProviderOverrideAndOptionalFields(IntentFailureStrategy strategy) {
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> { throw new IllegalStateException("intent unavailable"); },
                null, strategy);
        Map<String, Object> payload = resultPayload(service.routeInitialWithProgress(new RouteSignalRequest(
                "run1", user, session, command, List.of(), memory)).collectList().block());
        Map<String, Object> expected = baseResultPayload("DEGRADED", payload.get("latencyMs"));
        expected.put("intentCode", "finance.runtime.degraded");
        expected.put("intentId", "finance.runtime.degraded");
        expected.put("intentName", "意图服务不可用，转入 AgentRuntime");
        expected.put("confidence", 0.0);
        expected.put("failureStrategy", strategy.name());
        if (strategy == IntentFailureStrategy.FAIL_RUN) {
            expected.put("targetProvider", "none");
            expected.put("suggestedAction", "SELECT_DOMAIN_AGENT");
        } else {
            expected.put("routeType", "AGENT_RUNTIME");
            expected.put("routeSource", "intent-agent");
            expected.put("targetProvider", "relay");
        }
        assertThat(payload).containsExactlyInAnyOrderEntriesOf(expected);
    }

    @Test
    void clarificationStillProducesNoExecutableIntentResultEvent() {
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> new IntentDecision("clarify", "澄清", TaskComplexity.NEED_CLARIFICATION,
                        0.0, false, null, Map.of("question", "请补充范围"), List.of(), Map.of()));

        List<RouteSignalFrame> frames = service.routeInitialWithProgress(new RouteSignalRequest(
                "run1", user, session, command, List.of(), memory)).collectList().block();

        assertThat(frames).noneMatch(frame -> frame.eventFrame()
                && "intent-result".equals(frame.event().payload().get("sourceType")));
        assertThat(frames.getLast().result().waitingIntentClarification()).isTrue();
    }

    private Map<String, Object> resultPayload(List<RouteSignalFrame> frames) {
        var results = frames.stream().filter(frame -> frame.eventFrame()
                && "intent-result".equals(frame.event().payload().get("sourceType"))).toList();
        assertThat(results).hasSize(1);
        assertThat(results.getFirst().event().type()).isEqualTo("runtime.progress");
        Map<String, Object> payload = results.getFirst().event().payload();
        assertThat(((Number) payload.get("latencyMs")).longValue()).isNotNegative();
        return payload;
    }

    private Map<String, Object> baseResultPayload(String action, Object latency) {
        return new LinkedHashMap<>(Map.of("source", "intent-agent", "sourceType", "intent-result",
                "stage", "intent_result", "message", "已完成意图识别", "routeAction", action,
                "routeTrigger", "first_turn", "latencyMs", latency));
    }

    @Test
    void disabledSignalsRouteInitialToRuntimeWithoutCallingClients() {
        AtomicInteger useCaseCalls = new AtomicInteger();
        AtomicInteger intentCalls = new AtomicInteger();
        RouteSignalApplicationService service = service(false, false,
                request -> {
                    useCaseCalls.incrementAndGet();
                    throw new AssertionError("use case client should not be called");
                },
                (command, memory, user) -> {
                    intentCalls.incrementAndGet();
                    throw new AssertionError("intent service should not be called");
                });

        RouteSignalResult result = service.routeInitial(user, session, command, List.of(), memory);

        assertThat(result.route().type()).isEqualTo(RouteType.AGENT_RUNTIME);
        assertThat(result.intentDecision()).isNull();
        assertThat(useCaseCalls).hasValue(0);
        assertThat(intentCalls).hasValue(0);
    }

    @Test
    void enabledUseCaseHitRoutesToDomainAgentAndSkipsIntent() {
        var hooks = mock(ChatFlowHookPublisher.class);
        AtomicInteger intentCalls = new AtomicInteger();
        RouteSignalApplicationService service = service(true, true,
                request -> new UseCaseMatchResult(true, 0.91, "employee_reimbursement_agent",
                        "hit", Map.of(), Map.of()),
                (command, memory, user) -> {
                    intentCalls.incrementAndGet();
                    return complexIntent(0.95);
                });

        service.setFlowHooks(hooks);
        RouteSignalResult result = service.routeInitial(user, session, command, List.of(), memory);

        verifyNoMoreInteractions(hooks);
        assertThat(result.route().type()).isEqualTo(RouteType.DOMAIN_AGENT);
        assertThat(result.route().selectedAgentCode()).isEqualTo("employee_reimbursement_agent");
        assertThat(result.intentDecision()).isNull();
        assertThat(intentCalls).hasValue(0);
    }

    @Test
    void useCaseMissAndIntentDisabledRoutesToRuntime() {
        RouteSignalApplicationService service = service(true, false,
                request -> UseCaseMatchResult.notMatched("no case"),
                (command, memory, user) -> simpleDomainAgentIntent());

        RouteSignalResult result = service.routeInitial(user, session, command, List.of(), memory);

        assertThat(result.route().type()).isEqualTo(RouteType.AGENT_RUNTIME);
        assertThat(result.intentDecision()).isNull();
    }

    @Test
    void selectedIntentPresentationMetadataIsNotSentToUseCaseLibrary() {
        AtomicReference<UseCaseMatchRequest> capturedRequest = new AtomicReference<>();
        ChatCommand selectedCommand = new ChatCommand("cmd-selected", "tenant1", "user1", "session1",
                null, "web", "查询资金情况", List.of(), SelectedIntentContext.attach(
                Map.of("scene", "fund"), "fund_management", "资金管理"));
        RouteSignalApplicationService service = service(true, false,
                request -> {
                    capturedRequest.set(request);
                    return UseCaseMatchResult.notMatched("no case");
                },
                (command, memory, user) -> simpleDomainAgentIntent());

        RouteSignalResult result = service.routeInitial(user, session, selectedCommand, List.of(), memory);

        assertThat(result.route().type()).isEqualTo(RouteType.AGENT_RUNTIME);
        assertThat(capturedRequest.get()).isNotNull();
        assertThat(capturedRequest.get().metadata()).containsExactlyEntriesOf(Map.of("scene", "fund"));
    }

    @Test
    void intentEnabledSimpleTaskRoutesToDomainAgentWhenUseCaseDisabled() {
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> simpleDomainAgentIntent());

        RouteSignalResult result = service.routeInitial(user, session, command, List.of(), memory);

        assertThat(result.route().type()).isEqualTo(RouteType.DOMAIN_AGENT);
        assertThat(result.route().selectedAgentCode()).isEqualTo("employee_reimbursement_agent");
        assertThat(result.intentDecision()).isNotNull();
    }

    @Test
    void forwardsTrustedUserMessageIdToBlockingIntentRequest() {
        AtomicReference<String> capturedMessageId = new AtomicReference<>();
        IntentService intentService = new IntentService() {
            @Override
            public IntentDecision recognize(ChatCommand command, MemoryContext memory, UserContext user) {
                throw new AssertionError("legacy overload should not be used");
            }

            @Override
            public IntentRecognitionResult recognizeForRouting(
                    ChatCommand command,
                    MemoryContext memory,
                    UserContext user,
                    String userMessageId) {
                capturedMessageId.set(userMessageId);
                return IntentRecognitionResult.finalDecision(simpleDomainAgentIntent());
            }
        };
        RouteSignalApplicationService service = service(
                false, true, request -> UseCaseMatchResult.notMatched("disabled"), intentService);

        service.routeInitialWithProgress(new RouteSignalRequest(
                        "run1", user, session, command, List.of(), memory,
                        command.message(), "msg-user"))
                .collectList()
                .block();

        assertThat(capturedMessageId.get()).isEqualTo("msg-user");
    }

    @Test
    void sensitiveInformationIntentEmitsOriginalIntentAndRoutesToRelayDelegate() {
        IntentDecision sensitiveIntent = new IntentDecision(
                "intent-sensitive",
                "敏感信息",
                TaskComplexity.SIMPLE,
                0.96,
                true,
                "sensitive_information",
                Map.of(
                        "routeAction", "ROUTE_SINGLE",
                        "intentId", "intent-sensitive",
                        "accessName", "sensitive_information"),
                List.of(),
                Map.of());
        RouteSignalApplicationService service = new RouteSignalApplicationService(
                request -> UseCaseMatchResult.notMatched("disabled"),
                new BlockingIntentAgentRuntime((command, memory, user) -> sensitiveIntent),
                new RoutingPolicy(
                        0.85,
                        0.85,
                        "RE_",
                        new SensitiveInformationAccessNameResolver("sensitive_information")),
                new RouteSignalProperties(false, true));

        List<RouteSignalFrame> frames = service.routeInitialWithProgress(new RouteSignalRequest(
                "run-sensitive", user, session, command, List.of(), memory)).collectList().block();

        assertThat(frames).isNotNull();
        assertThat(frames)
                .filteredOn(frame -> frame.eventFrame()
                        && "intent-result".equals(frame.event().payload().get("sourceType")))
                .singleElement()
                .satisfies(frame -> assertThat(frame.event().payload())
                        .containsEntry("routeAction", "ROUTE_SINGLE")
                        .containsEntry("intentCode", "intent-sensitive")
                        .containsEntry("intentId", "intent-sensitive")
                        .containsEntry("intentName", "敏感信息")
                        .containsEntry("skillId", "sensitive_information")
                        .containsEntry("routeType", "AGENT_RUNTIME")
                        .containsEntry("targetProvider", "relay"));
        assertThat(frames.getLast().result().route().type()).isEqualTo(RouteType.AGENT_RUNTIME);
        assertThat(frames.getLast().result().route().runtimeProfile()).isEqualTo(RuntimeProfile.DELEGATE);
        assertThat(frames.getLast().result().route().runtimeRoleName()).isNull();
        assertThat(frames.getLast().result().intentDecision()).isSameAs(sensitiveIntent);
    }

    @Test
    void intentQueryOverridesOnlyIntentCommandMessage() {
        AtomicReference<ChatCommand> capturedIntentCommand = new AtomicReference<>();
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (intentCommand, intentMemory, routeUser) -> {
                    capturedIntentCommand.set(intentCommand);
                    return simpleDomainAgentIntent();
                });
        ChatCommand original = new ChatCommand("cmd-doc", "tenant1", "user1", "session1",
                null, "web", "帮我分析这个文档。",
                List.of(new AttachmentRef("doc1", "财务报表.pdf", "application/pdf", 1L)), Map.of());

        RouteSignalResult result = service.routeInitialWithProgress(new RouteSignalRequest(
                        "run-doc", user, session, original, original.attachments(), memory,
                        "帮我分析这个文档。 [用户上传文件] 财务报表.pdf"))
                .filter(RouteSignalFrame::resultFrame)
                .map(RouteSignalFrame::result)
                .blockLast();

        assertThat(result).isNotNull();
        assertThat(result.route().type()).isEqualTo(RouteType.DOMAIN_AGENT);
        assertThat(capturedIntentCommand.get()).isNotNull();
        assertThat(capturedIntentCommand.get().message())
                .isEqualTo("帮我分析这个文档。 [用户上传文件] 财务报表.pdf");
        assertThat(original.message()).isEqualTo("帮我分析这个文档。");
    }

    @Test
    void routeInitialWithProgressEmitsIntentAgentEventsBeforeRouteResult() {
        AtomicInteger intentCalls = new AtomicInteger();
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> {
                    intentCalls.incrementAndGet();
                    return simpleDomainAgentIntent();
                });

        StepVerifier.create(service.routeInitialWithProgress(new RouteSignalRequest(
                        "run1", user, session, command, List.of(), memory)), 1)
                .assertNext(frame -> {
                    assertThat(frame.eventFrame()).isTrue();
                    assertThat(frame.event().type()).isEqualTo("runtime.progress");
                    assertThat(frame.event().payload())
                            .containsEntry("source", "intent-agent")
                            .containsEntry("sourceType", "intent-start")
                            .containsEntry("stage", "intent_calling")
                            .containsEntry("routeTrigger", "first_turn");
                })
                .thenRequest(1)
                .assertNext(frame -> {
                    assertThat(frame.eventFrame()).isTrue();
                    assertThat(frame.event().type()).isEqualTo("runtime.progress");
                    assertThat(frame.event().payload())
                            .containsEntry("source", "intent-agent")
                            .containsEntry("sourceType", "intent-result")
                            .containsEntry("routeAction", "ROUTE_SINGLE")
                            .containsEntry("intentId", "employee.reimbursement")
                            .containsEntry("skillId", "employee_reimbursement_agent")
                            .containsEntry("targetProvider", "domain-agent")
                            .containsEntry("targetId", "employee_reimbursement_agent");
                })
                .thenRequest(1)
                .assertNext(frame -> {
                    assertThat(frame.resultFrame()).isTrue();
                    assertThat(frame.result().route().type()).isEqualTo(RouteType.DOMAIN_AGENT);
                    assertThat(frame.result().route().selectedAgentCode()).isEqualTo("employee_reimbursement_agent");
                })
                .verifyComplete();
        assertThat(intentCalls).hasValue(1);
    }

    @Test
    void nonFirstTurnUsesFallbackFollowupTrigger() {
        AtomicReference<MemoryContext> capturedMemory = new AtomicReference<>();
        RouteMemoryApplicationService routeMemoryService = new RouteMemoryApplicationService(null, null, null) {
            @Override
            public boolean latestRouteIsRelayFallback(UserContext user, String sessionId) {
                return true;
            }

            @Override
            public RouteMemoryContext loadForIntent(UserContext user, String sessionId, String routeTrigger,
                                                    Map<String, Object> lastIntentRejectReason) {
                return new RouteMemoryContext(routeTrigger,
                        List.of(Map.of("type", "NO_MATCH", "query", "上一轮复杂问题", "intent", "")),
                        lastIntentRejectReason);
            }
        };
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> {
                    capturedMemory.set(memory);
                    return simpleDomainAgentIntent();
                },
                routeMemoryService);
        ChatCommand followUp = new ChatCommand("cmd-follow-up", "tenant1", "user1", "session1",
                null, "web", "继续分析", List.of(), Map.of(),
                null, null, com.huawei.it.ex.one.domain.chat.ChatRunMode.NEXT,
                "msg-parent", null, null, null);

        RouteSignalResult result = service.routeInitial(user, session, followUp, List.of(), memory);

        assertThat(result.route().type()).isEqualTo(RouteType.DOMAIN_AGENT);
        assertThat(capturedMemory.get().routeMemory().routeTrigger()).isEqualTo("fallback_followup");
        assertThat(capturedMemory.get().routeMemory().history()).containsExactly(
                Map.of("type", "NO_MATCH", "query", "上一轮复杂问题", "intent", ""));
    }

    @Test
    void sameRunInlineRouteIsMergedWithoutWaitingForRouteMemoryWrite() {
        Map<String, Object> appliedRoute = Map.of(
                "type", "route",
                "query", "原始财经问题",
                "intent", "资金助手");
        MemoryContext inlineMemory = memory.withRouteMemory(new RouteMemoryContext(
                "first_turn", List.of(appliedRoute), Map.of()));
        AtomicReference<MemoryContext> capturedMemory = new AtomicReference<>();
        RouteMemoryApplicationService routeMemoryService = new RouteMemoryApplicationService(null, null, null) {
            @Override
            public boolean latestRouteIsRelayFallback(UserContext user, String sessionId) {
                return false;
            }

            @Override
            public RouteMemoryContext loadForIntent(UserContext user, String sessionId, String routeTrigger,
                                                    Map<String, Object> lastIntentRejectReason) {
                return new RouteMemoryContext(routeTrigger, List.of(), lastIntentRejectReason);
            }
        };
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> {
                    capturedMemory.set(memory);
                    return simpleDomainAgentIntent();
                },
                routeMemoryService);

        RouteSignalResult result = service.routeInitial(user, session, command, List.of(), inlineMemory);

        assertThat(result.route().type()).isEqualTo(RouteType.DOMAIN_AGENT);
        assertThat(capturedMemory.get().routeMemory().history()).containsExactly(appliedRoute);
    }

    @Test
    void sameRunInlineNoMatchIsMergedAsRouteHistory() {
        Map<String, Object> noMatch = Map.of(
                "type", "NO_MATCH",
                "query", "上一轮未命中的问题",
                "intent", "");
        MemoryContext inlineMemory = memory.withRouteMemory(new RouteMemoryContext(
                "fallback_followup", List.of(noMatch), Map.of()));
        AtomicReference<MemoryContext> capturedMemory = new AtomicReference<>();
        RouteMemoryApplicationService routeMemoryService = new RouteMemoryApplicationService(null, null, null) {
            @Override
            public boolean latestRouteIsRelayFallback(UserContext user, String sessionId) {
                return true;
            }

            @Override
            public RouteMemoryContext loadForIntent(UserContext user, String sessionId, String routeTrigger,
                                                    Map<String, Object> lastIntentRejectReason) {
                return new RouteMemoryContext(routeTrigger, List.of(), lastIntentRejectReason);
            }
        };
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> {
                    capturedMemory.set(memory);
                    return simpleDomainAgentIntent();
                },
                routeMemoryService);

        RouteSignalResult result = service.routeInitial(user, session, command, List.of(), inlineMemory);

        assertThat(result.route().type()).isEqualTo(RouteType.DOMAIN_AGENT);
        assertThat(capturedMemory.get().routeMemory().history()).containsExactly(noMatch);
    }

    @Test
    void topLevelUserCorrectionTriggerWinsOverMetadataAndFallback() {
        AtomicReference<MemoryContext> capturedMemory = new AtomicReference<>();
        RouteMemoryApplicationService routeMemoryService = new RouteMemoryApplicationService(null, null, null) {
            @Override
            public boolean latestRouteIsRelayFallback(UserContext user, String sessionId) {
                return true;
            }

            @Override
            public RouteMemoryContext loadForIntent(UserContext user, String sessionId, String routeTrigger,
                                                    Map<String, Object> lastIntentRejectReason) {
                return new RouteMemoryContext(routeTrigger, List.of(), lastIntentRejectReason);
            }
        };
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> {
                    capturedMemory.set(memory);
                    return simpleDomainAgentIntent();
                },
                routeMemoryService);
        ChatCommand correction = new ChatCommand("cmd2", "tenant1", "user1", "session1",
                null, "web", "用户主动修正路由", List.of(), Map.of("routeTrigger", "first_turn"),
                null, null, com.huawei.it.ex.one.domain.chat.ChatRunMode.NEXT,
                null, null, null, "user_correction");

        RouteSignalResult result = service.routeInitial(user, session, correction, List.of(), memory);

        assertThat(result.route().type()).isEqualTo(RouteType.DOMAIN_AGENT);
        assertThat(capturedMemory.get().routeMemory().routeTrigger()).isEqualTo("user_correction");
    }

    @Test
    void metadataCannotForgeFirstTurnForFollowUp() {
        AtomicReference<MemoryContext> capturedMemory = new AtomicReference<>();
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> {
                    capturedMemory.set(memory);
                    return simpleDomainAgentIntent();
                });
        ChatCommand followUp = new ChatCommand("cmd-follow-up", "tenant1", "user1", "session1",
                null, "web", "继续分析", List.of(), Map.of(
                "routeTrigger", "first_turn",
                "conversationContext", Map.of("routeTrigger", "first_turn")),
                null, null, com.huawei.it.ex.one.domain.chat.ChatRunMode.NEXT,
                "msg-parent", null, null, null);

        RouteSignalResult result = service.routeInitial(user, session, followUp, List.of(), memory);

        assertThat(result.route().type()).isEqualTo(RouteType.DOMAIN_AGENT);
        assertThat(capturedMemory.get().routeMemory().routeTrigger()).isEqualTo("fallback_followup");
    }

    @Test
    @SuppressWarnings("unchecked")
    void userCorrectionAddsUserOnlyMemoryToLatestVisibleRouteWithoutChangingRouteAction() {
        AtomicReference<MemoryContext> capturedMemory = new AtomicReference<>();
        RouteMemoryApplicationService routeMemoryService = new RouteMemoryApplicationService(null, null, null) {
            @Override
            public boolean latestRouteIsRelayFallback(UserContext user, String sessionId) {
                return false;
            }

            @Override
            public RouteMemoryContext loadForIntent(UserContext user, String sessionId, String routeTrigger,
                                                    Map<String, Object> lastIntentRejectReason) {
                return new RouteMemoryContext(
                        routeTrigger,
                        List.of(Map.of(
                                "type", "route",
                                "query", "查询经营数据",
                                "intent", "finance_data_query",
                                "routeAction", "ROUTE_SINGLE")),
                        lastIntentRejectReason,
                        "run-route");
            }
        };
        MemoryProperties memoryProperties = new MemoryProperties();
        memoryProperties.getShortTerm().setEnabled(true);
        ShortTermMemoryContextAssembler assembler = new ShortTermMemoryContextAssembler(
                memoryProperties,
                values -> values.stream().mapToInt(value -> value.content().length()).sum(),
                new com.fasterxml.jackson.databind.ObjectMapper());
        RouteSignalApplicationService service = new RouteSignalApplicationService(
                request -> UseCaseMatchResult.notMatched("disabled"),
                new BlockingIntentAgentRuntime((intentCommand, intentMemory, routeUser) -> {
                    capturedMemory.set(intentMemory);
                    return simpleDomainAgentIntent();
                }),
                new RoutingPolicy(0.85),
                new RouteSignalProperties(false, true, IntentFailureStrategy.RELAY_FALLBACK),
                routeMemoryService,
                assembler);
        List<ChatMessage> recent = List.of(
                message("m1", null, "run-route", "user", "查询经营数据", 1),
                message("m2", "m1", "run-route", "assistant", "经营数据如下", 2),
                message("m3", "m2", "run-follow", "user", "华南区域呢", 3),
                message("m4", "m3", "run-follow", "assistant", "华南数据如下", 4));
        MemoryContext sourceMemory = new MemoryContext(recent, List.of(), RouteMemoryContext.empty(), true, List.of());
        ChatCommand correction = new ChatCommand("cmd2", "tenant1", "user1", "session1",
                null, "web", "改用深度分析技能", List.of(), Map.of(),
                null, null, com.huawei.it.ex.one.domain.chat.ChatRunMode.NEXT,
                null, null, null, "user_correction");

        RouteSignalResult result = service.routeInitialWithProgress(new RouteSignalRequest(
                        "run-current", user, session, correction, List.of(), sourceMemory))
                .filter(RouteSignalFrame::resultFrame)
                .map(RouteSignalFrame::result)
                .blockLast();

        assertThat(result).isNotNull();
        Map<String, Object> route = capturedMemory.get().routeMemory().history().getFirst();
        assertThat(route).containsEntry("routeAction", "ROUTE_SINGLE");
        assertThat((List<ConversationMemoryMessage>) route.get("domainSessionMessages"))
                .containsExactly(new ConversationMemoryMessage("user", "华南区域呢"));
    }

    @Test
    void intentWaitingClarificationStopsAtWaitingRoute() {
        IntentService intentService = new IntentService() {
            @Override
            public IntentDecision recognize(ChatCommand command, MemoryContext memory, UserContext user) {
                throw new AssertionError("recognizeForRouting should be used");
            }

            @Override
            public IntentRecognitionResult recognizeForRouting(ChatCommand command, MemoryContext memory, UserContext user) {
                return IntentRecognitionResult.waitingClarification(Map.of(
                        "question", "请选择报销类型",
                        "options", List.of("差旅", "采购")
                ), "intent-session-1", "intent-request-1");
            }
        };
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                intentService);

        RouteSignalResult result = service.routeInitial(user, session, command, List.of(), memory);

        assertThat(result.waitingIntentClarification()).isTrue();
        assertThat(result.route().type()).isEqualTo(RouteType.SYSTEM_RESPONSE);
        assertThat(result.intentClarificationPayload())
                .containsEntry("source", "intent-agent")
                .containsEntry("sourceType", "intent-clarification-request")
                .containsEntry("interactionType", "INTENT_CLARIFICATION")
                .containsEntry("intentSessionId", "intent-session-1")
                .containsEntry("intentRequestId", "intent-request-1");
    }

    @Test
    void clarifyAnswerUsesInlineHistoryWhenRouteMemoryIsUnavailable() {
        AtomicReference<MemoryContext> capturedMemory = new AtomicReference<>();
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> {
                    capturedMemory.set(memory);
                    return simpleDomainAgentIntent();
                });
        ChatCommand clarifyAnswer = new ChatCommand("cmd2", "tenant1", "user1", "session1",
                null, "web", "处理方案", List.of(), Map.of(
                "routeTrigger", "clarify_answer",
                "intentClarification", Map.of(
                        "originalQuery", "再帮我看下方案",
                        "clarificationHistory", List.of(Map.of(
                                "type", "clarify",
                                "query", "再帮我看下方案",
                                "clarifyQuestion", "你想看处理方案还是项目方案？",
                                "clarificationType", "AMBIGUOUS_ROUTE",
                                "answer", "处理方案",
                                "candidateIntents", List.of(
                                        Map.of(
                                                "intentId", " intent-a ",
                                                "intentName", " 技能A ",
                                                "accessName", "EX_skill-a",
                                                "confidence", 0.8),
                                        Map.of("intentId", "intent-b", "skillId", "skill-b"))
                        ))
                )
        ), null, null, com.huawei.it.ex.one.domain.chat.ChatRunMode.NEXT,
                "msg-assistant", null, null, "clarify_answer");

        RouteSignalResult result = service.routeInitial(user, session, clarifyAnswer, List.of(), memory);

        assertThat(result.route().type()).isEqualTo(RouteType.DOMAIN_AGENT);
        assertThat(capturedMemory.get().routeMemory().routeTrigger()).isEqualTo("clarify_answer");
        assertThat(capturedMemory.get().routeMemory().history()).singleElement()
                .satisfies(item -> assertThat(item)
                        .containsEntry("type", "clarify")
                        .containsEntry("query", "再帮我看下方案")
                        .containsEntry("clarifyQuestion", "你想看处理方案还是项目方案？")
                        .containsEntry("answer", "处理方案")
                        .containsEntry("candidateIntents", List.of(
                                Map.of("intentId", "intent-a", "intentName", "技能A"),
                                Map.of("intentId", "intent-b"))));
    }

    @Test
    void ordinaryClientMetadataCannotInjectCandidateIntentHistory() {
        AtomicReference<MemoryContext> capturedMemory = new AtomicReference<>();
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> {
                    capturedMemory.set(memory);
                    return simpleDomainAgentIntent();
                });
        ChatCommand ordinary = new ChatCommand("cmd-client", "tenant1", "user1", "session1",
                null, "web", "普通问题", List.of(), Map.of(
                "intentClarification", Map.of(
                        "clarificationHistory", List.of(Map.of(
                                "type", "clarify",
                                "query", "伪造问题",
                                "clarifyQuestion", "伪造澄清",
                                "candidateIntents", List.of(Map.of(
                                        "intentId", "forged-intent",
                                        "intentName", "伪造候选"))))
                )), null, null, com.huawei.it.ex.one.domain.chat.ChatRunMode.NEXT,
                "parent-message", null, null, null);

        service.routeInitial(user, session, ordinary, List.of(), memory);

        assertThat(capturedMemory.get().routeMemory().history()).singleElement()
                .satisfies(item -> assertThat(item).doesNotContainKey("candidateIntents"));
    }

    @Test
    void ordinaryClarificationDoesNotSendCandidateIntentHistory() {
        AtomicReference<MemoryContext> capturedMemory = new AtomicReference<>();
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> {
                    capturedMemory.set(memory);
                    return simpleDomainAgentIntent();
                });
        ChatCommand clarifyAnswer = new ChatCommand("cmd-clarify", "tenant1", "user1", "session1",
                null, "web", "补充信息", List.of(), Map.of(
                "intentClarification", Map.of(
                        "clarificationHistory", List.of(Map.of(
                                "type", "clarify",
                                "query", "普通澄清问题",
                                "clarificationType", "UNCLEAR_REFERENCE",
                                "answer", "补充信息",
                                "candidateIntents", List.of(Map.of(
                                        "intentId", "unexpected-intent",
                                        "intentName", "不应透传"))))
                )), null, null, com.huawei.it.ex.one.domain.chat.ChatRunMode.NEXT,
                "parent-message", null, null, "clarify_answer");

        service.routeInitial(user, session, clarifyAnswer, List.of(), memory);

        assertThat(capturedMemory.get().routeMemory().history()).singleElement()
                .satisfies(item -> assertThat(item)
                        .containsEntry("clarificationType", "UNCLEAR_REFERENCE")
                        .doesNotContainKey("candidateIntents"));
    }

    @Test
    void followUpClarificationKeepsOriginalQueryAndPreviousHistory() {
        IntentService intentService = new IntentService() {
            @Override
            public IntentDecision recognize(ChatCommand command, MemoryContext memory, UserContext user) {
                throw new AssertionError("recognizeForRouting should be used");
            }

            @Override
            public IntentRecognitionResult recognizeForRouting(ChatCommand command, MemoryContext memory, UserContext user) {
                return IntentRecognitionResult.waitingClarification(Map.of(
                        "clarifyQuestion", "你关注哪个区域？",
                        "type", "UNCLEAR_REFERENCE"
                ), "intent-session-2", "intent-request-2");
            }
        };
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                intentService);
        ChatCommand clarifyAnswer = new ChatCommand("cmd2", "tenant1", "user1", "session1",
                null, "web", "处理方案", List.of(), Map.of(
                "routeTrigger", "clarify_answer",
                "intentClarification", Map.of(
                        "originalQuery", "再帮我看下方案",
                        "clarificationHistory", List.of(Map.of(
                                "type", "clarify",
                                "query", "再帮我看下方案",
                                "clarifyQuestion", "你想看处理方案还是项目方案？",
                                "answer", "处理方案"
                        ))
                )
        ), null, null, com.huawei.it.ex.one.domain.chat.ChatRunMode.NEXT,
                "msg-assistant", null, null, "clarify_answer");

        RouteSignalResult result = service.routeInitial(user, session, clarifyAnswer, List.of(), memory);

        assertThat(result.waitingIntentClarification()).isTrue();
        assertThat(result.intentClarificationPayload())
                .containsEntry("originalQuery", "再帮我看下方案")
                .containsEntry("clarifyTriggerQuery", "处理方案");
        assertThat((List<?>) result.intentClarificationPayload().get("clarificationHistory"))
                .singleElement()
                .satisfies(item -> assertThat((Map<String, Object>) item)
                        .containsEntry("query", "再帮我看下方案")
                        .containsEntry("answer", "处理方案"));
    }

    @Test
    void externalSignalFailuresDoNotBlockRuntimeFallback() {
        RouteSignalApplicationService service = service(true, true,
                request -> {
                    throw new IllegalStateException("use case down");
                },
                (command, memory, user) -> {
                    throw new IllegalStateException("intent down");
                });

        RouteSignalResult result = service.routeInitial(user, session, command, List.of(), memory);

        assertThat(result.route().type()).isEqualTo(RouteType.AGENT_RUNTIME);
        assertThat(result.intentDecision()).isNotNull();
        assertThat(result.intentDecision().intentCode()).isEqualTo("finance.runtime.degraded");
        assertThat(result.intentDecision().raw()).containsEntry("source", "intent-agent-degraded")
                .containsEntry("reason", "intent down");
        assertThat(result.intentFailureStrategy()).isEqualTo(IntentFailureStrategy.RELAY_FALLBACK);
    }

    @Test
    void failRunStrategyReturnsFailureResultWithoutRuntimeRoute() {
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> {
                    throw new IllegalStateException("intent down");
                }, null, IntentFailureStrategy.FAIL_RUN);

        List<RouteSignalFrame> frames = service.routeInitialWithProgress(new RouteSignalRequest(
                "run1", user, session, command, List.of(), memory)).collectList().block();

        assertThat(frames).isNotNull();
        assertThat(frames)
                .filteredOn(frame -> frame.eventFrame()
                        && "intent-result".equals(frame.event().payload().get("sourceType")))
                .singleElement()
                .satisfies(frame -> assertThat(frame.event().payload())
                        .containsEntry("routeAction", "DEGRADED")
                        .containsEntry("failureStrategy", "FAIL_RUN")
                        .containsEntry("targetProvider", "none")
                        .containsEntry("suggestedAction", "SELECT_DOMAIN_AGENT"));
        RouteSignalResult result = frames.getLast().result();
        assertThat(result.failRunOnIntentFailure()).isTrue();
        assertThat(result.route()).isNull();
        assertThat(result.intentDecision().intentCode()).isEqualTo("finance.runtime.degraded");
    }

    @Test
    void failRunStrategyDoesNotTreatValidNoMatchAsFailure() {
        IntentDecision noMatch = new IntentDecision(
                "finance.runtime.no_intent", "未识别到可用意图，进入 FIN Supervisor Agent",
                TaskComplexity.COMPLEX,
                0.0, false, null, Map.of("routeAction", "NO_MATCH"), List.of(), Map.of());
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> noMatch,
                null,
                IntentFailureStrategy.FAIL_RUN);

        RouteSignalResult result = service.routeInitial(user, session, command, List.of(), memory);

        assertThat(result.route().type()).isEqualTo(RouteType.AGENT_RUNTIME);
        assertThat(result.intentFailure()).isFalse();
        assertThat(result.failRunOnIntentFailure()).isFalse();
    }

    @Test
    void noMatchDisplayNameFlowsToIntentResultWithoutChangingRelayRoute() {
        IntentDecision noMatch = new IntentDecision(
                "finance.runtime.no_intent", "未识别到可用意图，进入 FIN Supervisor Agent",
                TaskComplexity.COMPLEX, 0.0, false, null,
                Map.of("routeAction", "NO_MATCH"), List.of(), Map.of());
        RouteSignalApplicationService service = service(false, true,
                request -> UseCaseMatchResult.notMatched("disabled"),
                (command, memory, user) -> noMatch);

        List<RouteSignalFrame> frames = service.routeInitialWithProgress(new RouteSignalRequest(
                "run1", user, session, command, List.of(), memory)).collectList().block();

        assertThat(frames).isNotNull();
        assertThat(frames)
                .filteredOn(frame -> frame.eventFrame()
                        && "intent-result".equals(frame.event().payload().get("sourceType")))
                .singleElement()
                .satisfies(frame -> assertThat(frame.event().payload())
                        .containsEntry("message", "已完成意图识别")
                        .containsEntry("intentCode", "finance.runtime.no_intent")
                        .containsEntry("intentName", "未识别到可用意图，进入 FIN Supervisor Agent")
                        .containsEntry("routeAction", "NO_MATCH")
                        .containsEntry("targetProvider", "relay"));
        assertThat(frames.getLast().result().route().type()).isEqualTo(RouteType.AGENT_RUNTIME);
    }

    @Test
    void intentAgentStreamErrorAlsoUsesConfiguredFailureStrategy() {
        RouteSignalApplicationService service = new RouteSignalApplicationService(
                request -> UseCaseMatchResult.notMatched("disabled"),
                request -> reactor.core.publisher.Flux.error(new IllegalStateException("stream down")),
                new RoutingPolicy(0.85),
                new RouteSignalProperties(false, true, IntentFailureStrategy.FAIL_RUN));

        RouteSignalResult result = service.routeInitial(user, session, command, List.of(), memory);

        assertThat(result.failRunOnIntentFailure()).isTrue();
        assertThat(result.intentDecision()).isNotNull();
        assertThat(result.intentDecision().intentCode()).isEqualTo("finance.runtime.degraded");
        assertThat(result.intentFailureReason()).contains("stream down");
    }

    private RouteSignalApplicationService service(boolean useCaseEnabled, boolean intentEnabled,
                                                  UseCaseLibraryClient useCaseLibraryClient,
                                                  IntentService intentService) {
        return service(useCaseEnabled, intentEnabled, useCaseLibraryClient, intentService, null);
    }

    private RouteSignalApplicationService service(boolean useCaseEnabled, boolean intentEnabled,
                                                  UseCaseLibraryClient useCaseLibraryClient,
                                                  IntentService intentService,
                                                  RouteMemoryApplicationService routeMemoryService) {
        return service(useCaseEnabled, intentEnabled, useCaseLibraryClient, intentService, routeMemoryService,
                IntentFailureStrategy.RELAY_FALLBACK);
    }

    private RouteSignalApplicationService service(boolean useCaseEnabled, boolean intentEnabled,
                                                  UseCaseLibraryClient useCaseLibraryClient,
                                                  IntentService intentService,
                                                  RouteMemoryApplicationService routeMemoryService,
                                                  IntentFailureStrategy failureStrategy) {
        return new RouteSignalApplicationService(useCaseLibraryClient, new BlockingIntentAgentRuntime(intentService),
                new RoutingPolicy(0.85),
                new RouteSignalProperties(useCaseEnabled, intentEnabled, failureStrategy), routeMemoryService);
    }

    private IntentDecision simpleDomainAgentIntent() {
        return new IntentDecision("employee.reimbursement", "员工报销", TaskComplexity.SIMPLE, 0.92,
                true, "employee_reimbursement_agent", Map.of(), List.of(), Map.of());
    }

    private IntentDecision complexIntent(double confidence) {
        return new IntentDecision("finance.complex", "复杂财经任务", TaskComplexity.COMPLEX, confidence,
                false, null, Map.of(), List.of(), Map.of());
    }

    private ChatMessage message(String id,
                                String parentMessageId,
                                String runId,
                                String role,
                                String content,
                                long nodeOrder) {
        return new ChatMessage(
                id,
                "tenant1",
                "user1",
                "session1",
                parentMessageId,
                nodeOrder,
                Math.toIntExact(nodeOrder - 1),
                0,
                role,
                content,
                null,
                runId,
                "NORMAL",
                false,
                null,
                null,
                null,
                null,
                null,
                Instant.EPOCH.plusSeconds(nodeOrder));
    }
}
