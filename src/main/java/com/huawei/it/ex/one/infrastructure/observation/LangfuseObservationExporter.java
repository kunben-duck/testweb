/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.observation;

import com.huawei.it.ex.one.application.config.LangfuseExportProperties;
import com.huawei.it.ex.one.application.integration.observation.ObservationExporter;
import com.huawei.it.ex.one.application.service.observation.ObservationDiagnostics;
import com.huawei.it.ex.one.domain.observation.AgentObservationSnapshot;
import com.huawei.it.ex.one.domain.observation.TurnTraceSnapshot;

import com.fasterxml.jackson.databind.JsonNode;

import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.TraceId;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;

public final class LangfuseObservationExporter implements ObservationExporter, AutoCloseable {
    private static final int BATCH_SIZE = 64;
    private final ArrayBlockingQueue<Map<String, Object>> queue = new ArrayBlockingQueue<>(512);
    private final ObservationDiagnostics diagnostics;
    private final URI endpoint;
    private final Map<String, Object> resource;
    private final WebClient client;
    private final Thread worker;
    private volatile boolean closed;

    public LangfuseObservationExporter(LangfuseExportProperties config, ObservationDiagnostics diagnostics) {
        this.diagnostics = diagnostics;
        endpoint = config.tracesEndpoint();
        resource = Map.of("attributes", List.of(Map.of("key", "service.name",
                "value", Map.of("stringValue", config.getServiceName()))));
        // Dedicated client: never inherit chat cookies, business filters or request headers.
        client = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(HttpClient.create().disableRetry(true).followRedirect(false)))
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + config.getSecretKey())
                .defaultHeader("langfuse-project-id", config.getProjectId())
                .defaultHeader("x-langfuse-ingestion-version", "4")
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(16 * 1024)).build();
        worker = Thread.ofPlatform().name("observation-langfuse-export").daemon()
                .uncaughtExceptionHandler((thread, error) -> diagnostics.dropped("export_worker")).start(this::drain);
    }

    @Override
    public boolean acceptsTraceId(String traceId) { return TraceId.isValid(traceId); }

    @Override
    public boolean acceptsSpanId(String spanId) { return SpanId.isValid(spanId); }

    @Override
    public void stage(TurnTraceSnapshot snapshot, String spanId, String rootSpanId) {
        if (eligible(snapshot.traceId(), spanId)) { offer(LangfuseSpan.stage(snapshot, spanId, rootSpanId)); }
    }

    @Override
    public void call(AgentObservationSnapshot snapshot, String rootSpanId) {
        if (eligible(snapshot.traceId(), snapshot.observationId())) { offer(LangfuseSpan.call(snapshot, rootSpanId)); }
    }

    private boolean eligible(String traceId, String spanId) {
        if (acceptsTraceId(traceId) && acceptsSpanId(spanId)) { return true; }
        diagnostics.dropped("export_id");
        return false;
    }

    private void offer(Map<String, Object> span) {
        if (closed || !queue.offer(span)) { diagnostics.dropped("export_queue"); }
    }

    private void drain() {
        while (!closed) {
            try {
                var batch = new ArrayList<Map<String, Object>>(BATCH_SIZE);
                batch.add(queue.take());
                queue.drainTo(batch, BATCH_SIZE - 1);
                send(batch);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ignored) { diagnostics.dropped("export_http"); }
        }
    }

    private void send(List<Map<String, Object>> spans) {
        var scope = Map.of("scope", Map.of("name", "financeex.chat.observation"), "spans", spans);
        var body = Map.of("resourceSpans", List.of(Map.of("resource", resource, "scopeSpans", List.of(scope))));
        Boolean ok = client.post().uri(endpoint).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                .exchangeToMono(response -> {
                    if (!response.statusCode().is2xxSuccessful()) { return response.releaseBody().thenReturn(false); }
                    return response.bodyToMono(JsonNode.class)
                            .map(json -> json.path("partialSuccess").path("rejectedSpans").asLong() == 0)
                            .switchIfEmpty(Mono.just(true));
                }).block(Duration.ofSeconds(5));
        if (!Boolean.TRUE.equals(ok)) { diagnostics.dropped("export_http"); }
    }

    @Override
    public void close() {
        closed = true;
        worker.interrupt();
        queue.clear();
    }
}
