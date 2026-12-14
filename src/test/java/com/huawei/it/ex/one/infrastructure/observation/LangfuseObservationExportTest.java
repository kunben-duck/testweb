/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.observation;

import static com.huawei.it.ex.one.application.service.observation.ObservationTestFixture.await;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.huawei.it.ex.one.application.config.LangfuseExportProperties;
import com.huawei.it.ex.one.application.integration.observation.ObservationIdGenerator;
import com.huawei.it.ex.one.application.service.observation.AgentObservationRecorder;
import com.huawei.it.ex.one.application.service.observation.DefaultFirstBusinessFrameClassifier;
import com.huawei.it.ex.one.application.service.observation.ObservationDiagnostics;
import com.huawei.it.ex.one.application.service.observation.ObservationTestFixture;
import com.huawei.it.ex.one.domain.chat.ChatInteractionRequest;
import com.huawei.it.ex.one.domain.chat.ChatInteractionStatus;
import com.huawei.it.ex.one.domain.chat.ChatInteractionType;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.RuntimeEvent;
import com.huawei.it.ex.one.domain.observation.ObservationMetadata;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.core.publisher.Sinks;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

class LangfuseObservationExportTest {
    private static final String PRIVATE = "PRIVATE-QUESTION-ANSWER-CREDENTIAL";
    private static final AgentObservationRecorder.Target TARGET = new AgentObservationRecorder.Target(
            "DOMAIN_AGENT", null, "QUERY", PRIVATE, PRIVATE);

    @ParameterizedTest
    @CsvSource({", FinanceEXChatService", "'  ', FinanceEXChatService", "financeex-chatservice-sit, financeex-chatservice-sit"})
    void exportsConfiguredResourceServiceName(String configured, String expected) throws Exception {
        try (var receiver = new Receiver(200); var exporter = receiver.exporter(configured);
             var f = fixture(new OpenTelemetryObservationIdGenerator(), exporter)) {
            f.start("run");
            await(() -> !receiver.bodies.isEmpty());
            var resource = receiver.mapper.readTree(receiver.bodies.getFirst()).at("/resourceSpans/0/resource");
            assertThat(resource.at("/attributes/0/key").asText()).isEqualTo("service.name");
            assertThat(resource.at("/attributes/0/value/stringValue").asText()).isEqualTo(expected);
        }
    }

    @Test
    void resumedRunsExportImmutableStageFactsUnderTheOriginalRootEvenWhenFailureArrivesLast() {
        var ids = new OpenTelemetryObservationIdGenerator();
        try (var receiver = new Receiver(200); var exporter = receiver.exporter();
             var f = fixture(ids, exporter); var retry = fixture(ids, exporter)) {
            var original = f.start("original");
            var root = f.turns.context(original.id());
            var waiting = waiting(f, original);
            for (String attempt : List.of("first", "retry")) {
                retry.turns.prepareContinuation(attempt);
                retry.turns.inherit(waiting, attempt);
            }
            retry.turns.committed(retry.turns.decorate(retry.run("retry", "user", Map.of())).completed(4), null, "answer");
            retry.turns.committed(retry.turns.decorate(retry.run("first", "user", Map.of())).failed(3), PRIVATE);
            await(() -> receiver.named("chat.run/FAILED") != null);
            var completed = receiver.named("chat.run/COMPLETED");
            var failed = receiver.named("chat.run/FAILED");
            assertThat(receiver.named("chat.run/WAITING_USER")).isNotNull();
            assertThat(completed.path("spanId")).isNotEqualTo(failed.path("spanId"));
            for (var stage : List.of(completed, failed)) {
                assertThat(stage.path("traceId").asText()).isEqualTo(root.traceId());
                assertThat(stage.path("parentSpanId").asText()).isEqualTo(root.rootSpanId());
                assertThat(value(stage, "runOrdinal")).isEqualTo("2");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resumedTraceWithoutAnExportableRootStaysLocal(boolean startWithIncompatibleRoot) {
        var ids = spy(new OpenTelemetryObservationIdGenerator());
        try (var receiver = new Receiver(200); var exporter = receiver.exporter();
             var first = fixture(ids, startWithIncompatibleRoot ? exporter : null); var next = fixture(ids, exporter)) {
            if (startWithIncompatibleRoot) {
                doReturn("enterprise-root").doCallRealMethod().when(ids).newObservationId();
            }
            var original = first.start("original");
            var originalTurn = first.turns.context(original.id());
            var parent = first.recorder.begin(originalTurn, TARGET);
            parent.finish(SignalType.ON_COMPLETE);
            var waiting = waiting(first, original);
            var run = resume(next, waiting, "continuation");
            var inherited = next.turns.context(run.id());
            assertThat(inherited.traceId()).isEqualTo(originalTurn.traceId());
            assertThat(inherited.parentObservationId()).isEqualTo(parent.id());
            var call = next.recorder.begin(inherited, TARGET);
            var headers = new HttpHeaders();
            call.headers(headers);
            assertThat(headers.getFirst("X-Trace-Id")).isEqualTo(originalTurn.traceId());
            assertThat(headers.getFirst("X-Observation-Id")).isEqualTo(call.id());
            call.finish(SignalType.ON_COMPLETE);
            next.turns.committed(run.completed(4), null, "answer");
            await(() -> next.traces.stream().anyMatch(s -> inherited.traceId().equals(s.traceId())
                    && "COMPLETED".equals(s.status()) && "answer".equals(s.assistantMessageId())));
            await(() -> next.calls.stream().anyMatch(s -> call.id().equals(s.observationId()) && s.finishedAt() != null));

            // The next root passes through the same FIFO exporter after all events for the previous turn.
            var fresh = next.start("fresh");
            await(() -> receiver.span(next.turns.context(fresh.id()).rootSpanId()) != null);
            assertThat(receiver.bodies).allSatisfy(body -> assertThat(body).doesNotContain(inherited.traceId()));
        }
    }

    @Test
    void reenabledExportKeepsOriginalRootWithoutBackfillingTheDisabledStage() {
        var ids = new OpenTelemetryObservationIdGenerator();
        try (var receiver = new Receiver(200); var exporter = receiver.exporter(); var first = fixture(ids, exporter);
             var paused = fixture(ids, null); var last = fixture(ids, exporter)) {
            var run = first.start("first");
            var root = first.turns.context(run.id());
            var second = resume(paused, waiting(first, run), "second");
            var localCall = paused.recorder.begin(paused.turns.context(second.id()), TARGET);
            localCall.finish(SignalType.ON_COMPLETE);
            var third = resume(last, waiting(paused, second), "third");
            last.turns.committed(third.completed(4), null, "answer");
            await(() -> receiver.named("chat.run/COMPLETED") != null);
            var completed = receiver.named("chat.run/COMPLETED");
            assertThat(completed.path("traceId").asText()).isEqualTo(root.traceId());
            assertThat(completed.path("parentSpanId").asText()).isEqualTo(root.rootSpanId());
            assertThat(value(completed, "runOrdinal")).isEqualTo("3");
            assertThat(receiver.span(root.rootSpanId())).isNotNull();
            assertThat(receiver.span(localCall.id())).isNull();
            await(() -> paused.calls.stream().anyMatch(s -> localCall.id().equals(s.observationId()) && s.finishedAt() != null));
        }
    }

    private static ChatRun resume(ObservationTestFixture f, ChatInteractionRequest waiting, String runId) {
        f.turns.prepareContinuation(runId);
        f.turns.inherit(waiting, runId);
        var run = f.turns.decorate(f.run(runId, "user-1", Map.of()));
        f.turns.committed(run, null);
        return run;
    }

    private static ChatInteractionRequest waiting(ObservationTestFixture f, ChatRun original) {
        var payload = f.turns.interactionMetadata(original.id(), Map.of());
        f.turns.committed(original.waitingUser(2), null);
        return new ChatInteractionRequest("interaction", "t", "u", "session", original.id(), null, "user-1",
                "assistant", "domain-agent", "binding", "runtime", "q", ChatInteractionType.AGENT_CLARIFICATION,
                ChatInteractionStatus.WAITING, payload, Map.of(), null, null, null, null, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void exportsActualHttpIdsRelationsTimingsAndResultsButNotContent(boolean retain) {
        var ids = new OpenTelemetryObservationIdGenerator();
        try (var receiver = new Receiver(200); var exporter = receiver.exporter();
             var origin = fixture(ids, exporter); var recovered = fixture(ids, exporter)) {
            var run = origin.start("run-" + PRIVATE);
            var context = recovered.turns.restore(run, false).withRetention(retain);
            var first = recovered.recorder.begin(context, TARGET);
            recovered.advance(Duration.ofMillis(12));
            first.event(RuntimeEvent.card(run.id(), "session", Map.of("source", "domain-agent",
                    "sourceType", "diyCardScene", "diyCardScene", Map.of("content", PRIVATE))));
            first.event(RuntimeEvent.metadata(run.id(), "session", Map.of("sourceType", "agent.refusal",
                    "code", PRIVATE, "reason", PRIVATE, "userMessage", PRIVATE)));
            first.finish(SignalType.ON_COMPLETE);
            var retry = recovered.recorder.begin(context, TARGET, first);
            retry.error(new IllegalArgumentException(PRIVATE));
            retry.finish(SignalType.ON_ERROR);

            await(() -> receiver.span(retry.id()) != null);
            var span = receiver.span(first.id());
            assertThat(span.path("traceId").asText()).isEqualTo(context.traceId());
            assertThat(span.path("parentSpanId").asText()).isEqualTo(context.rootSpanId());
            assertThat(receiver.span(context.rootSpanId()).path("name").asText()).isEqualTo("chat.turn");
            assertThat(span.path("name").asText()).isEqualTo("DOMAIN_AGENT/QUERY");
            assertThat(value(span, "outcome")).isEqualTo("REJECTED");
            assertThat(value(span, "durationMs")).isEqualTo("12");
            assertThat(value(span, "firstFrameMs")).isEqualTo("12");
            assertThat(value(receiver.span(retry.id()), "retryOf")).isEqualTo(first.id());
            assertThat(receiver.bodies).allSatisfy(body -> assertThat(body)
                    .doesNotContain(PRIVATE, "langfuse.observation.input", "langfuse.observation.output", "Cookie"));
            assertThat(receiver.paths).containsOnly("/api/public/otel/v1/traces");
            assertThat(receiver.auth).containsOnly("Bearer test-key/test-project/4");
            await(() -> recovered.calls.stream().anyMatch(s -> s.finishedAt() != null && first.id().equals(s.observationId())));
            assertThat(recovered.calls.stream().filter(s -> first.id().equals(s.observationId()) && s.finishedAt() != null)
                    .findFirst().orElseThrow().rejectMessage()).isEqualTo(retain ? PRIVATE : null);
        }
    }

    @Test
    void skipsIncompatibleIdsAndRollbackWithoutAffectingOtherCallsOrLocalWrites() {
        var ids = spy(new OpenTelemetryObservationIdGenerator());
        try (var receiver = new Receiver(200); var exporter = receiver.exporter(); var f = fixture(ids, exporter)) {
            doReturn("turn_0123456789abcdef0123456789abcdef").doCallRealMethod().when(ids).newTurnTraceId();
            var old = f.start("legacy");
            var oldCall = f.recorder.begin(f.turns.context(old.id()), TARGET);
            oldCall.finish(SignalType.ON_COMPLETE);
            var run = f.start("mixed");
            var turn = f.turns.context(run.id());
            var valid = f.recorder.begin(turn, TARGET);
            valid.finish(SignalType.ON_COMPLETE);
            doReturn("enterprise-span").doCallRealMethod().when(ids).newObservationId();
            var invalid = f.recorder.begin(turn, TARGET);
            invalid.finish(SignalType.ON_COMPLETE);
            new TransactionTemplate(f.transactions).executeWithoutResult(tx -> {
                f.turns.committed(run.failed(5), PRIVATE);
                tx.setRollbackOnly();
            });
            var last = f.recorder.begin(turn, TARGET);
            last.finish(SignalType.ON_COMPLETE);
            await(() -> receiver.span(last.id()) != null);
            assertThat(receiver.span(valid.id())).isNotNull();
            assertThat(receiver.span(oldCall.id())).isNull();
            assertThat(receiver.span(invalid.id())).isNull();
            assertThat(receiver.span(last.id()).has("parentSpanId")).isFalse();
            assertThat(receiver.bodies).allSatisfy(b -> assertThat(b).doesNotContain("chat.run/FAILED", "enterprise-span"));
            await(() -> f.calls.stream().anyMatch(s -> s.observationId().equals(invalid.id()) && s.finishedAt() != null));
        }
    }

    @Test
    void generatorFailuresAreLocalToTheAffectedScopeAndInvalidHeadersNeverEscape() {
        var ids = spy(new OpenTelemetryObservationIdGenerator());
        doThrow(new IllegalStateException(PRIVATE)).doReturn("Enterprise-1").when(ids).newTurnTraceId();
        doReturn("bad\r\nheader").doReturn("00042").when(ids).newObservationId();
        try (var f = fixture(ids, null)) {
            assertThat(f.start("failed").metadata()).doesNotContainKey(ObservationMetadata.KEY);
            var run = f.start("ok");
            var context = f.turns.context(run.id());
            assertThat(context.traceId()).isEqualTo("Enterprise-1");
            var headers = new HttpHeaders();
            f.recorder.begin(context, TARGET).headers(headers);
            assertThat(headers).isEmpty();
            f.recorder.begin(context, TARGET).headers(headers);
            assertThat(headers.getFirst("X-Observation-Id")).isEqualTo("00042");
            assertThat(headers.getFirst("X-Trace-Id")).isEqualTo("Enterprise-1");
        }
    }

    @Test
    void endpointFailureIsDiagnosedAndDoesNotBlockTheLocalWriter() {
        try (var receiver = new Receiver(503); var exporter = receiver.exporter();
             var f = fixture(new OpenTelemetryObservationIdGenerator(), exporter)) {
            var run = f.start("run");
            f.turns.committed(run.failed(1), PRIVATE);
            await(() -> f.traces.stream().anyMatch(s -> "FAILED".equals(s.status())));
            await(() -> receiver.meters.find("financeex.observation.dropped").tag("reason", "export_http").counter() != null);
        }
    }

    @Test
    void closeWakesIdleWorkerWithoutSendingAPlaceholder() throws InterruptedException {
        try (var receiver = new Receiver(200); var exporter = receiver.exporter()) {
            var worker = (Thread) ReflectionTestUtils.getField(exporter, "worker");
            await(() -> worker.getState() == Thread.State.WAITING);
            exporter.close();
            exporter.close();
            assertThat(worker.join(Duration.ofSeconds(2))).isTrue();
            assertThat(receiver.bodies).isEmpty();
            assertThat(receiver.meters.find("financeex.observation.dropped").counters()).isEmpty();
        }
    }

    @Test
    void closeCancelsStalledExportAndDiscardsQueueWithoutReportingHttpFailure() throws InterruptedException {
        try (var receiver = new Receiver(200, Mono.never()); var exporter = receiver.exporter();
             var f = fixture(new OpenTelemetryObservationIdGenerator(), exporter)) {
            var worker = (Thread) ReflectionTestUtils.getField(exporter, "worker");
            f.start("stalled");
            await(() -> !receiver.bodies.isEmpty() && !f.traces.isEmpty());
            var snapshot = f.traces.getFirst();
            for (int i = 0; i < 600; i++) {
                exporter.stage(snapshot, f.ids.newObservationId(), null);
            }
            var rejected = receiver.meters.counter("financeex.observation.dropped", "reason", "export_queue");
            double beforeClose = rejected.count();
            assertThat(beforeClose).isPositive();
            exporter.close();
            assertThat(worker.join(Duration.ofSeconds(2))).isTrue();
            exporter.stage(snapshot, f.ids.newObservationId(), null);
            assertThat(receiver.bodies).hasSize(1);
            assertThat(receiver.meters.find("financeex.observation.dropped").tag("reason", "export_http").counter())
                    .isNull();
            assertThat(rejected.count()).isEqualTo(beforeClose + 1);
        }
    }

    @Test
    void stalledReceiverOnlyFillsItsOwnBoundedQueue() {
        var gate = Sinks.<Void>empty();
        try (var receiver = new Receiver(200, gate.asMono()); var exporter = receiver.exporter();
             var f = fixture(new OpenTelemetryObservationIdGenerator(), exporter)) {
            var run = f.start("busy");
            await(() -> !receiver.bodies.isEmpty());
            await(() -> !f.traces.isEmpty());
            var snapshot = f.traces.getFirst();
            for (int i = 0; i < 600; i++) {
                exporter.stage(snapshot, f.ids.newObservationId(), null);
            }
            assertThat(receiver.meters.counter("financeex.observation.dropped", "reason", "export_queue").count())
                    .isGreaterThan(0);
            f.turns.committed(run.failed(1), PRIVATE);
            await(() -> f.traces.stream().anyMatch(s -> "FAILED".equals(s.status())));
            gate.tryEmitEmpty();
        }
    }

    private static ObservationTestFixture fixture(ObservationIdGenerator ids, LangfuseObservationExporter exporter) {
        return new ObservationTestFixture(true, new DefaultFirstBusinessFrameClassifier(), ids, exporter);
    }

    private static String value(JsonNode span, String key) {
        for (var attr : span.required("attributes")) {
            if (attr.path("key").asText().equals("langfuse.observation.metadata." + key)) {
                return attr.required("value").required("stringValue").asText();
            }
        }
        return null;
    }

    private static final class Receiver implements AutoCloseable {
        final List<String> bodies = new CopyOnWriteArrayList<>();
        final List<String> paths = new CopyOnWriteArrayList<>();
        final List<String> auth = new CopyOnWriteArrayList<>();
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ObjectMapper mapper = new ObjectMapper();
        final DisposableServer server;
        Receiver(int status) { this(status, Mono.empty()); }
        Receiver(int status, Mono<Void> gate) {
            server = HttpServer.create().host("127.0.0.1").port(0).handle((req, res) ->
                    req.receive().aggregate().asString().flatMap(body -> {
                        paths.add(req.uri());
                        auth.add(req.requestHeaders().get("Authorization") + "/" + req.requestHeaders().get("langfuse-project-id")
                                + "/" + req.requestHeaders().get("x-langfuse-ingestion-version"));
                        bodies.add(body);
                        return gate.then(Mono.defer(() -> res.status(status).header("content-type", "application/json")
                                .sendString(Mono.just("{}")).then()));
                    })).bindNow();
        }
        LangfuseObservationExporter exporter() { return exporter(null); }
        LangfuseObservationExporter exporter(String serviceName) {
            var config = new LangfuseExportProperties();
            config.setServiceName(serviceName);
            config.setBaseUrl(URI.create("http://127.0.0.1:" + server.port()));
            config.setProjectId("test-project");
            config.setSecretKey("test-key");
            return new LangfuseObservationExporter(config, new ObservationDiagnostics(meters));
        }
        JsonNode span(String id) { return find("spanId", id); }
        JsonNode named(String name) { return find("name", name); }
        private JsonNode find(String field, String value) {
            for (String body : bodies) {
                try {
                    for (var span : mapper.readTree(body).at("/resourceSpans/0/scopeSpans/0/spans")) {
                        if (span.path(field).asText().equals(value)) { return span; }
                    }
                } catch (java.io.IOException ex) { throw new AssertionError(ex); }
            }
            return null;
        }
        @Override public void close() { server.disposeNow(); meters.close(); }
    }
}
