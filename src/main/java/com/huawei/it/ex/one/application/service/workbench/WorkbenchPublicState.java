/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Set;

/** Single public projection for state events in task queries and output replay. */
final class WorkbenchPublicState {
    private static final Set<String> TYPES = Set.of("task.created", "task.updated", "task.assigned", "task.deleted",
            "group.upsert", "group.removed", "step.upsert", "step.updated", "step.removed", "step.card_handled");
    private static final Set<String> TEXT = Set.of("title", "groupId", "stepId", "status", "statusDescription",
            "description", "summary", "progressSummary", "plannedStart", "plannedEnd", "businessCode");
    private WorkbenchPublicState() { }

    static boolean stepUpdate(JsonNode change) {
        String type = change.path("type").textValue();
        return "step.upsert".equals(type) || "step.updated".equals(type);
    }

    static boolean enteredWait(JsonNode change, String eventId) {
        JsonNode data = change.path("data");
        return stepUpdate(change) && eventId != null && "WAITING_HUMAN".equals(data.path("status").textValue())
                && eventId.equals(data.path("waitEventId").textValue());
    }

    static ObjectNode project(WorkbenchTaskJson json, String version, String eventId, String stored) {
        var event = json.object().put("kind", "STATE_CHANGE").put("taskVersion", version);
        var changes = event.putArray("changes");
        for (var raw : json.parse(stored)) {
            String type = raw.path("type").asText();
            if (!TYPES.contains(type)) {
                event.put("refresh", true);
                continue;
            }
            var change = changes.addObject().put("type", type);
            if (raw.path("objectId").isTextual()) change.set("objectId", raw.get("objectId"));
            if ("step.card_handled".equals(type)) {
                change.put("refresh", true);
                continue;
            }
            if (raw.path("refresh").isBoolean() && raw.get("refresh").booleanValue()) change.put("refresh", true);
            if (stepUpdate(raw) && raw.path("executorsChanged").isBoolean() && raw.get("executorsChanged").booleanValue()) {
                change.put("executorsChanged", true);
            }
            var data = json.object();
            if (enteredWait(raw, eventId)) data.put("waitEventId", eventId);
            raw.path("data").fields().forEachRemaining(e -> {
                String key = e.getKey();
                if (scalar(key, e.getValue())) data.set(key, e.getValue());
                else if (!"waitEventId".equals(key)) change.put("refresh", true);
            });
            if (!data.isEmpty()) change.set("data", data);
        }
        return event;
    }

    private static boolean scalar(String key, JsonNode value) {
        if ("sortOrder".equals(key)) return value.isIntegralNumber();
        return TEXT.contains(key) && (value.isTextual() || value.isNull());
    }
}
