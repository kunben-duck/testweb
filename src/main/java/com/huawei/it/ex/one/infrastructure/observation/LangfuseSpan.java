/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.observation;

import com.huawei.it.ex.one.domain.observation.AgentObservationSnapshot;
import com.huawei.it.ex.one.domain.observation.TurnTraceSnapshot;

import io.opentelemetry.api.trace.SpanId;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** OTLP/JSON allowlist. Only the projected object crosses into the export queue. */
final class LangfuseSpan {
    private static final Set<String> AGENTS = Set.of("INTENT", "DOMAIN_AGENT", "RELAY");
    private static final Set<String> MODES = Set.of("DELEGATE", "DOMAIN_EXPERT");
    private static final Set<String> OPERATIONS = Set.of("RECOGNIZE", "QUERY", "INTERACTION_RESPONSE", "STOP", "ASYNC_CALLBACK");
    private static final Set<String> STAGES = Set.of("STARTED", "RUNNING", "WAITING_USER", "ASYNC_WAITING",
            "COMPLETED", "FAILED", "CANCELLED");
    private static final Set<String> OUTCOMES = Set.of("REJECTED", "WAITING_USER", "ASYNC_ACCEPTED", "COMPLETED",
            "ERROR", "TIMEOUT", "CANCELLED", "STREAM_ENDED", "STOP_ACCEPTED", "CALLBACK_APPLIED", "CALLBACK_IGNORED");
    private static final String META = "langfuse.observation.metadata.";

    private final Map<String, Object> span = new LinkedHashMap<>();
    private final List<Map<String, Object>> attributes = new ArrayList<>();

    private LangfuseSpan(String traceId, String spanId, String parentId) {
        span.put("traceId", traceId);
        span.put("spanId", spanId);
        if (SpanId.isValid(parentId) && !spanId.equals(parentId)) { span.put("parentSpanId", parentId); }
        span.put("attributes", attributes);
        attr("langfuse.trace.name", "chat.turn");
    }

    static Map<String, Object> call(AgentObservationSnapshot s, String root) {
        String agent = known(AGENTS, s.agentType());
        String operation = known(OPERATIONS, s.operation());
        String result = known(OUTCOMES, s.outcome());
        var out = new LangfuseSpan(s.traceId(), s.observationId(), s.parentObservationId() == null ? root : s.parentObservationId());
        out.span.put("name", agent + "/" + operation);
        out.times(s.startedAt(), s.finishedAt());
        out.attr("langfuse.observation.type", "span");
        out.attr(META + "operation", operation);
        if (s.agentMode() != null) { out.attr(META + "mode", known(MODES, s.agentMode())); }
        out.attr(META + "attempt", s.attemptNo());
        if (SpanId.isValid(s.retryOfObservationId())) { out.attr(META + "retryOf", s.retryOfObservationId()); }
        out.result(result, s.durationMs(), s.firstBusinessFrameLatencyMs());
        return out.span;
    }

    static Map<String, Object> stage(TurnTraceSnapshot s, String spanId, String parentId) {
        var out = new LangfuseSpan(s.traceId(), spanId, parentId);
        String stage = known(STAGES, s.status());
        out.span.put("name", s.stateVersion() == 0 ? "chat.turn" : "chat.run/" + stage);
        Instant time = s.finishedAt() == null ? s.updatedAt() : s.finishedAt();
        out.times(s.stateVersion() == 0 ? s.startedAt() : time, time);
        out.attr("langfuse.observation.type", s.stateVersion() == 0 ? "chain" : "event");
        out.attr(META + "runOrdinal", s.currentRunOrdinal());
        out.attr(META + "stageVersion", s.stateVersion());
        out.attr(META + "refusal", s.isRefusal());
        out.result(stage, s.durationMs(), s.firstBusinessFrameLatencyMs());
        return out.span;
    }

    private void result(String result, Long duration, Long firstFrame) {
        attr("langfuse.observation.status_message", result);
        attr(META + "outcome", result);
        attr(META + "durationMs", duration);
        attr(META + "firstFrameMs", firstFrame);
        if ("ERROR".equals(result) || "FAILED".equals(result) || "TIMEOUT".equals(result)) {
            span.put("status", Map.of("code", 2));
        }
    }

    private void times(Instant start, Instant end) {
        span.put("startTimeUnixNano", nanos(start));
        span.put("endTimeUnixNano", nanos(end.isBefore(start) ? start : end));
    }

    private static String nanos(Instant time) {
        return Long.toString(Math.addExact(Math.multiplyExact(time.getEpochSecond(), 1_000_000_000L), time.getNano()));
    }

    private void attr(String key, Object safeValue) {
        if (safeValue != null) {
            attributes.add(Map.of("key", key, "value", Map.of("stringValue", safeValue.toString())));
        }
    }

    private static String known(Set<String> allowed, String value) {
        return value != null && allowed.contains(value) ? value : "UNKNOWN";
    }
}
