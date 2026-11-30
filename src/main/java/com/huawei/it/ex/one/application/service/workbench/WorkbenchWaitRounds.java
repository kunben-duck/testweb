/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;

/** Resolve all waiting steps together; stop at their latest transition, never inspect Parts. */
final class WorkbenchWaitRounds {
    private static final int BATCH = 32;
    private WorkbenchWaitRounds() { }

    static void populate(String taskId, Map<String, ObjectNode> pending, WorkbenchQueryReadPort db, WorkbenchTaskJson json) {
        var key = WorkbenchTaskJson.args("taskId", taskId, "take", BATCH);
        while (!pending.isEmpty()) {
            var rows = db.previousStates(key);
            for (var row : rows) {
                String eventId = (String)row.get("source_event_id");
                JsonNode changes = json.parse((String)row.get("changes_json"));
                for (int i = changes.size() - 1; i >= 0; i--) resolve(changes.get(i), eventId, pending);
                if (pending.isEmpty()) return;
            }
            if (rows.size() < BATCH) return;
            key.put("beforeVersion", rows.getLast().get("task_version"));
        }
    }

    private static void resolve(JsonNode change, String eventId, Map<String, ObjectNode> pending) {
        String stepId = change.path("objectId").textValue();
        if (!pending.containsKey(stepId) || !WorkbenchPublicState.stepUpdate(change)) return;
        if (WorkbenchPublicState.enteredWait(change, eventId)) {
            pending.remove(stepId).put("waitEventId", eventId);
        } else if (change.path("data").hasNonNull("status") && !"WAITING_HUMAN".equals(change.at("/data/status").textValue())) {
            pending.remove(stepId);
        }
    }
}
