/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputDisplay;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.Batch;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.Part;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.Range;
import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Both transports consume the same authorized, contiguous range as HTTP catch-up. */
final class WorkbenchOutputViews {
    private final WorkbenchOutputReader db;
    private final WorkbenchTaskJson json;

    WorkbenchOutputViews(WorkbenchOutputReader db, WorkbenchTaskJson json) {
        this.db = db;
        this.json = json;
    }

    private record View(WorkbenchStepCards.Scope scope, String user, WorkbenchStepCards cards) {
        long high() { return scope.step() == null ? scope.task().feedSeq() : scope.step().outputSeq(); }
        String kind() { return scope.step() == null ? "TASK_OUTPUT" : "STEP_OUTPUT"; }
        WorkbenchTaskFault expired() { return new WorkbenchTaskFault(410, "TASK_REFRESH_REQUIRED"); }
    }

    private View view(UserContext user, String id, String stepId) {
        if (user == null || user.tenantId() == null || user.ownerUserId() == null) {
            throw new WorkbenchTaskFault(401, "LOGIN_REQUIRED");
        }
        var task = db.visibleTask(user.tenantId(), user.ownerUserId(), id);
        if (task == null) throw WorkbenchTaskJson.missing();
        var step = stepId == null ? null : db.step(id, stepId);
        if (stepId != null && step == null) throw WorkbenchTaskJson.missing();
        var scope = new WorkbenchStepCards.Scope(user.tenantId(), id, stepId, task, step);
        return new View(scope, user.ownerUserId(), new WorkbenchStepCards(db, json, scope));
    }

    Map<String, ArrayNode> parts(UserContext user, String id, String step, List<String> operations) {
        View v = view(user, id, step);
        if (operations.isEmpty()) return Map.of();
        if (operations.size() > 200) throw WorkbenchTaskJson.bad("pagination");
        var result = new LinkedHashMap<String, ArrayNode>();
        for (Part p : db.parts(id, step, operations)) {
            var safe = part(p, v);
            if (safe != null) result.computeIfAbsent(p.operationId(), ignored -> json.array()).add(safe);
        }
        return result;
    }

    List<WorkbenchPublicOutputReader.Event> range(UserContext user, String id, String step, long after, long through) {
        View v = view(user, id, step);
        if (after < 0 || through < after || through - after > 200) throw WorkbenchTaskJson.bad("range");
        if (through > v.high()) throw v.expired();
        if (through == after) return List.of();
        var range = new Range(id, step, after, through, Instant.now());
        var events = new TreeMap<Long, ObjectNode>();
        for (Batch b : db.outputRange(range)) addBatch(range, b, v, events);
        if (step != null && events.size() != through - after) throw v.expired();
        return events.entrySet().stream().map(e -> new WorkbenchPublicOutputReader.Event(e.getKey(), e.getValue())).toList();
    }

    private ObjectNode part(Part row, View v) {
        var payload = json.read(row.payloadJson());
        boolean card = WorkbenchStepCards.TYPE.equals(row.sourceType()) || isStepCard(payload) || cardControl(payload);
        if (card) {
            if (!"CARD".equals(row.partType()) || !WorkbenchStepCards.TYPE.equals(row.sourceType()) || !isStepCard(payload)) return null;
            payload = v.cards().project(row.operationId(), payload, v.user());
            if (payload == null) return null;
        }
        var result = json.object().put("partType", row.partType()).put("sourceType", row.sourceType())
                .put("partOrder", row.partOrder()).put("status", row.status()).put("channel", row.channel())
                .put("displayHint", row.displayHint()).put("visible", row.visible());
        result.put("contentText", card ? null : row.contentText()).put("title", card ? payload.path("title").textValue() : row.title());
        return result.set("payload", payload);
    }

    private void addBatch(Range range, Batch b, View v, Map<Long, ObjectNode> events) {
        if (b.lastOffset() <= range.after() || b.firstOffset() > range.through()) return;
        if (b.eventsJson() == null) throw v.expired();
        JsonNode array = json.parse(b.eventsJson());
        if (!array.isArray() || array.size() != b.lastOutput() - b.firstOutput() + 1
                || array.size() != b.lastOffset() - b.firstOffset() + 1) throw v.expired();
        for (int i = 0; i < array.size(); i++) {
            long offset = b.firstOffset() + i;
            if (offset <= range.after() || offset > range.through()) continue;
            var event = array.get(i);
            String seq = Long.toString(b.firstOutput() + i);
            if (!seq.equals(event.path("outputSeq").textValue()) || !b.operationId().equals(event.path("operationId").textValue())) {
                throw v.expired();
            }
            if (events.putIfAbsent(offset, publicOutput(v, event, b.operationId(), seq)) != null) throw v.expired();
        }
    }

    private ObjectNode publicOutput(View v, JsonNode event, String op, String seq) {
        var result = json.object().put("kind", v.kind()).put("outputSeq", seq);
        var payload = event.path("payload");
        if (!payload.isObject() || !WorkbenchOutputDisplay.PUBLIC_EVENTS.contains(event.path("type").asText())) return result.put("refresh", true);
        if (isStepCard(payload) || cardControl(payload)) {
            if (!isStepCard(payload) || !seq.equals(payload.path("outputSeq").textValue())) return result.put("refresh", true);
            var safe = v.cards().project(op, payload, v.user());
            if (safe == null || !"runtime.card".equals(event.path("type").textValue())) return result.put("refresh", true);
            payload = safe;
        }
        result.put("operationId", op).put("type", event.path("type").asText()).set("payload", payload);
        return result;
    }

    private static boolean cardControl(JsonNode p) {
        return p.has("visibleUserIds") || p.has("waitEventId") || p.has("_taskVersion") || p.has("cardId") && p.has("purpose");
    }
    private static boolean isStepCard(JsonNode p) { return WorkbenchStepCards.TYPE.equals(p.path("sourceType").textValue()); }
}
