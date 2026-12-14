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
import reactor.core.publisher.Sinks;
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
    private static final Map<String, Object> STOP = Map.of();
    private final Object lifecycle = new Object();
    private final Sinks.Empty<Void> stopSending = Sinks.empty();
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
                .uncaughtExceptionHandler((thread, error) -> diagnostics.dropped("export_worker")).unstarted(this::drain);
        worker.start();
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
        synchronized (lifecycle) {
            if (!closed && queue.offer(span)) { return; }
        }
        diagnostics.dropped("export_queue");
    }

    private void drain() {
        while (true) {
            try {
                var first = queue.take();
                if (first == STOP) { return; }
                var batch = new ArrayList<Map<String, Object>>(BATCH_SIZE);
                batch.add(first);
                queue.drainTo(batch, BATCH_SIZE - 1);
                // close 可能在 take 和 drainTo 之间放入 STOP，不能把它作为 span 发送。
                if (closed) { return; }
                send(batch);
            } catch (InterruptedException interrupted) {
                // 这里是独立线程的最外层；意外中断时停止接收任务并结束线程。
                close();
                diagnostics.dropped("export_worker");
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
                })
                .takeUntilOther(stopSending.asMono())
                .block(Duration.ofSeconds(5));
        // HTTP 空响应已在上面转为 true；因关闭取消等待时 block 返回 null。
        if (Boolean.FALSE.equals(ok)) { diagnostics.dropped("export_http"); }
    }

    @Override
    public void close() {
        synchronized (lifecycle) {
            if (closed) { return; }
            closed = true;
            queue.clear();
            if (Thread.currentThread() != worker) { queue.add(STOP); }
        }
        // 不在锁内调用 Reactor 的取消回调。
        stopSending.tryEmitEmpty();
    }
}
