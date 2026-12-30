/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.runtime.relay;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.huawei.it.ex.one.application.config.AgentRuntimeForwardCookieProperties;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeCancelRequest;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeInteractionResponseRequest;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeRequest;
import com.huawei.it.ex.one.application.integration.agent.ProactiveDispatch;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.integration.agent.RuntimeInteractionDispatchState;
import com.huawei.it.ex.one.application.integration.agent.RuntimeSessionMode;
import com.huawei.it.ex.one.application.integration.agent.SkillUsageRecorder;
import com.huawei.it.ex.one.common.trace.TraceContext;
import com.huawei.it.ex.one.domain.chat.AttachmentRef;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.domain.document.UploadedDocument;
import com.huawei.it.ex.one.domain.memory.ConversationMemoryMessage;
import com.huawei.it.ex.one.domain.memory.MemoryContext;
import com.huawei.it.ex.one.domain.routing.RouteTarget;
import com.huawei.it.ex.one.domain.routing.RuntimeProfile;
import com.huawei.it.ex.one.domain.runtime.RelayOutputModeMetadata;
import com.huawei.it.ex.one.domain.runtime.RuntimeProfileMetadata;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.reactivestreams.Publisher;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.HandshakeInfo;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.client.WebSocketClient;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Stream;

class RelayWebSocketRuntimeAdapterTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void recordsFinalRoleOnlyForDispatchedExpertQueriesAndAnswers(boolean expert, boolean answer) {
        String session = expert ? "expert-session-1" : "relay-session-1";
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"" + session + "\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\"}"));
        var adapter = adapter(client);
        var usage = mock(SkillUsageRecorder.class);
        adapter.setSkillUsageRecorder(usage);
        var call = answer
                ? adapter.continueWithUserResponse(expert ? expertInteractionRequest() : interactionRequest())
                : adapter.query(expert ? expertRequest(session, RuntimeSessionMode.RESUME, MemoryContext.empty())
                        : request(session, RuntimeForwardHeaders.empty()));
        verifyNoInteractions(usage);
        StepVerifier.create(call).expectNextCount(3).verifyComplete();
        assertThat(client.sent()).hasSize(2);
        if (expert) {
            verify(usage).record("tenant1", "user1", 1001L, SkillUsageRecorder.TargetType.DOMAIN_EXPERT,
                    "system-awareness");
        }
        verifyNoMoreInteractions(usage);
    }

    @Test
    void automaticExpertRerouteInProactiveRunSendsFramesWithoutRecordingUsage() {
        var client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"expert-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\"}"));
        var adapter = adapter(client);
        var usage = mock(SkillUsageRecorder.class);
        adapter.setSkillUsageRecorder(usage);
        var request = expertRequest("expert-session-1", RuntimeSessionMode.RESUME, MemoryContext.empty());
        var dispatch = new ProactiveDispatch(request.runId());
        StepVerifier.create(adapter.query(request).contextWrite(ctx -> ctx.put(ProactiveDispatch.class, dispatch)))
                .expectNextCount(3).verifyComplete();
        assertThat(dispatch.last()).isEqualTo(new ProactiveDispatch.Target("system-awareness", false));
        assertThat(client.sent()).hasSize(2);
        verifyNoInteractions(usage);
    }

    @Test
    void failedExpertHandshakeDoesNotRefreshUsage() {
        var client = new FakeWebSocketClient(List.of("{\"type\":\"error\",\"message\":\"config failed\"}"));
        var adapter = adapter(client);
        var usage = mock(SkillUsageRecorder.class);
        adapter.setSkillUsageRecorder(usage);
        StepVerifier.create(adapter.query(expertRequest(null, RuntimeSessionMode.NEW, MemoryContext.empty())))
                .expectError(RelayRuntimeProtocolException.class).verify();
        assertThat(client.sent()).hasSize(1);
        verifyNoInteractions(usage);
    }

    @ParameterizedTest
    @MethodSource("attachmentContentCases")
    void onlyBlankContentUsesTrustedDocumentNames(boolean expert, RuntimeSessionMode mode,
                                                  AttachmentContentCase input) throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\"}"));
        AgentRuntimeRequest request = attachmentContentRequest(expert, mode, input);
        JsonNode before = objectMapper.findAndRegisterModules().valueToTree(request);

        StepVerifier.create(adapter(client).query(request)).expectNextCount(3).verifyComplete();

        assertThat(client.sent()).hasSize(2);
        JsonNode config = objectMapper.readTree(client.sent().get(0));
        assertThat(config.path("type").asText()).isEqualTo("config");
        assertThat(config.path("config").path("sessionMode").asText()).isEqualTo(mode.name().toLowerCase(Locale.ROOT));
        assertThat(config.path("config").path("sessionId").asText())
                .isEqualTo(mode == RuntimeSessionMode.NEW ? "session1" : "relay-session-1");
        assertThat(config.path("config").path("appMode").asText()).isEqualTo(expert ? "domain_expert" : "delegate");
        Map<String, Object> expected = new HashMap<>();
        expected.put("type", expert ? "chat_expert" : "user-message");
        if (expert) {
            expected.put("roleName", "system-awareness");
        }
        expected.put("content", input.expected());
        expected.put("traceId", "attachment-trace");
        expected.put("messages", request.memoryContext().agentRuntimeMessages());
        expected.put("metadata", Map.of("sceneParam", request.metadata().get("sceneParam"),
                "userAccount", "account1", "globalUserId", 1001L));
        assertThat(objectMapper.readTree(client.sent().get(1)))
                .isEqualTo(objectMapper.readTree(objectMapper.writeValueAsString(expected)));
        assertThat(objectMapper.<JsonNode>valueToTree(request)).isEqualTo(before);
    }

    private static Stream<Arguments> attachmentContentCases() {
        List<AttachmentContentCase> cases = List.of(
                new AttachmentContentCase(null, List.of("销售数据.xlsx"), "[用户上传文件] 销售数据.xlsx"),
                new AttachmentContentCase("", List.of("销售数据.xlsx", "指标说明.pdf"),
                        "[用户上传文件] 销售数据.xlsx，指标说明.pdf"),
                new AttachmentContentCase(" \t\n", List.of("\uD83D\uDCCA.xlsx", "报告.pdf", "\uD83D\uDCCA.xlsx"),
                        "[用户上传文件] \uD83D\uDCCA.xlsx，报告.pdf，\uD83D\uDCCA.xlsx"),
                new AttachmentContentCase("  分析文件\n", List.of("销售数据.xlsx"), "  分析文件\n"),
                new AttachmentContentCase("[用户上传文档] 销售数据.xlsx", List.of("销售数据.xlsx"),
                        "[用户上传文档] 销售数据.xlsx"),
                new AttachmentContentCase(null, List.of(), ""),
                new AttachmentContentCase("", List.of(), ""),
                new AttachmentContentCase(" \t", List.of(), " \t"),
                new AttachmentContentCase(null, Arrays.asList(null, "", " \t"), ""),
                new AttachmentContentCase(" \t", Arrays.asList(null, "", " \t"), " \t"),
                new AttachmentContentCase("", Arrays.asList(null, "", " ", " 文件.pdf "), "[用户上传文件]  文件.pdf "));
        return Stream.of(false, true).flatMap(expert -> Stream.of(RuntimeSessionMode.NEW, RuntimeSessionMode.RESUME)
                .flatMap(mode -> cases.stream().map(input -> Arguments.of(expert, mode, input))));
    }

    private AgentRuntimeRequest attachmentContentRequest(boolean expert, RuntimeSessionMode mode,
                                                         AttachmentContentCase input) {
        AgentRuntimeRequest base = expert ? expertRequest("relay-session-1", mode, MemoryContext.empty())
                : request("relay-session-1", mode, "run1");
        List<UploadedDocument> documents = input.names().stream().map(name -> new UploadedDocument(
                "doc-1", "tenant1", "user1", "session1", name, "test", "locator", "application/pdf", 12,
                "AVAILABLE", "LOCAL_UPLOAD", null, "{}", Instant.EPOCH, Instant.EPOCH)).toList();
        MemoryContext memory = new MemoryContext(List.of(), List.of(), null, true, List.of(
                new ConversationMemoryMessage("user", "历史问题"),
                new ConversationMemoryMessage("assistant", "历史回答")));
        return new AgentRuntimeRequest(base.tenantId(), base.userId(), base.userAccount(), base.globalUserId(),
                base.sessionId(), base.runId(), base.runtimeSessionId(), mode, input.message(),
                List.of(new AttachmentRef("doc-1", "untrusted-name.pdf", null, null)), documents, memory,
                base.intentDecision(), base.routeTarget(), Map.of("sceneParam", Map.of("docList", List.of(
                        Map.of("docId", "provider-doc", "docName", "metadata-name.pdf", "url", "https://files.test/doc")))),
                base.bindingMetadata(), base.forwardHeaders(), new TraceContext("attachment-trace"));
    }

    private record AttachmentContentCase(String message, List<String> names, String expected) { }

    @ParameterizedTest
    @CsvSource({
            "questionnaireIgnoreUser,relay-ignore-user",
            "questionnaireIgnoreTimeout,relay-ignore-timeout",
            "questionnaireIgnoreMixed,relay-ignore-mixed",
            "questionnairePartialAnswer,relay-partial",
            "questionnaireIgnoreOnly,relay-ignore-only"
    })
    void swaggerExamplesMatchDocumentedRelayFrames(String frontendName, String wireName) throws Exception {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        JsonNode api = objectMapper.valueToTree(new Yaml(new SafeConstructor(options)).load(
                Files.readString(Path.of("docs/openapi/financeex-chatservice-v1.yaml"))));
        JsonNode front = api.path("paths").path("/v1/chat/runs").path("post").path("requestBody")
                .path("content").path("application/json").path("examples").path(frontendName).path("value");
        Map<String, Object> response = objectMapper.convertValue(front,
                new com.fasterxml.jackson.core.type.TypeReference<>() { });
        var request = new AgentRuntimeInteractionResponseRequest("tenant_demo", "user_demo", "demo_account", null,
                "session_demo", "run_B", "relay_session_demo", "relay", "interaction_questionnaire_001",
                "AGENT_CLARIFICATION", "approval_demo", response, RuntimeForwardHeaders.empty(), TraceContext.empty(),
                Map.of(AgentRuntimeInteractionResponseRequest.ASK_USER, true), RuntimeInteractionDispatchState.tracked());
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay_session_demo\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay_session_demo\"}"));
        StepVerifier.create(adapter(client).continueWithUserResponse(request)).expectNextCount(3).verifyComplete();
        var example = Pattern.compile("(?s)<!-- contract: " + wireName + " -->\\s+```json\\s+(.*?)```")
                .matcher(Files.readString(Path.of("docs/agent-runtime-forwarding.md")));
        assertThat(example.find()).as(wireName).isTrue();
        assertThat(client.sent()).hasSize(2);
        assertThat(objectMapper.readTree(client.sent().get(1))).isEqualTo(objectMapper.readTree(example.group(1)));
    }

    @Test
    void observedExpertHandshakePreservesBusinessTraceAndRecordsRealSession() throws Exception {
        try (var f = new com.huawei.it.ex.one.application.service.observation.ObservationTestFixture()) {
            f.start("run1");
            FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                    "{\"type\":\"session-ready\",\"session_id\":\"real-relay-session\"}",
                    "{\"type\":\"agent\",\"content\":\"answer\",\"is_streaming\":true}",
                    "{\"type\":\"session-state\",\"state\":\"completed\"}"));
            var adapter = adapter(client);
            adapter.setObservationSupport(f.recorder);
            var request = expertRequest(null, RuntimeSessionMode.NEW, MemoryContext.empty())
                    .withTurnTraceContext(f.turns.context("run1"));
            adapter.query(request).collectList().block(Duration.ofSeconds(2));
            com.huawei.it.ex.one.application.service.observation.ObservationTestFixture.await(
                    () -> f.calls.stream().anyMatch(c -> "FINISHED".equals(c.status())));
            assertThat(client.headers().getFirst("X-Trace-Id")).isEqualTo(f.turns.context("run1").traceId());
            assertThat(client.headers().getFirst("X-Observation-Id")).matches("[0-9a-f]{16}");
            assertThat(client.sent()).allSatisfy(frame -> assertThat(frame)
                    .doesNotContain(client.headers().getFirst("X-Trace-Id"), client.headers().getFirst("X-Observation-Id"),
                            "_turnObservation", "turnTraceContext"));
            assertThat(f.calls.getLast().agentMode()).isEqualTo("DOMAIN_EXPERT");
            assertThat(f.calls.getLast().skillId()).isEqualTo("system-awareness");
            assertThat(f.calls.getLast().runtimeSessionId()).isEqualTo("real-relay-session");
            assertThat(f.calls.getLast().outcome()).isEqualTo("COMPLETED");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"questionnaire", "QUESTIONNAIRE", "Questionnaire"})
    void observedQuestionnaireCaseVariantsPreserveTurnBoundaryAndPayload(String operationType) {
        try (var f = new com.huawei.it.ex.one.application.service.observation.ObservationTestFixture()) {
            f.start("run1");
            FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                    "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}",
                    "{\"type\":\"agent\",\"content\":\"before questionnaire\",\"is_streaming\":true}",
                    "{\"type\":\"approval-request\",\"approval_id\":\"approval-1\","
                            + "\"operation_type\":\"" + operationType + "\","
                            + "\"message\":\"Choose a period\","
                            + "\"questions\":[{\"question\":\"Which period?\",\"options\":[{\"label\":\"This month\"}]}],"
                            + "\"session_id\":\"relay-session-1\"}",
                    "{\"type\":\"agent\",\"content\":\"must not be consumed\",\"is_streaming\":true}"));
            var adapter = adapter(client);
            adapter.setObservationSupport(f.recorder);

            StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())
                            .withTurnTraceContext(f.turns.context("run1"))))
                    .assertNext(this::assertSessionReadyMetadata)
                    .assertNext(event -> {
                        assertThat(event.type()).isEqualTo("message.delta");
                        assertThat(event.payload()).containsEntry("delta", "before questionnaire");
                    })
                    .assertNext(event -> {
                        assertThat(event.type()).isEqualTo("runtime.card");
                        assertThat(event.payload())
                                .containsEntry("source", "relay")
                                .containsEntry("sourceType", "approval-request")
                                .containsEntry("operation_type", operationType)
                                .containsEntry("approval_id", "approval-1")
                                .containsEntry("message", "Choose a period")
                                .containsEntry("questions", List.of(Map.of("question", "Which period?",
                                        "options", List.of(Map.of("label", "This month")))));
                    })
                    .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                    .verifyComplete();

            com.huawei.it.ex.one.application.service.observation.ObservationTestFixture.await(
                    () -> f.calls.stream().anyMatch(c -> "FINISHED".equals(c.status())));
            assertThat(f.calls.stream().filter(c -> "FINISHED".equals(c.status())))
                    .singleElement().satisfies(call -> {
                        assertThat(call.operation()).isEqualTo("QUERY");
                        assertThat(call.runtimeSessionId()).isEqualTo("relay-session-1");
                        assertThat(call.outcome()).isEqualTo("WAITING_USER");
                    });
            f.turns.finishStart("run1");
        }
    }

    @Test
    void observedActiveStopDoesNotCreateAnotherWebsocket() {
        try (var f = new com.huawei.it.ex.one.application.service.observation.ObservationTestFixture()) {
            f.start("run1");
            ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient();
            var adapter = adapter(client, Duration.ofSeconds(2));
            adapter.setObservationSupport(f.recorder);
            StepVerifier.create(adapter.query(request("relay-session-1", RuntimeSessionMode.RESUME, "run1")
                            .withTurnTraceContext(f.turns.context("run1"))))
                    .then(() -> client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"))
                    .then(() -> adapter.cancel(cancelRequest("run1")
                            .withTurnTraceContext(f.turns.context("run1"))).block())
                    .thenCancel().verify();
            com.huawei.it.ex.one.application.service.observation.ObservationTestFixture.await(
                    () -> f.calls.stream().anyMatch(c -> "STOP_ACCEPTED".equals(c.outcome())));
            assertThat(client.executeCount()).isEqualTo(1);
            assertThat(client.sent()).contains("{\"type\":\"stop_all_agents\"}");
            assertThat(f.calls.stream().filter(c -> "FINISHED".equals(c.status())).map(c -> c.operation()))
                    .containsExactlyInAnyOrder("QUERY", "STOP");
        }
    }

    @Test
    void observedTemporaryStopAddsHandshakeHeadersOnly() {
        try (var f = new com.huawei.it.ex.one.application.service.observation.ObservationTestFixture()) {
            f.start("run1");
            FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                    "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}",
                    "{\"type\":\"session-state\",\"state\":\"paused\"}"));
            var adapter = adapter(client);
            adapter.setObservationSupport(f.recorder);
            adapter.cancel(cancelRequest("run1", "relay-session-1", new TraceContext("old-stop-trace"))
                    .withTurnTraceContext(f.turns.context("run1"))).block(Duration.ofSeconds(2));
            com.huawei.it.ex.one.application.service.observation.ObservationTestFixture.await(
                    () -> f.calls.stream().anyMatch(c -> "STOP_ACCEPTED".equals(c.outcome())));
            assertThat(client.headers().getFirst("X-Trace-Id")).isEqualTo(f.turns.context("run1").traceId());
            assertThat(client.sent().getFirst()).contains("old-stop-trace")
                    .doesNotContain(client.headers().getFirst("X-Trace-Id"), client.headers().getFirst("X-Observation-Id"));
            assertThat(client.sent().getLast()).isEqualTo("{\"type\":\"stop_all_agents\"}");
        }
    }

    @Test
    void skillBroadcastCardsDoNotTerminateTheTurnAsQuestionnaireRequests() {
        RelayWebSocketRuntimeAdapter adapter = adapter(new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"relay-start\",\"content\":\"starting\"}",
                RelaySkillCardTestFrames.URL_CARD,
                RelaySkillCardTestFrames.SCENE_CARD,
                "{\"type\":\"agent\",\"content\":\"继续执行\",\"is_streaming\":true}",
                "{\"type\":\"session-state\",\"state\":\"completed\"}"
        )));

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .expectNextMatches(event -> "runtime.metadata".equals(event.type()))
                .expectNextMatches(event -> "runtime.progress".equals(event.type()))
                .expectNextMatches(event -> "runtime.card".equals(event.type())
                        && "url".equals(event.payload().get("cardType")))
                .expectNextMatches(event -> "runtime.card".equals(event.type())
                        && "diyCardScene".equals(event.payload().get("cardType")))
                .expectNextMatches(event -> "message.delta".equals(event.type())
                        && "继续执行".equals(event.payload().get("delta")))
                .expectNextMatches(event -> "runtime.metadata".equals(event.type()))
                .expectNextMatches(event -> "message.completed".equals(event.type()))
                .verifyComplete();
    }

    @Test
    void sensitiveInformationRelayKeepsAnswerStreamAndFiltersProcessEvents() {
        List<String> frames = List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"relay-start\",\"content\":\"starting\"}",
                "{\"type\":\"agent-call\",\"content\":\"delegating\"}",
                "{\"type\":\"thinking-content-update\",\"content\":\"thinking\"}",
                "{\"type\":\"tool-execution\",\"content\":\"tool\"}",
                "{\"type\":\"citations\",\"content\":\"reference\"}",
                "{\"type\":\"expert_rejection\",\"content\":\"card\"}",
                RelaySkillCardTestFrames.URL_CARD,
                RelaySkillCardTestFrames.SCENE_CARD,
                "{\"type\":\"future-process-event\",\"content\":\"unknown\"}",
                "{\"type\":\"agent\",\"content\":\"流式回答\",\"is_streaming\":true}",
                "{\"type\":\"generate-response\",\"content\":\"最终回答\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\","
                        + "\"session_id\":\"relay-session-1\"}"
        );
        RelayWebSocketRuntimeAdapter adapter = adapter(new FakeWebSocketClient(frames));

        List<com.huawei.it.ex.one.domain.chat.ChatEvent> events = adapter.query(answerOnlyRequest())
                .collectList()
                .block();

        assertThat(events).isNotNull();
        assertThat(events).extracting(com.huawei.it.ex.one.domain.chat.ChatEvent::type)
                .containsExactly(
                        "runtime.metadata",
                        "message.delta",
                        "message.snapshot",
                        "runtime.metadata",
                        "message.completed");
        assertThat(events.get(0).payload()).containsEntry("sourceType", "session-ready");
        assertThat(events.get(1).payload()).containsEntry("delta", "流式回答");
        assertThat(events.get(2).payload()).containsEntry("content", "最终回答");
        assertThat(events.get(3).payload())
                .containsEntry("sourceType", "session-state")
                .containsEntry("state", "completed");
    }

    @Test
    void ordinaryDelegateKeepsFullProcessEventStream() {
        List<String> frames = List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"relay-start\",\"content\":\"starting\"}",
                "{\"type\":\"agent-call\",\"content\":\"delegating\"}",
                "{\"type\":\"thinking-content-update\",\"content\":\"thinking\"}",
                "{\"type\":\"tool-execution\",\"content\":\"tool\"}",
                "{\"type\":\"citations\",\"content\":\"reference\"}",
                "{\"type\":\"expert_rejection\",\"content\":\"card\"}",
                "{\"type\":\"future-process-event\",\"content\":\"unknown\"}",
                "{\"type\":\"agent\",\"content\":\"流式回答\",\"is_streaming\":true}",
                "{\"type\":\"generate-response\",\"content\":\"最终回答\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\","
                        + "\"session_id\":\"relay-session-1\"}"
        );
        RelayWebSocketRuntimeAdapter adapter = adapter(new FakeWebSocketClient(frames));

        List<com.huawei.it.ex.one.domain.chat.ChatEvent> events = adapter.query(
                        request(null, RuntimeForwardHeaders.empty()))
                .collectList()
                .block();

        assertThat(events).isNotNull();
        assertThat(events).extracting(com.huawei.it.ex.one.domain.chat.ChatEvent::type)
                .containsExactly(
                        "runtime.metadata",
                        "runtime.progress",
                        "runtime.agent",
                        "runtime.thinking",
                        "runtime.tool",
                        "runtime.reference",
                        "runtime.card",
                        "runtime.event",
                        "message.delta",
                        "message.snapshot",
                        "runtime.metadata",
                        "message.completed");
    }

    @Test
    void sensitiveInformationRelayKeepsQuestionnaireControlCard() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"relay-start\",\"content\":\"starting\"}",
                "{\"type\":\"approval-request\",\"approval_id\":\"approval-1\","
                        + "\"operation_type\":\"questionnaire\","
                        + "\"questions\":[{\"question\":\"请选择方向\"}]}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(answerOnlyRequest()))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("runtime.card");
                    assertThat(event.payload())
                            .containsEntry("sourceType", "approval-request")
                            .containsEntry("operation_type", "questionnaire");
                })
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void sensitiveQuestionnaireContinuationKeepsInheritedAnswerStreamOnly() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"relay-start\",\"content\":\"continue\"}",
                "{\"type\":\"thinking-content-update\",\"content\":\"thinking\"}",
                "{\"type\":\"agent\",\"content\":\"续接回答\",\"is_streaming\":true}",
                "{\"type\":\"session-state\",\"state\":\"completed\","
                        + "\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        List<com.huawei.it.ex.one.domain.chat.ChatEvent> events = adapter
                .continueWithUserResponse(answerOnlyInteractionRequest())
                .collectList()
                .block();

        assertThat(events).isNotNull();
        assertThat(events).extracting(com.huawei.it.ex.one.domain.chat.ChatEvent::type)
                .containsExactly(
                        "runtime.metadata",
                        "message.delta",
                        "runtime.metadata",
                        "message.completed");
        assertThat(events.get(1).payload()).containsEntry("delta", "续接回答");
    }

    @Test
    void terminalTextDoesNotCompleteBeforeTerminalSessionState() {
        Locale previousLocale = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                    "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                    "{\"type\":\"relay-start\",\"content\":\"processing\",\"session_id\":\"relay-session-1\"}",
                    "STREAM-COMPLETE",
                    "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
            ));
            RelayWebSocketRuntimeAdapter adapter = adapter(client);

            StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                    .assertNext(this::assertSessionReadyMetadata)
                    .assertNext(event -> assertThat(event.type()).isEqualTo("runtime.progress"))
                    .assertNext(event -> assertThat(event.type()).isEqualTo("runtime.metadata"))
                    .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                    .verifyComplete();
        } finally {
            Locale.setDefault(previousLocale);
        }
    }

    @Test
    void idleAfterResponseStartRemainsVisibleAndCompletedEndsTurn() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"relay-start\",\"content\":\"initializing\"}",
                "{\"type\":\"relay-progress\",\"content\":\"loading modes\"}",
                "{\"type\":\"project_home\",\"project_home\":\"/tmp/relay\"}",
                "{\"type\":\"available-modes\",\"modes\":[]}",
                "{\"type\":\"relay-end\",\"content\":\"ready\"}",
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"agent\",\"content\":\"你好\",\"is_streaming\":true,\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"idle\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeSessionMode.NEW, "run1", "hello", Map.of(),
                        RuntimeForwardHeaders.empty(), new TraceContext(" relay-trace-1 "))))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("message.delta");
                    assertThat(event.payload())
                            .containsEntry("delta", "你好")
                            .containsEntry("runtimeSessionId", "relay-session-1");
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("runtime.metadata");
                    assertThat(event.payload()).containsEntry("state", "idle");
                })
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("runtime.metadata");
                    assertThat(event.payload()).containsEntry("state", "completed");
                })
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();

        assertThat(client.uri()).hasToString("ws://relay.test/ws/run1");
        assertThat(client.sent()).hasSize(2);
        JsonNode config = objectMapper.readTree(client.sent().get(0));
        JsonNode userMessage = objectMapper.readTree(client.sent().get(1));
        assertThat(config.path("type").asText()).isEqualTo("config");
        assertThat(config.path("config").path("sessionMode").asText()).isEqualTo("new");
        assertThat(config.path("config").path("supports_incremental_recovery"))
                .isEqualTo(objectMapper.valueToTree(true));
        assertThat(config.path("config").path("sessionId").asText()).isEqualTo("session1");
        assertThat(config.path("config").path("uid").asText()).isEqualTo("user1");
        assertThat(config.path("config").path("appMode").asText()).isEqualTo("delegate");
        assertThat(config.path("config").has("roleName")).isFalse();
        assertThat(config.path("config").path("traceId").asText()).isEqualTo("relay-trace-1");
        assertThat(userMessage.path("type").asText()).isEqualTo("user-message");
        assertThat(userMessage.path("content").asText()).isEqualTo("hello");
        assertThat(userMessage.path("traceId").asText()).isEqualTo("relay-trace-1");
        assertThat(userMessage.path("metadata").path("userAccount").asText()).isEqualTo("account1");
        assertThat(userMessage.path("metadata").path("globalUserId").asLong()).isEqualTo(1001L);
        assertThat(userMessage.has("messages")).isFalse();
    }

    @Test
    void enabledShortTermMemoryAddsMessagesToNormalUserMessage() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"agent\",\"content\":\"你好\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);
        MemoryContext memory = new MemoryContext(
                List.of(),
                List.of(),
                null,
                true,
                List.of(
                        new ConversationMemoryMessage("user", "历史问题", "skill-history"),
                        new ConversationMemoryMessage("assistant", "历史回答", "skill-history")));

        StepVerifier.create(adapter.query(requestWithMemory(memory)))
                .expectNextCount(4)
                .verifyComplete();

        JsonNode userMessage = objectMapper.readTree(client.sent().get(1));
        assertThat(userMessage.path("messages").isArray()).isTrue();
        assertThat(userMessage.path("messages").get(0).path("role").asText()).isEqualTo("user");
        assertThat(userMessage.path("messages").get(0).path("content").asText()).isEqualTo("历史问题");
        assertThat(userMessage.path("messages").get(0).path("skillId").asText()).isEqualTo("skill-history");
        assertThat(userMessage.path("messages").get(1).path("role").asText()).isEqualTo("assistant");
        assertThat(userMessage.path("messages").get(1).path("content").asText()).isEqualTo("历史回答");
        assertThat(userMessage.path("messages").get(1).path("skillId").asText()).isEqualTo("skill-history");
    }

    @Test
    void domainExpertNewUsesSystemReadyAndWaitsForTerminalSessionState() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"system\",\"content\":\"Ready to chat with expert\"}",
                "{\"type\":\"agent-call\",\"is_start\":true}",
                "{\"type\":\"generate-response\",\"content\":\"专家回答\",\"is_final\":true}",
                "{\"type\":\"agent-call\",\"is_start\":false}",
                "{\"type\":\"expert_rejection\",\"reason\":\"示例拒答\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"expert-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);
        MemoryContext memory = new MemoryContext(
                List.of(), List.of(), null, true,
                List.of(new ConversationMemoryMessage("user", "历史问题", "expert-history")));

        StepVerifier.create(adapter.query(expertRequest(null, RuntimeSessionMode.NEW, memory)))
                .assertNext(event -> assertThat(event.type()).isEqualTo("runtime.agent"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.snapshot"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("runtime.agent"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("runtime.card"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("runtime.metadata"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();

        assertThat(client.headers().getFirst(HttpHeaders.COOKIE)).isEqualTo("sid=expert");
        JsonNode config = objectMapper.readTree(client.sent().get(0));
        JsonNode expert = objectMapper.readTree(client.sent().get(1));
        assertThat(config.path("config").path("sessionMode").asText()).isEqualTo("new");
        assertThat(config.path("config").path("sessionId").asText()).isEqualTo("session1");
        assertThat(config.path("config").path("supports_incremental_recovery"))
                .isEqualTo(objectMapper.valueToTree(true));
        assertThat(config.path("config").path("appMode").asText()).isEqualTo("domain_expert");
        assertThat(config.path("config").path("roleName").asText()).isEqualTo("system-awareness");
        assertThat(expert.path("type").asText()).isEqualTo("chat_expert");
        assertThat(expert.path("roleName").asText())
                .isEqualTo(config.path("config").path("roleName").asText());
        assertThat(expert.has("role_name")).isFalse();
        assertThat(expert.path("content").asText()).isEqualTo("专家问题");
        assertThat(expert.path("messages").get(0).path("content").asText()).isEqualTo("历史问题");
        assertThat(expert.path("messages").get(0).path("skillId").asText()).isEqualTo("expert-history");
        assertThat(expert.path("traceId").asText()).isEqualTo("expert-trace");
        assertThat(expert.path("metadata").path("clientTraceId").asText()).isEqualTo("client-expert");
    }

    @Test
    void domainExpertResumeKeepsRoleAndRuntimeSession() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"expert-session-1\",\"session_mode\":\"resume\"}",
                "{\"type\":\"agent-call\",\"is_start\":false}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"expert-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(expertRequest(
                        "expert-session-1", RuntimeSessionMode.RESUME, MemoryContext.empty())))
                .expectNextCount(4)
                .verifyComplete();

        JsonNode config = objectMapper.readTree(client.sent().get(0));
        JsonNode expert = objectMapper.readTree(client.sent().get(1));
        assertThat(config.path("config").path("sessionMode").asText()).isEqualTo("resume");
        assertThat(config.path("config").path("supports_incremental_recovery"))
                .isEqualTo(objectMapper.valueToTree(true));
        assertThat(config.path("config").path("sessionId").asText()).isEqualTo("expert-session-1");
        assertThat(config.path("config").path("appMode").asText()).isEqualTo("domain_expert");
        assertThat(config.path("config").path("roleName").asText()).isEqualTo("system-awareness");
        assertThat(expert.path("roleName").asText())
                .isEqualTo(config.path("config").path("roleName").asText());
        assertThat(expert.has("role_name")).isFalse();
    }

    @Test
    void missingTraceContextOmitsTraceIdFromRelayFrames() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"agent\",\"content\":\"你好\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .expectNextCount(4)
                .verifyComplete();

        JsonNode config = objectMapper.readTree(client.sent().get(0));
        JsonNode userMessage = objectMapper.readTree(client.sent().get(1));
        assertThat(config.path("config").has("traceId")).isFalse();
        assertThat(userMessage.has("traceId")).isFalse();
    }

    @Test
    void userMessageIncludesSanitizedMetadataWhenPresent() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"agent\",\"content\":\"你好\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);
        Map<String, Object> metadata = Map.of(
                "clientTraceId", "trace-1",
                "traceId", "spoofed-trace",
                "source", "web",
                "userAccount", "spoofed",
                "globalUserId", "spoofed"
        );

        StepVerifier.create(adapter.query(request(null, RuntimeSessionMode.NEW, "run1", "hello",
                        metadata, RuntimeForwardHeaders.empty(), new TraceContext("system-trace-1"))))
                .expectNextCount(4)
                .verifyComplete();

        JsonNode userMessage = objectMapper.readTree(client.sent().get(1));
        assertThat(userMessage.path("type").asText()).isEqualTo("user-message");
        assertThat(userMessage.path("traceId").asText()).isEqualTo("system-trace-1");
        assertThat(userMessage.path("metadata").path("clientTraceId").asText()).isEqualTo("trace-1");
        assertThat(userMessage.path("metadata").has("traceId")).isFalse();
        assertThat(userMessage.path("metadata").path("source").asText()).isEqualTo("web");
        assertThat(userMessage.path("metadata").path("userAccount").asText()).isEqualTo("account1");
        assertThat(userMessage.path("metadata").path("globalUserId").asLong()).isEqualTo(1001L);
    }

    @Test
    void userMessageMetadataFiltersSensitiveKeysRecursively() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"agent\",\"content\":\"你好\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);
        Map<String, Object> metadata = Map.of(
                "clientTraceId", "trace-1",
                "token", "bad",
                "nested", Map.of(
                        "authorization", "bad",
                        "safe", "ok"
                ),
                "items", List.of(Map.of(
                        "secret", "bad",
                        "name", "visible"
                ))
        );

        StepVerifier.create(adapter.query(request(null, RuntimeSessionMode.NEW, "run1", "hello",
                        metadata, RuntimeForwardHeaders.empty())))
                .expectNextCount(4)
                .verifyComplete();

        JsonNode userMessage = objectMapper.readTree(client.sent().get(1));
        JsonNode forwardedMetadata = userMessage.path("metadata");
        assertThat(forwardedMetadata.path("clientTraceId").asText()).isEqualTo("trace-1");
        assertThat(forwardedMetadata.has("token")).isFalse();
        assertThat(forwardedMetadata.path("nested").has("authorization")).isFalse();
        assertThat(forwardedMetadata.path("nested").path("safe").asText()).isEqualTo("ok");
        assertThat(forwardedMetadata.path("items").get(0).has("secret")).isFalse();
        assertThat(forwardedMetadata.path("items").get(0).path("name").asText()).isEqualTo("visible");
        assertThat(forwardedMetadata.path("userAccount").asText()).isEqualTo("account1");
        assertThat(forwardedMetadata.path("globalUserId").asLong()).isEqualTo(1001L);
    }

    @Test
    void userMessageKeepsIdentityMetadataWhenAllClientFieldsAreSensitive() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"agent\",\"content\":\"你好\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeSessionMode.NEW, "run1", "hello",
                        Map.of("token", "bad", "authorization", "bad"),
                        RuntimeForwardHeaders.empty())))
                .expectNextCount(4)
                .verifyComplete();

        JsonNode userMessage = objectMapper.readTree(client.sent().get(1));
        JsonNode forwardedMetadata = userMessage.path("metadata");
        assertThat(forwardedMetadata.has("token")).isFalse();
        assertThat(forwardedMetadata.has("authorization")).isFalse();
        assertThat(forwardedMetadata.path("userAccount").asText()).isEqualTo("account1");
        assertThat(forwardedMetadata.path("globalUserId").asLong()).isEqualTo(1001L);
    }

    @Test
    void existingRuntimeSessionUsesResumeModeAndForwardsCookieWhenAllowed() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-old\",\"session_mode\":\"resume\"}",
                "{\"type\":\"agent\",\"content\":\"继续\",\"session_id\":\"relay-session-old\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-old\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request("relay-session-old",
                        RuntimeForwardHeaders.fromCookieHeader("sid=abc", 8192))))
                .assertNext(event -> assertThat(event.payload())
                        .containsEntry("sourceType", "session-ready")
                        .containsEntry("session_id", "relay-session-old")
                        .containsEntry("session_mode", "resume")
                        .containsEntry("runtimeSessionId", "relay-session-old"))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "继续"))
                .expectNextCount(2)
                .verifyComplete();

        JsonNode config = objectMapper.readTree(client.sent().get(0));
        assertThat(config.path("config").path("sessionMode").asText()).isEqualTo("resume");
        assertThat(config.path("config").path("sessionId").asText()).isEqualTo("relay-session-old");
        assertThat(config.path("config").path("supports_incremental_recovery"))
                .isEqualTo(objectMapper.valueToTree(true));
        assertThat(client.headers().getFirst(HttpHeaders.COOKIE)).isEqualTo("sid=abc");
    }

    @Test
    void sessionReadyCompletesConfigHandshakeAndPublishesRuntimeSessionMetadata() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"system\",\"content\":\"Connected\"}",
                "{\"type\":\"session-id\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"agent\",\"content\":\"回答\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("message.delta");
                    assertThat(event.payload()).containsEntry("delta", "回答");
                })
                .expectNextCount(2)
                .verifyComplete();

        assertThat(client.sent()).hasSize(2);
        assertThat(client.sent().get(1)).contains("\"type\":\"user-message\"");
    }

    @Test
    void configSuccessResponseDoesNotCompleteHandshake() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"config\",\"ready\":true,\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(RelayRuntimeProtocolException.class)
                        .hasMessageContaining("closed before config handshake completed"))
                .verify();

        assertThat(client.sent()).hasSize(1);
        assertThat(client.sent().getFirst()).contains("\"type\":\"config\"");
    }

    @Test
    void lateConfigFrameAfterUserMessageIsIgnored() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"agent\",\"content\":\"A\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"config\",\"status\":\"success\"}",
                "{\"type\":\"agent\",\"content\":\"B\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "A"))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "B"))
                .expectNextCount(2)
                .verifyComplete();
    }

    @Test
    void sessionStateBeforeRelayStartAfterUserMessageIsIgnored() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"session-state\",\"state\":\"agent_thinking\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"relay-start\",\"content\":\"processing\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"agent\",\"content\":\"A\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("runtime.progress");
                    assertThat(event.payload())
                            .containsEntry("sourceType", "relay-start")
                            .containsEntry("content", "processing");
                })
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "A"))
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("runtime.metadata");
                    assertThat(event.payload()).containsEntry("state", "completed");
                })
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void idleBeforeResponseIsIgnoredAndCompletedEndsTurnWithoutRelayStart() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"session-state\",\"state\":\"idle\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"relay-start\",\"content\":\"processing\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"agent\",\"content\":\"A\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("runtime.metadata");
                    assertThat(event.payload()).containsEntry("state", "completed");
                })
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void businessFrameStartsResponseWhenRelayStartIsMissingAndWaitingUserInputTerminates() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"session-state\",\"state\":\"agent_thinking\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"agent\",\"content\":\"A\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"waiting_user_input\",\"detail\":\"Waiting\","
                        + "\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "A"))
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("runtime.metadata");
                    assertThat(event.payload())
                            .containsEntry("state", "waiting_user_input")
                            .containsEntry("detail", "Waiting");
                })
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void waitingUserInputCanStartAndTerminateResponse() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"session-state\",\"state\":\"waiting_user_input\",\"detail\":\"Waiting\","
                        + "\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("runtime.metadata");
                    assertThat(event.payload())
                            .containsEntry("state", "waiting_user_input")
                            .containsEntry("detail", "Waiting");
                })
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void questionnaireApprovalRequestTerminatesCurrentUserTurnWithoutSessionState() {
        ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient();
        RelayWebSocketRuntimeAdapter adapter = adapter((WebSocketClient) client, Duration.ofSeconds(10));

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .then(() -> client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"))
                .assertNext(this::assertSessionReadyMetadata)
                .then(() -> client.emit("{\"type\":\"approval-request\","
                        + "\"approval_id\":\"approval-1\","
                        + "\"operation_type\":\"questionnaire\","
                        + "\"message\":\"Please answer the following questions\","
                        + "\"questions\":[{\"question\":\"请选择方向\",\"options\":[{\"label\":\"工具与扩展类\"}]}],"
                        + "\"session_id\":\"relay-session-1\"}"))
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("runtime.card");
                    assertThat(event.payload())
                            .containsEntry("sourceType", "approval-request")
                            .containsEntry("operation_type", "questionnaire")
                            .containsEntry("approval_id", "approval-1");
                })
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void nonQuestionnaireApprovalRequestDoesNotTerminateCurrentUserTurn() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"approval-request\","
                        + "\"approval_id\":\"approval-1\","
                        + "\"operation_type\":\"approval\","
                        + "\"message\":\"Please approve\","
                        + "\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("runtime.card");
                    assertThat(event.payload())
                            .containsEntry("sourceType", "approval-request")
                            .containsEntry("operation_type", "approval");
                })
                .assertNext(event -> assertThat(event.payload()).containsEntry("state", "completed"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void pausedCanStartAndTerminateResponse() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"session-state\",\"state\":\"paused\",\"detail\":\"Interrupted\","
                        + "\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("runtime.metadata");
                    assertThat(event.payload())
                            .containsEntry("state", "paused")
                            .containsEntry("detail", "Interrupted");
                })
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void generateResponseAfterDeltaBecomesSnapshotBeforeTerminalState() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"relay-start\",\"content\":\"processing\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"agent\",\"content\":\"草稿\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"generate-response\",\"content\":\"完整总结\",\"is_final\":true,"
                        + "\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"agent-call\",\"is_start\":false,\"agent_name\":\"delegate\","
                        + "\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> assertThat(event.type()).isEqualTo("runtime.progress"))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "草稿"))
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("message.snapshot");
                    assertThat(event.payload())
                            .containsEntry("content", "完整总结")
                            .containsEntry("sourceType", "generate-response");
                })
                .assertNext(event -> assertThat(event.type()).isEqualTo("runtime.agent"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("runtime.metadata"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void agentFrameThenWebSocketCloseWithoutTerminalFailsProtocol() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"agent\",\"content\":\"answer\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "answer"))
                .expectErrorSatisfies(this::assertClosedBeforeTerminal)
                .verify();
    }

    @Test
    void idleAfterResponseThenWebSocketCloseFailsProtocol() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"agent\",\"content\":\"answer\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"idle\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "answer"))
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("runtime.metadata");
                    assertThat(event.payload()).containsEntry("state", "idle");
                })
                .expectErrorSatisfies(this::assertClosedBeforeTerminal)
                .verify();
    }

    @Test
    void generateResponseThenWebSocketCloseWithoutTerminalFailsProtocol() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"generate-response\",\"content\":\"final answer\",\"is_final\":true,"
                        + "\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("message.snapshot");
                    assertThat(event.payload()).containsEntry("content", "final answer");
                })
                .expectErrorSatisfies(this::assertClosedBeforeTerminal)
                .verify();
    }

    @Test
    void configHandshakeTimeoutFailsBeforeSendingUserMessage() {
        FakeWebSocketClient client = new FakeWebSocketClient(Flux.never());
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofMillis(5));

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(RelayRuntimeProtocolException.class)
                        .hasMessageContaining("RELAY_WS_CONFIG_TIMEOUT"))
                .verify();

        assertThat(client.sent()).hasSize(1);
        assertThat(client.sent().getFirst()).contains("\"type\":\"config\"");
    }

    @Test
    void openingHandshakeTimeoutCancelsPendingQueryUpgrade() {
        NeverOpeningWebSocketClient client = new NeverOpeningWebSocketClient();
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofMillis(5));

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(RelayRuntimeProtocolException.class)
                        .hasMessageContaining("RELAY_WS_CONFIG_TIMEOUT")
                        .hasMessageContaining("stage=opening-handshake"))
                .verify(Duration.ofSeconds(1));

        assertThat(client.executeCount()).isEqualTo(1);
        assertThat(client.cancelled()).isTrue();
    }

    @Test
    void openingHandshakeGuardStopsAfterUpgradeCompletes() {
        FakeWebSocketClient client = new FakeWebSocketClient(Flux.concat(
                Mono.just("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"),
                Flux.never()));
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofMillis(5));

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .assertNext(this::assertSessionReadyMetadata)
                .thenAwait(Duration.ofMillis(25))
                .thenCancel()
                .verify(Duration.ofSeconds(1));

        assertThat(client.sent()).hasSizeGreaterThanOrEqualTo(2);
        assertThat(client.sent().get(1)).contains("\"type\":\"user-message\"");
    }

    @Test
    void userMessageStageKeepsWaitingAcrossIdleGapAndSendsHeartbeat() {
        ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient();
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofSeconds(10), Duration.ofSeconds(5),
                Duration.ofSeconds(1), Duration.ofMillis(10), Duration.ofMillis(5));

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .then(() -> client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"))
                .assertNext(this::assertSessionReadyMetadata)
                .thenAwait(Duration.ofMillis(35))
                .then(() -> client.emit("{\"type\":\"agent\",\"content\":\"慢任务完成\",\"session_id\":\"relay-session-1\"}"))
                .then(() -> client.emit("{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "慢任务完成"))
                .expectNextCount(2)
                .verifyComplete();

        assertThat(client.sent()).contains("{\"type\":\"heartbeat\"}");
    }

    @Test
    void heartbeatResponseIsNotPublishedAsChatEvent() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\",\"session_mode\":\"new\"}",
                "{\"type\":\"relay-start\",\"content\":\"processing\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"heartbeat-response\",\"state\":\"agent_thinking\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"agent\",\"content\":\"A\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> {
                    assertThat(event.type()).isEqualTo("runtime.progress");
                    assertThat(event.payload()).containsEntry("sourceType", "relay-start");
                })
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "A"))
                .assertNext(event -> assertThat(event.payload()).containsEntry("state", "completed"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void heartbeatResponseRefreshesLivenessWithoutPublishingChatEvent() {
        ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient();
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofSeconds(10), Duration.ofSeconds(5),
                Duration.ofSeconds(5), Duration.ofMillis(20), Duration.ofSeconds(5), Duration.ofSeconds(1));

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .then(() -> client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"))
                .assertNext(this::assertSessionReadyMetadata)
                .thenAwait(Duration.ofMillis(600))
                .then(() -> client.emit("{\"type\":\"heartbeat-response\",\"state\":\"agent_thinking\","
                        + "\"detail\":\"Root Agent is processing your request\",\"session_id\":\"relay-session-1\"}"))
                .thenAwait(Duration.ofMillis(600))
                .then(() -> client.emit("{\"type\":\"agent\",\"content\":\"A\",\"session_id\":\"relay-session-1\"}"))
                .then(() -> client.emit("{\"type\":\"session-state\",\"state\":\"completed\","
                        + "\"session_id\":\"relay-session-1\"}"))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "A"))
                .assertNext(event -> assertThat(event.payload()).containsEntry("state", "completed"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void businessFrameRefreshesLivenessWithoutHeartbeatResponse() {
        ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient();
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofSeconds(10), Duration.ofSeconds(5),
                Duration.ofSeconds(1), Duration.ofMillis(20), Duration.ofSeconds(5), Duration.ofMillis(100));

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .then(() -> client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"))
                .assertNext(this::assertSessionReadyMetadata)
                .thenAwait(Duration.ofMillis(70))
                .then(() -> client.emit("{\"type\":\"relay-start\",\"content\":\"processing\","
                        + "\"session_id\":\"relay-session-1\"}"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("runtime.progress"))
                .thenAwait(Duration.ofMillis(70))
                .then(() -> client.emit("{\"type\":\"agent\",\"content\":\"A\",\"session_id\":\"relay-session-1\"}"))
                .then(() -> client.emit("{\"type\":\"session-state\",\"state\":\"completed\","
                        + "\"session_id\":\"relay-session-1\"}"))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "A"))
                .assertNext(event -> assertThat(event.payload()).containsEntry("state", "completed"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void heartbeatResponseTimeoutFailsRunAndInterruptsRelay() {
        ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient();
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofSeconds(10), Duration.ofSeconds(5),
                Duration.ofSeconds(1), Duration.ofMillis(10), Duration.ofSeconds(5), Duration.ofMillis(50));

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .then(() -> client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"))
                .assertNext(this::assertSessionReadyMetadata)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(RelayRuntimeProtocolException.class)
                        .hasMessageContaining("RELAY_WS_HEARTBEAT_RESPONSE_TIMEOUT"))
                .verify();

        assertThat(client.sent()).contains("{\"type\":\"stop_all_agents\"}");
    }

    @Test
    void nonPositiveHeartbeatResponseTimeoutDisablesLivenessTimeout() {
        ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient();
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofSeconds(10), Duration.ofSeconds(5),
                Duration.ofMillis(250), Duration.ofMillis(10), Duration.ofSeconds(5), Duration.ZERO);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .then(() -> client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"))
                .assertNext(this::assertSessionReadyMetadata)
                .thenAwait(Duration.ofMillis(80))
                .then(() -> client.emit("{\"type\":\"agent\",\"content\":\"A\",\"session_id\":\"relay-session-1\"}"))
                .then(() -> client.emit("{\"type\":\"session-state\",\"state\":\"completed\","
                        + "\"session_id\":\"relay-session-1\"}"))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "A"))
                .expectNextCount(2)
                .verifyComplete();
    }

    @Test
    void maxRunDurationFailsRunAndBestEffortInterruptsRelay() {
        ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient();
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofSeconds(10), Duration.ofSeconds(5),
                Duration.ofMillis(10), Duration.ofSeconds(1));

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .then(() -> client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"))
                .assertNext(this::assertSessionReadyMetadata)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(RelayRuntimeProtocolException.class)
                        .hasMessageContaining("RELAY_WS_MAX_RUN_DURATION_EXCEEDED"))
                .verify();

        assertThat(client.sent()).contains("{\"type\":\"stop_all_agents\"}");
    }

    @Test
    void configStageErrorFailsBeforeSendingUserMessage() {
        assertConfigHandshakeFails(
                "{\"type\":\"error\",\"message\":\"Initialization failed\"}",
                "error: Initialization failed");
    }

    @Test
    void configStageClearSessionFailsBeforeSendingUserMessage() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"clear-session\",\"reason\":\"session_not_found\","
                        + "\"message\":\"Session not found\"}"));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(RelayRuntimeSessionUnavailableException.class)
                        .hasMessageContaining("clear-session: Session not found"))
                .verify();

        assertThat(client.sent()).hasSize(1);
        assertThat(client.sent().getFirst()).contains("\"type\":\"config\"");
    }

    @Test
    void configStageSessionMismatchFailsBeforeSendingUserMessage() {
        assertConfigHandshakeFails(
                "{\"type\":\"session-mismatch\",\"expected\":\"/a\",\"got\":\"/b\"}",
                "session-mismatch");
    }

    @Test
    void shortConnectionReconnectsAndSendsConfigForEachRun() throws Exception {
        ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient();
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofSeconds(10));

        StepVerifier.create(adapter.query(request("relay-session-1", RuntimeSessionMode.NEW, "run1")))
                .then(() -> client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"))
                .then(() -> client.emit("{\"type\":\"agent\",\"content\":\"A\",\"session_id\":\"relay-session-1\"}"))
                .then(() -> client.emit("{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "A"))
                .expectNextCount(2)
                .verifyComplete();

        StepVerifier.create(adapter.query(request("relay-session-1", RuntimeSessionMode.RESUME, "run2")))
                .then(() -> client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"))
                .then(() -> client.emit("{\"type\":\"agent\",\"content\":\"B\",\"session_id\":\"relay-session-1\"}"))
                .then(() -> client.emit("{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "B"))
                .expectNextCount(2)
                .verifyComplete();

        assertThat(client.executeCount()).isEqualTo(2);
        assertThat(client.sent()).hasSize(4);
        assertThat(client.sent().get(0)).contains("\"type\":\"config\"");
        assertThat(client.sent().get(1)).contains("\"type\":\"user-message\"").contains("hello-run1");
        assertThat(client.sent().get(2)).contains("\"type\":\"config\"").contains("\"sessionMode\":\"resume\"");
        assertThat(client.sent().get(3)).contains("\"type\":\"user-message\"").contains("hello-run2");
        JsonNode firstConfig = objectMapper.readTree(client.sent().get(0));
        JsonNode secondConfig = objectMapper.readTree(client.sent().get(2));
        assertThat(firstConfig.path("config").path("sessionId").asText()).isEqualTo("session1");
        assertThat(secondConfig.path("config").path("sessionId").asText()).isEqualTo("relay-session-1");
    }

    @Test
    void cancelledQueryDoesNotShareHandshakeStateWithNextSubscription() {
        ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient();
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofSeconds(10));
        Flux<ChatEvent> query = adapter.query(request("relay-session-1", RuntimeSessionMode.RESUME, "run1"));

        StepVerifier.create(query)
                .then(() -> client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"))
                .then(() -> client.emit("{\"type\":\"agent\",\"content\":\"first\",\"session_id\":\"relay-session-1\"}"))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "first"))
                .thenCancel()
                .verify();
        ReusableFakeWebSocketSession cancelledSession = client.session;
        assertThat(cancelledSession.inbound.currentSubscriberCount()).isZero();

        StepVerifier.create(query)
                .then(() -> client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"))
                .then(() -> client.emit("{\"type\":\"agent\",\"content\":\"next\",\"session_id\":\"relay-session-1\"}"))
                .then(() -> client.emit("{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "next"))
                .expectNextCount(2)
                .verifyComplete();
        assertThat(client.executeCount()).isEqualTo(2);
        assertThat(client.sent().stream().filter(frame -> frame.contains("\"type\":\"user-message\"")))
                .hasSize(2);
        assertThat(client.session.inbound.currentSubscriberCount()).isZero();
    }

    @Test
    void cancelledTemporaryStopDoesNotShareAcknowledgementStateWithNextSubscription() {
        ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient();
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofSeconds(10));
        Mono<Void> stop = adapter.cancel(cancelRequest("run1", "relay-session-1", TraceContext.empty()));

        StepVerifier.create(stop).thenCancel().verify();
        assertThat(client.session.inbound.currentSubscriberCount()).isZero();
        StepVerifier.create(stop)
                .then(() -> client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"))
                .then(() -> client.emit("{\"type\":\"session-state\",\"state\":\"paused\",\"session_id\":\"relay-session-1\"}"))
                .verifyComplete();
        assertThat(client.executeCount()).isEqualTo(2);
        assertThat(client.sent().stream().filter(frame -> frame.equals("{\"type\":\"stop_all_agents\"}")))
                .hasSize(1);
        assertThat(client.session.inbound.currentSubscriberCount()).isZero();
    }

    @Test
    void interactionContinuationSendsApprovalResponseFrame() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"relay-start\",\"content\":\"continue\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"agent\",\"content\":\"已收到澄清\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.continueWithUserResponse(interactionRequest()))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> assertThat(event.type()).isEqualTo("runtime.progress"))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "已收到澄清"))
                .expectNextCount(2)
                .verifyComplete();

        assertThat(client.sent()).hasSize(2);
        JsonNode config = objectMapper.readTree(client.sent().getFirst());
        JsonNode response = objectMapper.readTree(client.sent().get(1));
        assertThat(config.path("config").path("sessionMode").asText()).isEqualTo("resume");
        assertThat(config.path("config").path("supports_incremental_recovery"))
                .isEqualTo(objectMapper.valueToTree(true));
        assertThat(config.path("config").path("sessionId").asText()).isEqualTo("relay-session-1");
        assertThat(config.path("config").path("traceId").asText()).isEqualTo("interaction-trace-1");
        assertThat(config.path("config").has("roleName")).isFalse();
        assertThat(response.path("type").asText()).isEqualTo("approval-response");
        assertThat(response.has("traceId")).isFalse();
        assertThat(response.path("request_id").asText()).isEqualTo("approval-1");
        assertThat(response.path("approved").asBoolean()).isTrue();
        assertThat(response.path("scope").asText()).isEqualTo("once");
        assertThat(response.path("questionnaire_answers").path("label")
                .path("您对哪类 Sub-Agent 最感兴趣？").asText())
                .isEqualTo("用户自定义答案");
        assertThat(response.path("questionnaire_answers").path("label")
                .path("请选择部署环境").size())
                .isEqualTo(2);
        assertThat(response.path("questionnaire_answers").has("ignore")).isTrue();
        assertThat(response.path("questionnaire_answers").path("ignore").asBoolean()).isFalse();
        assertThat(response.has("approval_id")).isFalse();
        assertThat(response.path("metadata")).isEqualTo(objectMapper.valueToTree(
                Map.of("clientTraceId", "trace-1", "userAccount", "account1", "globalUserId", 1001)));
        assertThat(response.has("timestamp")).isFalse();
    }

    @Test
    void questionnaireMetadataUsesCurrentIdentityOnlyAndKeepsLegacyInteractionsUnchanged() throws Exception {
        Map<String, Object> forged = Map.of("userAccount", "untrusted", "globalUserId", 42);
        var scene = Map.of("docList", List.of(Map.of("docId", "D1", "token", "untrusted")));
        var submitted = new LinkedHashMap<>(forged);
        submitted.put("sceneParam", scene);
        submitted.put("traceId", "untrusted");
        var onlyScene = Map.of("docList", List.of(Map.of("docId", "D1")));
        assertThat(responseMetadata(true, submitted, null, null)).isEqualTo(objectMapper.valueToTree(
                Map.of("sceneParam", onlyScene)));
        assertThat(responseMetadata(true, forged, "current", null))
                .isEqualTo(objectMapper.valueToTree(Map.of("userAccount", "current")));
        assertThat(responseMetadata(true, forged, null, 17L))
                .isEqualTo(objectMapper.valueToTree(Map.of("globalUserId", 17)));
        assertThat(responseMetadata(true, null, "current", null))
                .isEqualTo(objectMapper.valueToTree(Map.of("userAccount", "current")));
        assertThat(responseMetadata(true, forged, " ", null)).isNull();
        assertThat(responseMetadata(false, submitted, "current", 17L)).isNull();
    }

    private JsonNode responseMetadata(boolean questionnaire, Map<String, Object> metadata, String account, Long id)
            throws Exception {
        var client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("approved", false);
        payload.put("questionnaireAnswers", Map.of("ignore", true));
        if (metadata != null) {
            payload.put("metadata", metadata);
        }
        var request = new AgentRuntimeInteractionResponseRequest("t", "u", account, id, "s", "run",
                "relay-session-1", "relay", "i", "AGENT_CLARIFICATION", "q1", payload, RuntimeForwardHeaders.empty(),
                TraceContext.empty(), Map.of(AgentRuntimeInteractionResponseRequest.ASK_USER, questionnaire),
                RuntimeInteractionDispatchState.untracked());
        StepVerifier.create(adapter(client).continueWithUserResponse(request)).expectNextCount(3).verifyComplete();
        return objectMapper.readTree(client.sent().get(1)).get("metadata");
    }

    @Test
    void domainExpertInteractionResumesProfileAndOnlySendsApprovalResponse() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"expert-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"expert-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.continueWithUserResponse(expertInteractionRequest()))
                .expectNextCount(3)
                .verifyComplete();

        JsonNode config = objectMapper.readTree(client.sent().get(0));
        JsonNode response = objectMapper.readTree(client.sent().get(1));
        assertThat(config.path("config").path("appMode").asText()).isEqualTo("domain_expert");
        assertThat(config.path("config").path("roleName").asText()).isEqualTo("system-awareness");
        assertThat(response.path("type").asText()).isEqualTo("approval-response");
        assertThat(client.sent()).noneMatch(frame -> frame.contains("chat_expert"));
    }

    @Test
    void interactionDispatchIsMarkedAfterApprovalResponseEntersOutbound() {
        RuntimeInteractionDispatchState dispatchState = RuntimeInteractionDispatchState.tracked();
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.continueWithUserResponse(interactionRequest(
                        true,
                        Map.of("label", Map.of("请选择技术方案", "方案A")),
                        dispatchState)))
                .assertNext(this::assertSessionReadyMetadata)
                .expectError(RelayRuntimeProtocolException.class)
                .verify();

        assertThat(dispatchState.responseDispatched()).isTrue();
        assertThat(client.sent()).hasSize(2);
        assertThat(client.sent().get(1)).contains("\"type\":\"approval-response\"");
    }

    @Test
    void interactionContinuationSendsQuestionnaireIgnoreFrame() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"relay-start\",\"content\":\"continue\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"agent\",\"content\":\"questionnaire ignored\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.continueWithUserResponse(interactionRequest(
                        false, Map.of("ignore", true))))
                .assertNext(this::assertSessionReadyMetadata)
                .assertNext(event -> assertThat(event.type()).isEqualTo("runtime.progress"))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "questionnaire ignored"))
                .expectNextCount(2)
                .verifyComplete();

        JsonNode response = objectMapper.readTree(client.sent().get(1));
        assertThat(response.path("request_id").asText()).isEqualTo("approval-1");
        assertThat(response.path("approved").asBoolean()).isFalse();
        assertThat(response.path("scope").asText()).isEqualTo("once");
        assertThat(response.path("questionnaire_answers").path("ignore").asBoolean()).isTrue();
        assertThat(response.path("questionnaire_answers").has("label")).isFalse();
        assertThat(response.has("approval_id")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void delegateAndExpertForwardDetailedIgnoresWithoutChangingHandshake(boolean expert) throws Exception {
        List<Map<String, String>> mixed = List.of(Map.of("question", "Q1", "reason", "USER"),
                Map.of("question", "Q2", "reason", "TIMEOUT"));
        List<Map<String, String>> user = List.of(Map.of("question", "Q2", "reason", "USER"));
        List<Map<String, String>> timeout = List.of(Map.of("question", "Q1", "reason", "TIMEOUT"),
                Map.of("question", "Q2", "reason", "TIMEOUT"));
        List<Map<String, String>> allUser = List.of(Map.of("question", "Q1", "reason", "USER"), user.getFirst());
        List<Map<String, Object>> inputs = List.of(
                Map.of("ignore", true, "ignoredQuestions", timeout),
                Map.of("ignore", true, "ignoredQuestions", allUser),
                Map.of("ignore", true, "ignoredQuestions", mixed),
                Map.of("label", Map.of("Q1", "A"), "ignoredQuestions", user),
                Map.of("ignoredQuestions", user),
                Map.of("label", Map.of(), "ignoredQuestions", user));
        List<Map<String, Object>> expected = List.of(
                Map.of("ignore", true, "ignored_questions", timeout),
                Map.of("ignore", true, "ignored_questions", allUser),
                Map.of("ignore", true, "ignored_questions", mixed),
                Map.of("label", Map.of("Q1", "A"), "ignore", false, "ignored_questions", user),
                Map.of("ignore", false, "ignored_questions", user),
                Map.of("ignore", false, "ignored_questions", user));
        for (int i = 0; i < inputs.size(); i++) {
            FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                    "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}",
                    "{\"type\":\"session-state\",\"state\":\"completed\",\"session_id\":\"relay-session-1\"}"));
            AgentRuntimeInteractionResponseRequest request = interactionRequest(i >= 3, inputs.get(i));
            if (expert) {
                request = expertInteractionRequest(request);
            }
            StepVerifier.create(adapter(client).continueWithUserResponse(request)).expectNextCount(3).verifyComplete();
            assertThat(client.sent()).hasSize(2);
            JsonNode config = objectMapper.readTree(client.sent().getFirst()).path("config");
            assertThat(config.path("sessionMode").asText()).isEqualTo("resume");
            assertThat(config.path("sessionId").asText()).isEqualTo(request.runtimeSessionId());
            assertThat(config.path("supports_incremental_recovery").asBoolean()).isTrue();
            if (expert) {
                assertThat(config.path("roleName").asText()).isEqualTo("system-awareness");
            }
            JsonNode response = objectMapper.readTree(client.sent().get(1));
            assertThat(response).isEqualTo(objectMapper.valueToTree(Map.of("type", "approval-response",
                    "request_id", "approval-1", "approved", i >= 3, "scope", "once",
                    "metadata", Map.of("clientTraceId", "trace-1", "userAccount", "account1", "globalUserId", 1001),
                    "questionnaire_answers", expected.get(i))));
        }
    }

    @Test
    void openingHandshakeTimeoutCancelsPendingInteractionUpgrade() {
        NeverOpeningWebSocketClient client = new NeverOpeningWebSocketClient();
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofMillis(5));
        RuntimeInteractionDispatchState dispatchState = RuntimeInteractionDispatchState.tracked();

        StepVerifier.create(adapter.continueWithUserResponse(interactionRequest(
                        true,
                        Map.of("label", Map.of("请选择技术方案", "方案A")),
                        dispatchState)))
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(RelayRuntimeProtocolException.class)
                        .hasMessageContaining("RELAY_WS_CONFIG_TIMEOUT")
                        .hasMessageContaining("stage=opening-handshake"))
                .verify(Duration.ofSeconds(1));

        assertThat(client.executeCount()).isEqualTo(1);
        assertThat(client.cancelled()).isTrue();
        assertThat(dispatchState.responseDispatched()).isFalse();
    }

    @Test
    void shortConnectionCancelSendsInterruptFrame() {
        ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient();
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofSeconds(10));

        StepVerifier.create(adapter.query(request("relay-session-1", RuntimeSessionMode.RESUME, "run1")))
                .then(() -> client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"))
                .thenAwait(Duration.ofMillis(20))
                .then(() -> adapter.cancel(cancelRequest("run1")).block())
                .thenCancel()
                .verify();

        assertThat(client.executeCount()).isEqualTo(1);
        assertThat(client.sent().get(0)).contains("\"type\":\"config\"");
        assertThat(client.sent()).contains("{\"type\":\"stop_all_agents\"}");
    }

    @Test
    void activeCancelWaitsForOutboundSendCompletion() {
        ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient(true);
        RelayWebSocketRuntimeAdapter adapter = adapter(
                client, Duration.ofSeconds(10), Duration.ofSeconds(1));
        Disposable query = adapter.query(request("relay-session-1", RuntimeSessionMode.RESUME, "run1"))
                .subscribe();
        try {
            client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}");

            StepVerifier.create(adapter.cancel(cancelRequest("run1")))
                    .thenAwait(Duration.ofMillis(20))
                    .then(() -> assertThat(client.sent()).contains("{\"type\":\"stop_all_agents\"}"))
                    .expectNoEvent(Duration.ofMillis(30))
                    .then(client::completeOutbound)
                    .verifyComplete();
        } finally {
            query.dispose();
        }
    }

    @Test
    void activeCancelAcceptsPausedAckBeforeOutboundSendCompletes() {
        ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient(true);
        RelayWebSocketRuntimeAdapter adapter = adapter(
                client, Duration.ofSeconds(10), Duration.ofSeconds(1));
        Disposable query = adapter.query(request("relay-session-1", RuntimeSessionMode.RESUME, "run1"))
                .subscribe();
        try {
            client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}");

            StepVerifier.create(adapter.cancel(cancelRequest("run1")))
                    .thenAwait(Duration.ofMillis(20))
                    .then(() -> client.emit(
                            "{\"type\":\"session-state\",\"state\":\"paused\","
                                    + "\"session_id\":\"relay-session-1\"}"))
                    .verifyComplete();
        } finally {
            query.dispose();
        }
    }

    @Test
    void activeCancelTimeoutStillCompletesBestEffortCancellation() {
        ReusableFakeWebSocketClient client = new ReusableFakeWebSocketClient(true);
        RelayWebSocketRuntimeAdapter adapter = adapter(
                client, Duration.ofSeconds(10), Duration.ofMillis(30));
        Disposable query = adapter.query(request("relay-session-1", RuntimeSessionMode.RESUME, "run1"))
                .subscribe();
        try {
            client.emit("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}");

            StepVerifier.create(adapter.cancel(cancelRequest("run1")))
                    .verifyComplete();
            assertThat(client.sent()).contains("{\"type\":\"stop_all_agents\"}");
        } finally {
            query.dispose();
        }
    }

    @Test
    void cancelWithoutActiveExchangeOpensTemporaryResumeConnectionAndSendsInterrupt() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"paused\",\"session_id\":\"relay-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.cancel(cancelRequest(
                        "run1", "relay-session-1", new TraceContext("stop-trace-1"))))
                .verifyComplete();

        assertThat(client.uri().toString()).isNotEqualTo("ws://relay.test/ws/run1");
        assertThat(client.uri().toString()).startsWith("ws://relay.test/ws/run1-interrupt-");
        assertThat(client.sent()).hasSize(2);
        JsonNode config = objectMapper.readTree(client.sent().get(0));
        assertThat(config.path("type").asText()).isEqualTo("config");
        assertThat(config.path("config").path("sessionMode").asText()).isEqualTo("resume");
        assertThat(config.path("config").path("sessionId").asText()).isEqualTo("relay-session-1");
        assertThat(config.path("config").path("uid").asText()).isEqualTo("user1");
        assertThat(config.path("config").path("traceId").asText()).isEqualTo("stop-trace-1");
        assertThat(config.path("config").path("supports_incremental_recovery"))
                .isEqualTo(objectMapper.valueToTree(true));
        assertThat(config.path("config").has("roleName")).isFalse();
        assertThat(client.sent().get(1)).isEqualTo("{\"type\":\"stop_all_agents\"}");
    }

    @Test
    void domainExpertTemporaryStopUsesExpertAppMode() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"expert-session-1\"}",
                "{\"type\":\"session-state\",\"state\":\"paused\",\"session_id\":\"expert-session-1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);
        var usage = mock(SkillUsageRecorder.class);
        adapter.setSkillUsageRecorder(usage);

        StepVerifier.create(adapter.cancel(expertCancelRequest()))
                .verifyComplete();
        verifyNoInteractions(usage);

        JsonNode config = objectMapper.readTree(client.sent().get(0));
        assertThat(config.path("config").path("sessionMode").asText()).isEqualTo("resume");
        assertThat(config.path("config").path("supports_incremental_recovery"))
                .isEqualTo(objectMapper.valueToTree(true));
        assertThat(config.path("config").path("appMode").asText()).isEqualTo("domain_expert");
        assertThat(config.path("config").path("roleName").asText()).isEqualTo("system-awareness");
        assertThat(client.sent().get(1)).isEqualTo("{\"type\":\"stop_all_agents\"}");
    }

    @Test
    void temporaryInterruptAckTimeoutDoesNotFailCancel() {
        FakeWebSocketClient client = new FakeWebSocketClient(Flux.concat(
                Mono.just("{\"type\":\"session-ready\",\"session_id\":\"relay-session-1\"}"),
                Flux.never()));
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofSeconds(10), Duration.ofMillis(5));

        StepVerifier.create(adapter.cancel(cancelRequest("run1")))
                .verifyComplete();

        assertThat(client.sent()).hasSize(2);
        assertThat(client.sent().getFirst()).contains("\"type\":\"config\"");
        assertThat(client.sent().get(1)).isEqualTo("{\"type\":\"stop_all_agents\"}");
    }

    @Test
    void cancelWithoutRuntimeSessionFallsBackToChatSessionId() throws Exception {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-ready\",\"session_id\":\"session1\"}",
                "{\"type\":\"session-state\",\"state\":\"paused\",\"session_id\":\"session1\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.cancel(cancelRequest("run1", null)))
                .verifyComplete();

        assertThat(client.sent()).hasSize(2);
        JsonNode config = objectMapper.readTree(client.sent().getFirst());
        assertThat(config.path("config").path("sessionMode").asText()).isEqualTo("resume");
        assertThat(config.path("config").path("sessionId").asText()).isEqualTo("session1");
        assertThat(client.sent().get(1)).isEqualTo("{\"type\":\"stop_all_agents\"}");
    }

    @Test
    void temporaryInterruptConfigFailureDoesNotSendInterrupt() {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(
                "{\"type\":\"session-mismatch\",\"message\":\"bad session\"}"
        ));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.cancel(cancelRequest("run1")))
                .verifyComplete();

        assertThat(client.sent()).hasSize(1);
        assertThat(client.sent().getFirst()).contains("\"type\":\"config\"");
    }

    @Test
    void temporaryInterruptConfigTimeoutDoesNotFailCancel() {
        FakeWebSocketClient client = new FakeWebSocketClient(Flux.never());
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofMillis(5));

        StepVerifier.create(adapter.cancel(cancelRequest("run1")))
                .expectComplete()
                .verify(Duration.ofSeconds(1));

        assertThat(client.sent()).hasSize(1);
        assertThat(client.sent().getFirst()).contains("\"type\":\"config\"");
    }

    @Test
    void temporaryInterruptOpeningHandshakeTimeoutCancelsPendingUpgrade() {
        NeverOpeningWebSocketClient client = new NeverOpeningWebSocketClient();
        RelayWebSocketRuntimeAdapter adapter = adapter(client, Duration.ofMillis(5));

        StepVerifier.create(adapter.cancel(cancelRequest("run1")))
                .expectComplete()
                .verify(Duration.ofSeconds(1));

        assertThat(client.executeCount()).isEqualTo(1);
        assertThat(client.cancelled()).isTrue();
    }

    private void assertConfigHandshakeFails(String configFrame, String expectedMessage) {
        FakeWebSocketClient client = new FakeWebSocketClient(List.of(configFrame));
        RelayWebSocketRuntimeAdapter adapter = adapter(client);

        StepVerifier.create(adapter.query(request(null, RuntimeForwardHeaders.empty())))
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(RelayRuntimeProtocolException.class)
                        .hasMessageContaining("Relay WebSocket config handshake failed")
                        .hasMessageContaining(expectedMessage))
                .verify();

        assertThat(client.sent()).hasSize(1);
        assertThat(client.sent().getFirst()).contains("\"type\":\"config\"");
    }

    private void assertSessionReadyMetadata(com.huawei.it.ex.one.domain.chat.ChatEvent event) {
        assertThat(event.type()).isEqualTo("runtime.metadata");
        assertThat(event.payload())
                .containsEntry("source", "relay")
                .containsEntry("sourceType", "session-ready")
                .containsEntry("session_id", "relay-session-1")
                .containsEntry("runtimeSessionId", "relay-session-1");
    }

    private void assertClosedBeforeTerminal(Throwable error) {
        assertThat(error)
                .isInstanceOf(RelayRuntimeProtocolException.class)
                .hasMessageContaining("RELAY_WS_CLOSED_BEFORE_TERMINAL");
    }

    private RelayWebSocketRuntimeAdapter adapter(FakeWebSocketClient client) {
        return adapter(client, Duration.ofSeconds(10));
    }

    private RelayWebSocketRuntimeAdapter adapter(FakeWebSocketClient client, Duration configHandshakeTimeout) {
        return adapter((WebSocketClient) client, configHandshakeTimeout);
    }

    private RelayWebSocketRuntimeAdapter adapter(WebSocketClient client, Duration configHandshakeTimeout) {
        return adapter(client, configHandshakeTimeout, Duration.ofSeconds(5));
    }

    private RelayWebSocketRuntimeAdapter adapter(WebSocketClient client, Duration configHandshakeTimeout,
                                                Duration interruptAckTimeout) {
        return adapter(client, configHandshakeTimeout, interruptAckTimeout, Duration.ofMinutes(30),
                Duration.ofSeconds(20));
    }

    private RelayWebSocketRuntimeAdapter adapter(WebSocketClient client, Duration configHandshakeTimeout,
                                                Duration interruptAckTimeout, Duration maxRunDuration,
                                                Duration heartbeatInterval) {
        return adapter(client, configHandshakeTimeout, interruptAckTimeout, maxRunDuration, heartbeatInterval,
                Duration.ofSeconds(5));
    }

    private RelayWebSocketRuntimeAdapter adapter(WebSocketClient client, Duration configHandshakeTimeout,
                                                Duration interruptAckTimeout, Duration maxRunDuration,
                                                Duration heartbeatInterval, Duration idleTimeout) {
        return adapter(client, configHandshakeTimeout, interruptAckTimeout, maxRunDuration, heartbeatInterval,
                idleTimeout, Duration.ofSeconds(90));
    }

    private RelayWebSocketRuntimeAdapter adapter(WebSocketClient client, Duration configHandshakeTimeout,
                                                Duration interruptAckTimeout, Duration maxRunDuration,
                                                Duration heartbeatInterval, Duration idleTimeout,
                                                Duration heartbeatResponseTimeout) {
        RelayAgentProperties properties = new RelayAgentProperties();
        properties.getRelay().getWebsocket().setUrl("ws://relay.test/ws");
        properties.getRelay().getWebsocket().setIdleTimeout(idleTimeout);
        properties.getRelay().getWebsocket().setConfigHandshakeTimeout(configHandshakeTimeout);
        properties.getRelay().getWebsocket().setInterruptAckTimeout(interruptAckTimeout);
        properties.getRelay().getWebsocket().setMaxRunDuration(maxRunDuration);
        properties.getRelay().getWebsocket().setHeartbeatInterval(heartbeatInterval);
        properties.getRelay().getWebsocket().setHeartbeatResponseTimeout(heartbeatResponseTimeout);
        return new RelayWebSocketRuntimeAdapter(
                objectMapper,
                properties,
                new AgentRuntimeForwardCookieProperties(),
                new RelayRuntimeResponseNormalizer(objectMapper),
                client);
    }

    private AgentRuntimeRequest request(String runtimeSessionId, RuntimeForwardHeaders forwardHeaders) {
        return request(runtimeSessionId, runtimeSessionId == null ? RuntimeSessionMode.NEW : RuntimeSessionMode.RESUME,
                "run1", "hello", forwardHeaders);
    }

    private AgentRuntimeRequest request(String runtimeSessionId, RuntimeSessionMode sessionMode, String runId) {
        return request(runtimeSessionId, sessionMode, runId, "hello-" + runId, RuntimeForwardHeaders.empty());
    }

    private AgentRuntimeRequest request(String runtimeSessionId, RuntimeSessionMode sessionMode, String runId,
                                        String message, RuntimeForwardHeaders forwardHeaders) {
        return request(runtimeSessionId, sessionMode, runId, message, Map.of(), forwardHeaders);
    }

    private AgentRuntimeRequest request(String runtimeSessionId, RuntimeSessionMode sessionMode, String runId,
                                        String message, Map<String, Object> metadata,
                                        RuntimeForwardHeaders forwardHeaders) {
        return request(runtimeSessionId, sessionMode, runId, message, metadata, forwardHeaders, TraceContext.empty());
    }

    private AgentRuntimeRequest request(String runtimeSessionId, RuntimeSessionMode sessionMode, String runId,
                                        String message, Map<String, Object> metadata,
                                        RuntimeForwardHeaders forwardHeaders, TraceContext traceContext) {
        return new AgentRuntimeRequest(
                "tenant1",
                "user1",
                "account1",
                1001L,
                "session1",
                runId,
                runtimeSessionId,
                sessionMode,
                message,
                List.of(),
                List.of(),
                MemoryContext.empty(),
                null,
                null,
                metadata,
                Map.of(),
                forwardHeaders,
                traceContext
        );
    }

    private AgentRuntimeRequest requestWithMemory(MemoryContext memory) {
        AgentRuntimeRequest request = request(null, RuntimeForwardHeaders.empty());
        return new AgentRuntimeRequest(
                request.tenantId(),
                request.userId(),
                request.userAccount(),
                request.globalUserId(),
                request.sessionId(),
                request.runId(),
                request.runtimeSessionId(),
                request.runtimeSessionMode(),
                request.message(),
                request.attachments(),
                request.documents(),
                memory,
                request.intentDecision(),
                request.routeTarget(),
                request.metadata(),
                request.bindingMetadata(),
                request.forwardHeaders(),
                request.traceContext());
    }

    private AgentRuntimeRequest answerOnlyRequest() {
        AgentRuntimeRequest request = request(null, RuntimeForwardHeaders.empty());
        return new AgentRuntimeRequest(
                request.tenantId(),
                request.userId(),
                request.userAccount(),
                request.globalUserId(),
                request.sessionId(),
                request.runId(),
                request.runtimeSessionId(),
                request.runtimeSessionMode(),
                request.message(),
                request.attachments(),
                request.documents(),
                request.memoryContext(),
                request.intentDecision(),
                RouteTarget.agentRuntimeAnswerStreamOnly(
                        "intent-agent", 1.0, "sensitive information"),
                request.metadata(),
                request.bindingMetadata(),
                request.forwardHeaders(),
                request.traceContext());
    }

    private AgentRuntimeRequest expertRequest(String runtimeSessionId,
                                              RuntimeSessionMode sessionMode,
                                              MemoryContext memory) {
        return new AgentRuntimeRequest(
                "tenant1",
                "user1",
                "account1",
                1001L,
                "session1",
                "run-expert-1",
                runtimeSessionId,
                sessionMode,
                "专家问题",
                List.of(),
                List.of(),
                memory,
                null,
                RouteTarget.agentRuntime(
                        "intent-agent", 1.0, "domain expert", RuntimeProfile.DOMAIN_EXPERT,
                        "system-awareness"),
                Map.of("clientTraceId", "client-expert"),
                RuntimeProfileMetadata.bindingMetadata(
                        RuntimeProfile.DOMAIN_EXPERT,
                        "delegate",
                        "domain_expert",
                        "system-awareness"),
                RuntimeForwardHeaders.fromCookieHeader("sid=expert", 8192),
                new TraceContext("expert-trace"));
    }

    private AgentRuntimeCancelRequest cancelRequest(String runId) {
        return cancelRequest(runId, "relay-session-1");
    }

    private AgentRuntimeCancelRequest cancelRequest(String runId, String runtimeSessionId) {
        return cancelRequest(runId, runtimeSessionId, TraceContext.empty());
    }

    private AgentRuntimeCancelRequest cancelRequest(String runId, String runtimeSessionId, TraceContext traceContext) {
        return new AgentRuntimeCancelRequest(
                "tenant1",
                "user1",
                "session1",
                runId,
                runtimeSessionId,
                "relay",
                null,
                "USER_STOP",
                Map.of(),
                RuntimeForwardHeaders.empty(),
                traceContext
        );
    }

    private AgentRuntimeCancelRequest expertCancelRequest() {
        return new AgentRuntimeCancelRequest(
                "tenant1",
                "user1",
                "session1",
                "run-expert-1",
                "expert-session-1",
                "relay",
                null,
                "USER_STOP",
                RuntimeProfileMetadata.runMetadataOverlay(
                        RuntimeProfileMetadata.bindingMetadata(
                                RuntimeProfile.DOMAIN_EXPERT,
                                "delegate",
                                "domain_expert",
                                "system-awareness"),
                        "delegate",
                        "domain_expert"),
                RuntimeForwardHeaders.empty(),
                TraceContext.empty());
    }

    private AgentRuntimeInteractionResponseRequest interactionRequest() {
        return interactionRequest(true, Map.of(
                "label", Map.of(
                        "您对哪类 Sub-Agent 最感兴趣？", "用户自定义答案",
                        "请选择部署环境", List.of("开发环境", "测试环境"))));
    }

    private AgentRuntimeInteractionResponseRequest interactionRequest(
            boolean approved,
            Map<String, Object> questionnaireAnswers) {
        return interactionRequest(approved, questionnaireAnswers, RuntimeInteractionDispatchState.untracked());
    }

    private AgentRuntimeInteractionResponseRequest interactionRequest(
            boolean approved,
            Map<String, Object> questionnaireAnswers,
            RuntimeInteractionDispatchState dispatchState) {
        return new AgentRuntimeInteractionResponseRequest(
                "tenant1",
                "user1",
                "account1",
                1001L,
                "session1",
                "run-interaction-1",
                "relay-session-1",
                "relay",
                "interaction-1",
                "CLARIFICATION",
                "approval-1",
                Map.of(
                        "approved", approved,
                        "scope", "once",
                        "questionnaireAnswers", questionnaireAnswers,
                        "metadata", Map.of("clientTraceId", "trace-1", "token", "bad")
                ),
                RuntimeForwardHeaders.empty(),
                new TraceContext("interaction-trace-1"),
                Map.of(AgentRuntimeInteractionResponseRequest.ASK_USER, true),
                dispatchState
        );
    }

    private AgentRuntimeInteractionResponseRequest expertInteractionRequest() {
        return expertInteractionRequest(interactionRequest());
    }

    private AgentRuntimeInteractionResponseRequest expertInteractionRequest(AgentRuntimeInteractionResponseRequest delegate) {
        var runtimeMetadata = new LinkedHashMap<>(RuntimeProfileMetadata.runMetadataOverlay(
                RuntimeProfileMetadata.bindingMetadata(RuntimeProfile.DOMAIN_EXPERT, "delegate",
                        "domain_expert", "system-awareness"), "delegate", "domain_expert"));
        runtimeMetadata.putAll(delegate.runtimeMetadata());
        return new AgentRuntimeInteractionResponseRequest(
                delegate.tenantId(),
                delegate.userId(),
                delegate.userAccount(),
                delegate.globalUserId(),
                delegate.sessionId(),
                delegate.runId(),
                "expert-session-1",
                delegate.provider(),
                delegate.interactionId(),
                delegate.interactionType(),
                delegate.approvalId(),
                delegate.responsePayload(),
                delegate.forwardHeaders(),
                delegate.traceContext(),
                runtimeMetadata,
                delegate.dispatchState());
    }

    private AgentRuntimeInteractionResponseRequest answerOnlyInteractionRequest() {
        AgentRuntimeInteractionResponseRequest delegate = interactionRequest();
        return new AgentRuntimeInteractionResponseRequest(
                delegate.tenantId(),
                delegate.userId(),
                delegate.userAccount(),
                delegate.globalUserId(),
                delegate.sessionId(),
                delegate.runId(),
                delegate.runtimeSessionId(),
                delegate.provider(),
                delegate.interactionId(),
                delegate.interactionType(),
                delegate.approvalId(),
                delegate.responsePayload(),
                delegate.forwardHeaders(),
                delegate.traceContext(),
                Map.of(RelayOutputModeMetadata.RUN_METADATA_KEY, true),
                delegate.dispatchState());
    }

    private static final class NeverOpeningWebSocketClient implements WebSocketClient {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private int executeCount;

        @Override
        public Mono<Void> execute(URI url, WebSocketHandler handler) {
            return execute(url, new HttpHeaders(), handler);
        }

        @Override
        public Mono<Void> execute(URI url, HttpHeaders requestHeaders, WebSocketHandler handler) {
            executeCount++;
            return Mono.<Void>never().doOnCancel(() -> cancelled.set(true));
        }

        private int executeCount() {
            return executeCount;
        }

        private boolean cancelled() {
            return cancelled.get();
        }
    }

    private static final class ReusableFakeWebSocketClient implements WebSocketClient {
        private final java.util.List<String> sent = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        private final boolean gateOutboundCompletion;
        private final Sinks.One<Void> outboundCompletion = Sinks.one();
        private ReusableFakeWebSocketSession session;
        private int executeCount;

        private ReusableFakeWebSocketClient() {
            this(false);
        }

        private ReusableFakeWebSocketClient(boolean gateOutboundCompletion) {
            this.gateOutboundCompletion = gateOutboundCompletion;
        }

        @Override
        public Mono<Void> execute(URI url, WebSocketHandler handler) {
            return execute(url, new HttpHeaders(), handler);
        }

        @Override
        public Mono<Void> execute(URI url, HttpHeaders requestHeaders, WebSocketHandler handler) {
            executeCount++;
            this.session = new ReusableFakeWebSocketSession(
                    sent,
                    gateOutboundCompletion ? outboundCompletion.asMono() : Mono.empty());
            return handler.handle(session);
        }

        private void emit(String frame) {
            if (session == null) {
                throw new IllegalStateException("WebSocket session has not been opened");
            }
            session.emit(frame);
        }

        private List<String> sent() {
            return sent;
        }

        private int executeCount() {
            return executeCount;
        }

        private void completeOutbound() {
            outboundCompletion.tryEmitEmpty();
        }
    }

    private static final class ReusableFakeWebSocketSession implements WebSocketSession {
        private final DataBufferFactory bufferFactory = new DefaultDataBufferFactory();
        private final Sinks.Many<String> inbound = Sinks.many().replay().all();
        private final java.util.List<String> sent;
        private final Mono<Void> outboundCompletion;

        private ReusableFakeWebSocketSession(java.util.List<String> sent, Mono<Void> outboundCompletion) {
            this.sent = sent;
            this.outboundCompletion = outboundCompletion;
        }

        @Override
        public String getId() {
            return "fake-reusable-session";
        }

        @Override
        public HandshakeInfo getHandshakeInfo() {
            return null;
        }

        @Override
        public DataBufferFactory bufferFactory() {
            return bufferFactory;
        }

        @Override
        public Map<String, Object> getAttributes() {
            return new HashMap<>();
        }

        @Override
        public Flux<WebSocketMessage> receive() {
            return inbound.asFlux().map(this::textMessage);
        }

        @Override
        public Mono<Void> send(Publisher<WebSocketMessage> messages) {
            return Flux.from(messages)
                    .map(WebSocketMessage::getPayloadAsText)
                    .doOnNext(sent::add)
                    .then(outboundCompletion);
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public Mono<Void> close(CloseStatus status) {
            return Mono.fromRunnable(() -> inbound.tryEmitComplete());
        }

        @Override
        public Mono<CloseStatus> closeStatus() {
            return Mono.just(CloseStatus.NORMAL);
        }

        @Override
        public WebSocketMessage textMessage(String payload) {
            DataBuffer buffer = bufferFactory.wrap(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return new WebSocketMessage(WebSocketMessage.Type.TEXT, buffer);
        }

        @Override
        public WebSocketMessage binaryMessage(java.util.function.Function<DataBufferFactory, DataBuffer> payloadFactory) {
            return new WebSocketMessage(WebSocketMessage.Type.BINARY, payloadFactory.apply(bufferFactory));
        }

        @Override
        public WebSocketMessage pingMessage(java.util.function.Function<DataBufferFactory, DataBuffer> payloadFactory) {
            return new WebSocketMessage(WebSocketMessage.Type.PING, payloadFactory.apply(bufferFactory));
        }

        @Override
        public WebSocketMessage pongMessage(java.util.function.Function<DataBufferFactory, DataBuffer> payloadFactory) {
            return new WebSocketMessage(WebSocketMessage.Type.PONG, payloadFactory.apply(bufferFactory));
        }

        private void emit(String frame) {
            inbound.tryEmitNext(frame);
        }
    }

    private static final class FakeWebSocketClient implements WebSocketClient {
        private final FakeWebSocketSession session;
        private URI uri;
        private HttpHeaders headers;

        private FakeWebSocketClient(List<String> inboundFrames) {
            this(Flux.fromIterable(inboundFrames));
        }

        private FakeWebSocketClient(Flux<String> inboundFrames) {
            this.session = new FakeWebSocketSession(inboundFrames);
        }

        @Override
        public Mono<Void> execute(URI url, WebSocketHandler handler) {
            return execute(url, new HttpHeaders(), handler);
        }

        @Override
        public Mono<Void> execute(URI url, HttpHeaders requestHeaders, WebSocketHandler handler) {
            this.uri = url;
            this.headers = requestHeaders;
            return handler.handle(session);
        }

        private URI uri() {
            return uri;
        }

        private HttpHeaders headers() {
            return headers;
        }

        private List<String> sent() {
            return session.sent();
        }
    }

    private static final class FakeWebSocketSession implements WebSocketSession {
        private final DataBufferFactory bufferFactory = new DefaultDataBufferFactory();
        private final Flux<String> inboundFrames;
        private final java.util.List<String> sent = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

        private FakeWebSocketSession(Flux<String> inboundFrames) {
            this.inboundFrames = inboundFrames;
        }

        @Override
        public String getId() {
            return "fake-session";
        }

        @Override
        public HandshakeInfo getHandshakeInfo() {
            return null;
        }

        @Override
        public DataBufferFactory bufferFactory() {
            return bufferFactory;
        }

        @Override
        public Map<String, Object> getAttributes() {
            return new HashMap<>();
        }

        @Override
        public Flux<WebSocketMessage> receive() {
            return inboundFrames.map(this::textMessage);
        }

        @Override
        public Mono<Void> send(Publisher<WebSocketMessage> messages) {
            return Flux.from(messages)
                    .map(WebSocketMessage::getPayloadAsText)
                    .doOnNext(sent::add)
                    .then();
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public Mono<Void> close(CloseStatus status) {
            return Mono.empty();
        }

        @Override
        public Mono<CloseStatus> closeStatus() {
            return Mono.just(CloseStatus.NORMAL);
        }

        @Override
        public WebSocketMessage textMessage(String payload) {
            DataBuffer buffer = bufferFactory.wrap(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return new WebSocketMessage(WebSocketMessage.Type.TEXT, buffer);
        }

        @Override
        public WebSocketMessage binaryMessage(java.util.function.Function<DataBufferFactory, DataBuffer> payloadFactory) {
            return new WebSocketMessage(WebSocketMessage.Type.BINARY, payloadFactory.apply(bufferFactory));
        }

        @Override
        public WebSocketMessage pingMessage(java.util.function.Function<DataBufferFactory, DataBuffer> payloadFactory) {
            return new WebSocketMessage(WebSocketMessage.Type.PING, payloadFactory.apply(bufferFactory));
        }

        @Override
        public WebSocketMessage pongMessage(java.util.function.Function<DataBufferFactory, DataBuffer> payloadFactory) {
            return new WebSocketMessage(WebSocketMessage.Type.PONG, payloadFactory.apply(bufferFactory));
        }

        private List<String> sent() {
            return sent;
        }
    }
}
