/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.runtime.domainagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.huawei.it.ex.one.application.config.DomainAgentProperties;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeInteractionResponseRequest;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentCancelRequest;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentRequest;
import com.huawei.it.ex.one.application.integration.agent.ProactiveDispatch;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.integration.agent.RuntimeInteractionDispatchState;
import com.huawei.it.ex.one.application.integration.agent.SkillUsageRecorder;
import com.huawei.it.ex.one.application.service.observation.ObservationTestFixture;
import com.huawei.it.ex.one.common.trace.TraceContext;
import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class ConfiguredDomainAgentClientTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void recordsOnlySubmittedBusinessCallsEvenOnFailureAndUsesTrustedIdentityAndSkill() {
        SkillUsageRecorder usage = mock(SkillUsageRecorder.class);
        var properties = properties();
        properties.setStopPath("/stop");
        var builder = WebClient.builder().exchangeFunction(request -> {
            if (request.url().getPath().equals("/stop")) {
                return Mono.just(ClientResponse.create(HttpStatus.NO_CONTENT).build());
            }
            return Mono.error(new IllegalStateException("network failure"));
        });
        var client = new ConfiguredDomainAgentClient(builder, properties,
                new DomainAgentChatRequestMapper(properties), new DomainAgentResponseNormalizer(objectMapper));
        client.setSkillUsageRecorder(usage);
        var owner = new UserContext("t", "raw", "name", "account", null, null, null, null,
                null, null, null, 101L);
        var query = new DomainAgentRequest(owner, "s", "run", "actual", "session", "q", List.of(),
                Map.of("skillId", "forged", "globalUserId", 222L), RuntimeForwardHeaders.empty());
        var call = client.query(query);
        var dispatch = new ProactiveDispatch("run");
        StepVerifier.create(call.contextWrite(ctx -> ctx.put(ProactiveDispatch.class, dispatch)))
                .expectErrorMessage("network failure").verify();
        assertThat(dispatch.last()).isEqualTo(new ProactiveDispatch.Target("actual", true));
        verifyNoInteractions(usage);
        StepVerifier.create(call.contextWrite(ctx -> ctx.put(ProactiveDispatch.class, new ProactiveDispatch("other"))))
                .expectErrorMessage("network failure").verify();
        verify(usage).record("t", "101", 101L, SkillUsageRecorder.TargetType.DOMAIN_AGENT, "actual");

        var reply = new AgentRuntimeInteractionResponseRequest("t", "fallback-user", "account", null,
                "s", "run-b", "session", "domain-agent", "interaction", "CLARIFICATION", "q1",
                Map.of("approved", false, "questionnaireAnswers", Map.of("ignore", true),
                        "metadata", Map.of("skillId", "forged")),
                RuntimeForwardHeaders.empty(), TraceContext.empty(),
                Map.of("userMessageId", "msg", "skillId", "bound-skill",
                        AgentRuntimeInteractionResponseRequest.ASK_USER, true),
                RuntimeInteractionDispatchState.tracked());
        StepVerifier.create(client.continueWithUserResponse(reply)).expectErrorMessage("network failure").verify();
        assertThat(reply.dispatchState().responseDispatched()).isTrue();
        verify(usage).record("t", "fallback-user", null, SkillUsageRecorder.TargetType.DOMAIN_AGENT, "bound-skill");
        StepVerifier.create(client.cancel(new DomainAgentCancelRequest(owner, "s", "run", "actual", "stop",
                Map.of(), RuntimeForwardHeaders.empty()))).verifyComplete();
        verifyNoMoreInteractions(usage);
    }

    @Test
    void requestRejectedBeforeHttpExchangeDoesNotCountAsUsage() {
        SkillUsageRecorder usage = mock(SkillUsageRecorder.class);
        var properties = properties();
        var builder = WebClient.builder().filter((http, next) -> Mono.error(new IllegalStateException("blocked")));
        var client = new ConfiguredDomainAgentClient(builder, properties, new DomainAgentChatRequestMapper(properties),
                new DomainAgentResponseNormalizer(objectMapper));
        client.setSkillUsageRecorder(usage);
        StepVerifier.create(client.query(queryRequest(RuntimeForwardHeaders.empty())))
                .expectErrorMessage("blocked").verify();
        verifyNoInteractions(usage);
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 204, 302, 400, 500})
    void onlySuccessfulHttpStatusRecordsStopAccepted(int status) {
        try (var f = new com.huawei.it.ex.one.application.service.observation.ObservationTestFixture()) {
            f.start("run-a");
            AtomicInteger requests = new AtomicInteger();
            WebClient.Builder builder = WebClient.builder().exchangeFunction(request -> {
                requests.incrementAndGet();
                return Mono.just(ClientResponse.create(HttpStatus.valueOf(status))
                        .body("{\"status\":\"not-interpreted\"}").build());
            });
            DomainAgentProperties properties = properties();
            properties.setStopPath("/stop");
            ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(builder, properties,
                    new DomainAgentChatRequestMapper(properties), new DomainAgentResponseNormalizer(objectMapper));
            client.setObservationSupport(f.recorder);

            StepVerifier.create(client.cancel(new DomainAgentCancelRequest(
                            new UserContext("t", "u", "u"), "session", "run-a", "skill-a", "USER_STOP",
                            Map.of(), RuntimeForwardHeaders.empty()).withTurnTraceContext(f.turns.context("run-a"))))
                    .verifyComplete();

            com.huawei.it.ex.one.application.service.observation.ObservationTestFixture.await(
                    () -> f.calls.stream().anyMatch(call -> "FINISHED".equals(call.status())));
            assertThat(f.calls.getLast().outcome()).isEqualTo(status < 300 ? "STOP_ACCEPTED" : "ERROR");
            assertThat(requests).hasValue(1);
        }
    }

    @Test
    void observationsPropagateOnlyTrustedHeadersForQueryAnswerAndStop() throws Exception {
        try (var f = new com.huawei.it.ex.one.application.service.observation.ObservationTestFixture()) {
            f.start("run-a");
            var trace = f.turns.context("run-a");
            List<ClientRequest> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
            List<String> bodies = new java.util.concurrent.CopyOnWriteArrayList<>();
            WebClient.Builder builder = WebClient.builder().exchangeFunction(request -> {
                requests.add(request);
                MockClientHttpRequest output = new MockClientHttpRequest(request.method(), request.url());
                return request.writeTo(output, ExchangeStrategies.withDefaults()).then(Mono.defer(() -> {
                    bodies.add(output.getBodyAsString().block(Duration.ofSeconds(1)));
                    return Mono.just(ClientResponse.create(HttpStatus.OK)
                            .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                            .body("data: {\"content\":\"answer\"}\n\ndata: {\"endFlag\":true}\n\n").build());
                }));
            });
            DomainAgentProperties properties = properties();
            properties.setStopPath("/stop");
            ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(builder, properties,
                    new DomainAgentChatRequestMapper(properties), new DomainAgentResponseNormalizer(objectMapper));
            client.setObservationSupport(f.recorder);
            var user = new UserContext("t", "u", "u");
            var query = new DomainAgentRequest(user, "session", "run-a", "skill-a", "real-downstream-session",
                    "hello", List.of(), Map.of("_turnObservation", Map.of("traceId", "client-forged")),
                    RuntimeForwardHeaders.empty()).withTurnTraceContext(trace);
            client.query(query).collectList().block(Duration.ofSeconds(2));
            var answer = new AgentRuntimeInteractionResponseRequest("t", "u", "u", null, "session", "run-a",
                    "real-downstream-session", "domain-agent", "interaction", "CLARIFICATION", "q1",
                    Map.of("approved", false, "questionnaireAnswers", Map.of("ignore", true)),
                    RuntimeForwardHeaders.empty(), TraceContext.empty(),
                    Map.of("userMessageId", "user-1", "skillId", "skill-a"), RuntimeInteractionDispatchState.tracked())
                    .withTurnTraceContext(trace);
            client.continueWithUserResponse(answer).collectList().block(Duration.ofSeconds(2));
            client.cancel(new DomainAgentCancelRequest(user, "session", "run-a", "skill-a", "stop",
                    Map.of(), RuntimeForwardHeaders.empty()).withTurnTraceContext(trace)).block(Duration.ofSeconds(2));
            com.huawei.it.ex.one.application.service.observation.ObservationTestFixture.await(
                    () -> f.calls.stream().filter(c -> "FINISHED".equals(c.status())).count() == 3);
            assertThat(requests).hasSize(3).allSatisfy(request -> {
                assertThat(request.headers().getFirst("X-Trace-Id")).isEqualTo(trace.traceId());
                assertThat(request.headers().getFirst("X-Observation-Id")).matches("[0-9a-f]{16}");
            });
            assertThat(requests.stream().map(r -> r.headers().getFirst("X-Observation-Id")).distinct()).hasSize(3);
            assertThat(bodies).allSatisfy(body -> assertThat(body)
                    .doesNotContain("_turnObservation", "turnTraceContext", trace.traceId(), "client-forged"));
            assertThat(f.calls.stream().filter(c -> "FINISHED".equals(c.status())).map(c -> c.operation()))
                    .containsExactly("QUERY", "INTERACTION_RESPONSE", "STOP");
            assertThat(f.calls.getLast().outcome()).isEqualTo("STOP_ACCEPTED");
            assertThat(objectMapper.writeValueAsString(query)).doesNotContain("turnTraceContext", trace.traceId());
        }
    }

    @Test
    void questionnaireAnswerUsesSameEndpointAndClosesHttpAtNextQuestion() throws Exception {
        AtomicReference<ClientRequest> captured = new AtomicReference<>();
        AtomicReference<MockClientHttpRequest> outbound = new AtomicReference<>();
        AtomicBoolean cancelled = new AtomicBoolean();
        RuntimeInteractionDispatchState dispatch = RuntimeInteractionDispatchState.tracked();
        WebClient.Builder builder = WebClient.builder().exchangeFunction(request -> {
            assertThat(dispatch.responseDispatched()).isTrue();
            captured.set(request);
            MockClientHttpRequest output = new MockClientHttpRequest(HttpMethod.POST, request.url());
            outbound.set(output);
            DataBuffer buffer = new DefaultDataBufferFactory().wrap(("data: {\"content\":\"before\"}\n\n"
                    + "data: {\"type\":\"approval-request\",\"operation_type\":\"questionnaire\","
                    + "\"approval_id\":\"q2\",\"questions\":[{\"question\":\"period\"}]}\n\n"
                    + "data: {\"content\":\"late\"}\n\n").getBytes(StandardCharsets.UTF_8));
            return request.writeTo(output, ExchangeStrategies.withDefaults()).thenReturn(
                    ClientResponse.create(HttpStatus.OK).header(HttpHeaders.CONTENT_TYPE,
                    MediaType.TEXT_EVENT_STREAM_VALUE).body(Flux.just(buffer).concatWith(Flux.never())
                    .doOnCancel(() -> cancelled.set(true))).build());
        });
        DomainAgentProperties properties = properties();
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(builder, properties,
                new DomainAgentChatRequestMapper(properties), new DomainAgentResponseNormalizer(objectMapper));
        var request = new AgentRuntimeInteractionResponseRequest("t", "u", "u", null, "session", "run-b",
                "domain-session", "domain-agent", "interaction", "CLARIFICATION", "q1",
                Map.of("approved", false, "questionnaireAnswers", Map.of("ignore", true),
                        "metadata", Map.of("bizContext", Map.of("period", "2026-11"))),
                RuntimeForwardHeaders.fromCookieHeader("sid=abc", 8192), TraceContext.empty(),
                Map.of("userMessageId", "msg-u", "skillId", "skill-a",
                        AgentRuntimeInteractionResponseRequest.ASK_USER, true), dispatch);
        StepVerifier.create(client.continueWithUserResponse(request))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "before"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("runtime.card"))
                .verifyComplete();
        assertThat(cancelled).isTrue();
        assertThat(captured.get().url().getPath()).isEqualTo(properties.getChatPath());
        assertThat(captured.get().headers().getFirst(HttpHeaders.COOKIE)).isEqualTo("sid=abc");
        assertThat(objectMapper.readTree(outbound.get().getBodyAsString().block(Duration.ofSeconds(5))))
                .isEqualTo(objectMapper.readTree("""
                        {"type":"approval-response","runId":"run-b","messageId":"msg-u",
                         "sessionId":"domain-session","skillId":"skill-a","request_id":"q1",
                         "approved":false,"scope":"once","questionnaire_answers":{"ignore":true},
                         "bizContext":{"period":"2026-11"}}
                        """));
    }

    @Test
    void queryUsesTrimmedConfiguredRefererAndForwardsCookieAsHttpHeaders() throws Exception {
        AtomicReference<ClientRequest> captured = new AtomicReference<>();
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> {
                    captured.set(request);
                    return Mono.just(ClientResponse.create(HttpStatus.OK)
                            .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                            .body("message: {\"content\":\"ok\"}\n\nmessage: {\"endFlag\":true}\n\n")
                            .build());
                });
        DomainAgentProperties properties = properties();
        properties.setReferer("  https://portal.example.com/domain-agent  ");
        DomainAgentChatRequestMapper mapper = new DomainAgentChatRequestMapper(properties);
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                builder, properties, mapper, new DomainAgentResponseNormalizer(objectMapper));
        DomainAgentRequest request = queryRequest(RuntimeForwardHeaders.fromCookieHeader("sid=abc", 8192));

        StepVerifier.create(client.query(request))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "ok"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().headers().getFirst(HttpHeaders.REFERER))
                .isEqualTo("https://portal.example.com/domain-agent");
        assertThat(captured.get().headers().getFirst(HttpHeaders.COOKIE)).isEqualTo("sid=abc");
        String body = objectMapper.writeValueAsString(mapper.toWireRequest(request));
        assertThat(body)
                .contains("\"skillId\":\"skill-unlisted\"")
                .contains("\"query\":\"hello\"")
                .doesNotContain("\"isThinking\"")
                .doesNotContain("\"qaType\"")
                .doesNotContain("\"streamFlag\"")
                .doesNotContain("\"isThink\"")
                .doesNotContain("\"queryType\"")
                .doesNotContain("\"steamFlag\"")
                .doesNotContain("sid=abc")
                .doesNotContain("https://portal.example.com/domain-agent")
                .doesNotContain("forwardHeaders")
                .doesNotContain("cookieHeader");
    }

    @Test
    void cancelUsesTrimmedConfiguredRefererAndForwardsCookieAsHttpHeaders() {
        AtomicReference<ClientRequest> captured = new AtomicReference<>();
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> {
                    captured.set(request);
                    return Mono.just(ClientResponse.create(HttpStatus.OK).build());
                });
        DomainAgentProperties properties = properties();
        properties.setStopPath("/api/stop");
        properties.setReferer("  https://portal.example.com/domain-agent  ");
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                builder,
                properties,
                new DomainAgentChatRequestMapper(properties),
                new DomainAgentResponseNormalizer(objectMapper));

        StepVerifier.create(client.cancel(new DomainAgentCancelRequest(
                        user(),
                        "session1",
                        "run1",
                        "skill-tax",
                        "USER_STOP",
                        Map.of(),
                        RuntimeForwardHeaders.fromCookieHeader("sid=abc", 8192)
                )))
                .verifyComplete();

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().headers().getFirst(HttpHeaders.REFERER))
                .isEqualTo("https://portal.example.com/domain-agent");
        assertThat(captured.get().headers().getFirst(HttpHeaders.COOKIE)).isEqualTo("sid=abc");
    }

    @Test
    void queryFallsBackToBaseUrlRefererWhenRefererIsBlank() {
        AtomicReference<ClientRequest> captured = new AtomicReference<>();
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> {
                    captured.set(request);
                    return Mono.just(ClientResponse.create(HttpStatus.OK)
                            .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                            .body("message: {\"endFlag\":true}\n\n")
                            .build());
                });
        DomainAgentProperties properties = properties();
        properties.setBaseUrl("  http://domain.test  ");
        properties.setReferer("  ");
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                builder,
                properties,
                new DomainAgentChatRequestMapper(properties),
                new DomainAgentResponseNormalizer(objectMapper));

        StepVerifier.create(client.query(queryRequest(RuntimeForwardHeaders.empty())))
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().headers().getFirst(HttpHeaders.REFERER)).isEqualTo("http://domain.test");
    }

    @Test
    void cancelFallsBackToBaseUrlRefererWhenRefererIsBlank() {
        AtomicReference<ClientRequest> captured = new AtomicReference<>();
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> {
                    captured.set(request);
                    return Mono.just(ClientResponse.create(HttpStatus.OK).build());
                });
        DomainAgentProperties properties = properties();
        properties.setBaseUrl("  http://domain.test  ");
        properties.setReferer(null);
        properties.setStopPath("/api/stop");
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                builder,
                properties,
                new DomainAgentChatRequestMapper(properties),
                new DomainAgentResponseNormalizer(objectMapper));

        StepVerifier.create(client.cancel(new DomainAgentCancelRequest(
                        user(),
                        "session1",
                        "run1",
                        "skill-tax",
                        "USER_STOP",
                        Map.of(),
                        RuntimeForwardHeaders.empty()
                )))
                .verifyComplete();

        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().headers().getFirst(HttpHeaders.REFERER)).isEqualTo("http://domain.test");
    }

    @Test
    void queryStopsConsumingAfterDomainAgentMessageCompleted() {
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body("""
                                message: {"content":"ok"}

                                message: {"endFlag":true}

                                message: {"content":"late"}

                                """)
                        .build()));
        DomainAgentProperties properties = properties();
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                builder,
                properties,
                new DomainAgentChatRequestMapper(properties),
                new DomainAgentResponseNormalizer(objectMapper));

        StepVerifier.create(client.query(queryRequest(RuntimeForwardHeaders.empty())))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "ok"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void queryStopsLiveHttpStreamAtAsyncBoundaryWithoutMessageCompleted() {
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body("""
                                message: {"content":"已受理"}

                                message: {"type":"agent.async_started","message":"后台处理中"}

                                message: {"content":"late"}

                                """)
                        .build()));
        DomainAgentProperties properties = properties();
        properties.setAsyncTaskEnabled(true);
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                builder,
                properties,
                new DomainAgentChatRequestMapper(properties),
                new DomainAgentResponseNormalizer(objectMapper, properties));

        StepVerifier.create(client.query(queryRequest(RuntimeForwardHeaders.empty())))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "已受理"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("run.async_running"))
                .verifyComplete();
    }

    @Test
    void queryPreservesUtf8CharacterSplitAcrossRawDataBuffers() {
        String response = "message: {\"content\":\"分析结果\"}\n\nmessage: {\"endFlag\":true}\n\n";
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        int split = "message: {\"content\":\"".getBytes(StandardCharsets.UTF_8).length + 1;
        DefaultDataBufferFactory buffers = new DefaultDataBufferFactory();
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body(Flux.just(
                                buffers.wrap(Arrays.copyOfRange(bytes, 0, split)),
                                buffers.wrap(Arrays.copyOfRange(bytes, split, bytes.length))))
                        .build()));
        DomainAgentProperties properties = properties();
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                builder,
                properties,
                new DomainAgentChatRequestMapper(properties),
                new DomainAgentResponseNormalizer(objectMapper, properties));

        StepVerifier.create(client.query(queryRequest(RuntimeForwardHeaders.empty())))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "分析结果"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void queryFailsWithoutPublishingPartialEventWhenFrameExceedsLimit() {
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body("message: {\"processResult\":{\"fixedResponse\":\""
                                + "x".repeat(200) + "\"}}\n\n")
                        .build()));
        DomainAgentProperties properties = properties();
        properties.setMaxPendingFrameBytes(128);
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                builder,
                properties,
                new DomainAgentChatRequestMapper(properties),
                new DomainAgentResponseNormalizer(objectMapper, properties));

        StepVerifier.create(client.query(queryRequest(RuntimeForwardHeaders.empty())))
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(DomainAgentProtocolException.class)
                        .hasMessageContaining("DOMAIN_AGENT_FRAME_TOO_LARGE"))
                .verify();
    }

    @Test
    void heartbeatsKeepRawStreamAliveWithoutEmittingBusinessEvents() {
        DefaultDataBufferFactory buffers = new DefaultDataBufferFactory();
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body(Flux.concat(
                                Flux.interval(Duration.ZERO, Duration.ofSeconds(1)).take(4)
                                        .map(index -> buffers.wrap("data: {\"type\":\"heartbeat\"}\n\n"
                                                .getBytes(StandardCharsets.UTF_8))),
                                Mono.delay(Duration.ofSeconds(1)).map(ignored -> buffers.wrap(
                                        "data: {\"content\":\"answer\",\"endFlag\":true}\n\n"
                                                .getBytes(StandardCharsets.UTF_8)))))
                        .build()));
        DomainAgentProperties properties = properties();
        properties.setStreamIdleTimeout(Duration.ofSeconds(2));
        properties.setStreamTotalTimeout(Duration.ofSeconds(10));
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(builder, properties,
                new DomainAgentChatRequestMapper(properties), new DomainAgentResponseNormalizer(objectMapper, properties));

        StepVerifier.withVirtualTime(() -> client.query(queryRequest(RuntimeForwardHeaders.empty())))
                .expectSubscription()
                .expectNoEvent(Duration.ofMillis(3999))
                .thenAwait(Duration.ofMillis(1))
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "answer"))
                .assertNext(event -> assertThat(event.type()).isEqualTo("message.completed"))
                .verifyComplete();
    }

    @Test
    void idleTimeoutStillAppliesAfterHeartbeatsStop() {
        DefaultDataBufferFactory buffers = new DefaultDataBufferFactory();
        AtomicBoolean cancelled = new AtomicBoolean();
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body(Flux.interval(Duration.ZERO, Duration.ofSeconds(1)).take(3)
                                .<DataBuffer>map(index -> buffers.wrap("data: {\"type\":\"heartbeat\"}\n\n"
                                        .getBytes(StandardCharsets.UTF_8)))
                                .concatWith(Flux.never())
                                .doOnCancel(() -> cancelled.set(true)))
                        .build()));
        DomainAgentProperties properties = properties();
        properties.setStreamIdleTimeout(Duration.ofSeconds(2));
        properties.setStreamTotalTimeout(Duration.ofSeconds(10));
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(builder, properties,
                new DomainAgentChatRequestMapper(properties), new DomainAgentResponseNormalizer(objectMapper, properties));

        StepVerifier.withVirtualTime(() -> client.query(queryRequest(RuntimeForwardHeaders.empty())))
                .expectSubscription()
                .expectNoEvent(Duration.ofMillis(3999))
                .thenAwait(Duration.ofMillis(1))
                .expectErrorSatisfies(error -> assertThat(error).isInstanceOf(TimeoutException.class)
                        .hasMessageContaining("stream IDLE timeout"))
                .verify();
        assertThat(cancelled).isTrue();
    }

    @Test
    void heartbeatsDoNotExtendAbsoluteTotalDeadline() {
        DefaultDataBufferFactory buffers = new DefaultDataBufferFactory();
        AtomicBoolean cancelled = new AtomicBoolean();
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body(Flux.interval(Duration.ZERO, Duration.ofSeconds(1))
                                .<DataBuffer>map(index -> buffers.wrap("data: {\"type\":\"heartbeat\"}\n\n"
                                        .getBytes(StandardCharsets.UTF_8)))
                                .doOnCancel(() -> cancelled.set(true)))
                        .build()));
        DomainAgentProperties properties = properties();
        properties.setStreamIdleTimeout(Duration.ofSeconds(2));
        properties.setStreamTotalTimeout(Duration.ofMillis(3500));
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(builder, properties,
                new DomainAgentChatRequestMapper(properties), new DomainAgentResponseNormalizer(objectMapper, properties));

        StepVerifier.withVirtualTime(() -> client.query(queryRequest(RuntimeForwardHeaders.empty())))
                .expectSubscription()
                .expectNoEvent(Duration.ofMillis(3499))
                .thenAwait(Duration.ofMillis(1))
                .expectErrorSatisfies(error -> assertThat(error).isInstanceOf(TimeoutException.class)
                        .hasMessageContaining("stream TOTAL timeout"))
                .verify();
        assertThat(cancelled).isTrue();
    }

    @Test
    void queryAppliesIdleTimeoutBeforeFirstRawChunk() {
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body(Flux.never())
                        .build()));
        DomainAgentProperties properties = properties();
        properties.setStreamIdleTimeout(Duration.ofSeconds(2));
        properties.setStreamTotalTimeout(Duration.ofSeconds(10));
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                builder,
                properties,
                new DomainAgentChatRequestMapper(properties),
                new DomainAgentResponseNormalizer(objectMapper, properties));

        StepVerifier.withVirtualTime(() -> client.query(queryRequest(RuntimeForwardHeaders.empty())))
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(2))
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(TimeoutException.class)
                        .hasMessageContaining("stream IDLE timeout"))
                .verify();
    }

    @Test
    void queryAppliesIdleTimeoutBetweenRawChunks() {
        DefaultDataBufferFactory buffers = new DefaultDataBufferFactory();
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body(Flux.concat(
                                Flux.just(buffers.wrap(
                                        "message: {\"content\":\"first\"}\n\n".getBytes(StandardCharsets.UTF_8))),
                                Mono.delay(Duration.ofSeconds(3)).map(ignored -> buffers.wrap(
                                        "message: {\"endFlag\":true}\n\n".getBytes(StandardCharsets.UTF_8)))))
                        .build()));
        DomainAgentProperties properties = properties();
        properties.setStreamIdleTimeout(Duration.ofSeconds(2));
        properties.setStreamTotalTimeout(Duration.ofSeconds(10));
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                builder,
                properties,
                new DomainAgentChatRequestMapper(properties),
                new DomainAgentResponseNormalizer(objectMapper, properties));

        StepVerifier.withVirtualTime(() -> client.query(queryRequest(RuntimeForwardHeaders.empty())))
                .expectSubscription()
                .assertNext(event -> assertThat(event.payload()).containsEntry("delta", "first"))
                .thenAwait(Duration.ofSeconds(2))
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(TimeoutException.class)
                        .hasMessageContaining("stream IDLE timeout"))
                .verify();
    }

    @Test
    void queryAppliesAbsoluteTotalTimeoutWhileChunksRemainActive() {
        DefaultDataBufferFactory buffers = new DefaultDataBufferFactory();
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                        .body(Flux.interval(Duration.ZERO, Duration.ofSeconds(1))
                                .map(index -> buffers.wrap(("message: {\"content\":\"" + index
                                        + "\"}\n\n").getBytes(StandardCharsets.UTF_8))))
                        .build()));
        DomainAgentProperties properties = properties();
        properties.setStreamIdleTimeout(Duration.ofSeconds(2));
        properties.setStreamTotalTimeout(Duration.ofMillis(3500));
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                builder,
                properties,
                new DomainAgentChatRequestMapper(properties),
                new DomainAgentResponseNormalizer(objectMapper, properties));

        StepVerifier.withVirtualTime(() -> client.query(queryRequest(RuntimeForwardHeaders.empty())))
                .expectSubscription()
                .expectNextCount(1)
                .thenAwait(Duration.ofSeconds(1))
                .expectNextCount(1)
                .thenAwait(Duration.ofSeconds(1))
                .expectNextCount(1)
                .thenAwait(Duration.ofSeconds(1))
                .expectNextCount(1)
                .thenAwait(Duration.ofMillis(500))
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(TimeoutException.class)
                        .hasMessageContaining("stream TOTAL timeout"))
                .verify();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancelUsesDedicatedTimeoutOrLegacyFallback(boolean dedicated) {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        WebClient.Builder builder = WebClient.builder()
                .exchangeFunction(request -> Mono.<ClientResponse>never()
                        .doOnCancel(() -> cancelled.set(true)));
        DomainAgentProperties properties = properties();
        properties.setStopPath("/api/stop");
        properties.setTimeout(Duration.ofSeconds(2));
        if (dedicated) {
            properties.setTimeout(Duration.ofSeconds(120));
            properties.setStopTimeout("2s");
        }
        properties.setStreamIdleTimeout(Duration.ofMillis(10));
        properties.setStreamTotalTimeout(Duration.ofMillis(10));
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                builder,
                properties,
                new DomainAgentChatRequestMapper(properties),
                new DomainAgentResponseNormalizer(objectMapper, properties));

        StepVerifier.withVirtualTime(() -> client.cancel(new DomainAgentCancelRequest(
                        user(),
                        "session1",
                        "run1",
                        "skill-tax",
                        "USER_STOP",
                        Map.of(),
                        RuntimeForwardHeaders.empty())))
                .expectSubscription()
                .expectNoEvent(Duration.ofSeconds(1))
                .thenAwait(Duration.ofSeconds(1))
                .verifyComplete();

        assertThat(cancelled).isTrue();
    }

    @Test
    void longerDedicatedTimeoutAllowsDelayedSuccessBeyondLegacyTimeout() {
        DomainAgentProperties properties = properties();
        properties.setStopPath("/stop");
        properties.setTimeout(Duration.ofMillis(10));
        properties.setStopTimeout("2s");
        AtomicBoolean responseDelivered = new AtomicBoolean();
        ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                WebClient.builder().exchangeFunction(request -> Mono.delay(Duration.ofSeconds(1))
                        .map(ignored -> ClientResponse.create(HttpStatus.OK).build())
                        .doOnNext(ignored -> responseDelivered.set(true))), properties,
                new DomainAgentChatRequestMapper(properties), new DomainAgentResponseNormalizer(objectMapper));

        StepVerifier.withVirtualTime(() -> client.cancel(new DomainAgentCancelRequest(user(), "session1", "run1",
                        "skill-a", "USER_STOP", Map.of(), RuntimeForwardHeaders.empty())))
                .expectSubscription().expectNoEvent(Duration.ofMillis(500))
                .thenAwait(Duration.ofMillis(500)).verifyComplete();
        assertThat(responseDelivered).isTrue();
    }

    @Test
    void cancellingStopSubscriptionCancelsHttpWithoutRecordingSuccess() {
        try (ObservationTestFixture observations = new ObservationTestFixture()) {
            observations.start("run1");
            AtomicBoolean cancelled = new AtomicBoolean();
            DomainAgentProperties properties = properties();
            properties.setStopPath("/stop");
            ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                    WebClient.builder().exchangeFunction(request -> Mono.<ClientResponse>never()
                            .doOnCancel(() -> cancelled.set(true))), properties,
                    new DomainAgentChatRequestMapper(properties),
                    new DomainAgentResponseNormalizer(objectMapper, properties));
            client.setObservationSupport(observations.recorder);

            StepVerifier.create(client.cancel(new DomainAgentCancelRequest(user(), "session1", "run1",
                            "skill-a", "USER_STOP", Map.of(), RuntimeForwardHeaders.empty())
                            .withTurnTraceContext(observations.turns.context("run1"))))
                    .thenCancel().verify();

            assertThat(cancelled).isTrue();
            ObservationTestFixture.await(() -> observations.calls.stream()
                    .anyMatch(call -> "FINISHED".equals(call.status())));
            assertThat(observations.calls.getLast().outcome()).isEqualTo("CANCELLED");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stopFailureIsObservedBeforeBestEffortFallback(boolean timeout) {
        try (ObservationTestFixture observations = new ObservationTestFixture()) {
            observations.start("run1");
            DomainAgentProperties properties = properties();
            properties.setStopPath("/stop");
            properties.setStopTimeout("2s");
            ConfiguredDomainAgentClient client = new ConfiguredDomainAgentClient(
                    WebClient.builder().exchangeFunction(request -> timeout ? Mono.never()
                            : Mono.error(new java.io.IOException("connection reset"))), properties,
                    new DomainAgentChatRequestMapper(properties),
                    new DomainAgentResponseNormalizer(objectMapper, properties));
            client.setObservationSupport(observations.recorder);
            StepVerifier.withVirtualTime(() -> client.cancel(new DomainAgentCancelRequest(user(),
                            "session1", "run1", "skill-a", "USER_STOP", Map.of(), RuntimeForwardHeaders.empty())
                            .withTurnTraceContext(observations.turns.context("run1"))))
                    .thenAwait(Duration.ofSeconds(2)).verifyComplete();
            ObservationTestFixture.await(() -> observations.calls.stream()
                    .anyMatch(call -> "FINISHED".equals(call.status())));
            assertThat(observations.calls.getLast().outcome()).isEqualTo(timeout ? "TIMEOUT" : "ERROR");
        }
    }

    private DomainAgentRequest queryRequest(RuntimeForwardHeaders forwardHeaders) {
        return new DomainAgentRequest(
                user(),
                "session1",
                "run1",
                "skill-unlisted",
                "session1",
                "hello",
                List.of(),
                Map.of("skillId", "skill-tax", "query", "hello"),
                forwardHeaders
        );
    }

    private UserContext user() {
        return new UserContext("tenant1", "user1", "User One");
    }

    private DomainAgentProperties properties() {
        DomainAgentProperties properties = new DomainAgentProperties();
        properties.setEnabled(true);
        properties.setBaseUrl("http://domain.test");
        properties.setChatPath("/api/chat");
        return properties;
    }
}
