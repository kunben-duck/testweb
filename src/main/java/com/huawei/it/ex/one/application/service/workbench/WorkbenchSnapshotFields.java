/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.huawei.it.ex.one.domain.workbench.WorkbenchStatus;
import com.huawei.it.ex.one.domain.workbench.WorkbenchStep;
import com.huawei.it.ex.one.domain.workbench.WorkbenchTask;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

final class WorkbenchSnapshotFields {
    private WorkbenchSnapshotFields() {
    }

    static void patchTask(Map<String, Object> row, JsonNode patch) {
        text(row, patch, "title", "title", 300);
        nullableText(row, patch, "description", "description", 1000);
        nullableText(row, patch, "businessCode", "business_code", 128);
        nullableText(row, patch, "progressSummary", "progress_summary", 1000);
        nullableText(row, patch, "statusDescription", "status_description", 8192);
        text(row, patch, "agentExecutionStatus", "agent_execution_status", 128);
        if (patch.has("owner")) {
            identity(row, patch.get("owner"), "owner");
        }
        namedList(row, patch, "executingAgents", "executing_agents_json");
        namedList(row, patch, "collaboratingAgents", "collaborators_json");
        namedList(row, patch, "recommendedSkills", "skills_json");
        object(row, patch, "taskContext", "context_json", true);
        object(row, patch, "extensions", "extensions_json", false);
        if (patch.has("tags")) {
            tags(row, patch);
        }
        schedule(row, patch);
    }

    static void patchSummary(Map<String, Object> row, JsonNode patch) {
        nullableText(row, patch, "summary", "summary", 65536);
    }

    static void patchStep(Map<String, Object> row, JsonNode patch) {
        text(row, patch, "title", "title", 100);
        nullableText(row, patch, "description", "description", 8192);
        nullableText(row, patch, "statusDescription", "status_description", 8192);
        patchSummary(row, patch);
        if (patch.has("groupId")) {
            row.put("group_id", patch.hasNonNull("groupId") ? WorkbenchTaskJson.id(patch, "groupId") : null);
        }
        namedList(row, patch, "executingAgents", "executing_agents_json");
        if (patch.has("sortOrder")) {
            row.put("sort_order", order(patch));
        }
        schedule(row, patch);
    }

    static WorkbenchTask task(Map<String, Object> row) {
        return new WorkbenchTask((String) row.get("owner_id"), (String) row.get("responsible_agent_id"),
                status((String) row.get("status")), number(row, "task_version"), number(row, "assignment_version"));
    }

    static WorkbenchStep step(Map<String, Object> row, WorkbenchTaskJson json) {
        Set<String> executors = new HashSet<>();
        json.parse((String) row.get("executing_agents_json")).forEach(a -> executors.add(a.path("id").textValue()));
        return new WorkbenchStep(status((String) row.get("status")), executors,
                number(row, "executor_assignment_version"));
    }

    static WorkbenchStatus status(String value) {
        try {
            return WorkbenchStatus.valueOf(value);
        } catch (IllegalArgumentException ex) {
            throw WorkbenchTaskJson.bad("status");
        }
    }

    static void transition(Map<String, Object> row, JsonNode patch, boolean step, Instant now, boolean relaxedWorkflow) {
        if (!patch.has("status")) {
            return;
        }
        var next = status(WorkbenchTaskJson.text(patch, "status", 32));
        String stored = (String) row.get("status");
        WorkbenchStatus previous = stored == null ? null : status(stored);
        if (previous == null) {
            if (next != WorkbenchStatus.PENDING && !(step && (relaxedWorkflow || next == WorkbenchStatus.RUNNING))) {
                throw WorkbenchTaskJson.bad("INITIAL_STATUS");
            }
        } else {
            boolean mayJump = relaxedWorkflow && !previous.settled() && (step || next != WorkbenchStatus.SKIPPED);
            if (!mayJump && !previous.allows(next, step)) {
                throw WorkbenchTaskJson.conflict("INVALID_TRANSITION");
            }
        }
        row.put("status", next.name());
        boolean startedByJump = relaxedWorkflow && previous != next && switch (next) {
            case WAITING_HUMAN, PAUSED, FAILED, COMPLETED -> true;
            default -> false;
        };
        if (next == WorkbenchStatus.RUNNING || startedByJump) {
            row.putIfAbsent("started_at", now);
        }
        if (next.settled()) {
            row.putIfAbsent("finished_at", now);
        }
    }

    static void identity(Map<String, Object> row, JsonNode actor, String prefix) {
        WorkbenchTaskJson.only(actor, Set.of("id", "name"));
        row.put(prefix + "_id", WorkbenchTaskJson.id(actor, "id"));
        row.put(prefix + "_name", WorkbenchTaskJson.text(actor, "name", 256));
    }

    static void names(JsonNode patch, String key) {
        Set<String> seen = new HashSet<>();
        for (JsonNode n : WorkbenchTaskJson.items(patch, key, 128)) {
            WorkbenchTaskJson.only(n, Set.of("id", "name"));
            WorkbenchTaskJson.text(n, "name", 256);
            if (!seen.add(WorkbenchTaskJson.id(n, "id"))) {
                throw WorkbenchTaskJson.bad(key);
            }
        }
    }

    static long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    static int order(JsonNode value) {
        JsonNode order = value.path("sortOrder");
        if (!order.isIntegralNumber() || !order.canConvertToInt() || order.intValue() < 0) {
            throw WorkbenchTaskJson.bad("sortOrder");
        }
        return order.intValue();
    }

    private static void namedList(Map<String, Object> row, JsonNode patch, String key, String column) {
        if (!patch.has(key)) {
            return;
        }
        names(patch, key);
        row.put(column, patch.path(key).toString());
    }

    private static void tags(Map<String, Object> row, JsonNode data) {
        var tags = WorkbenchTaskJson.items(data, "tags", 128).deepCopy();
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode item : tags) {
            if (!item.isTextual() || item.textValue().isBlank()) {
                throw WorkbenchTaskJson.bad("tags");
            }
            seen.add(item.textValue());
        }
        tags.removeAll();
        seen.forEach(tags::add);
        row.put("tags_json", tags.toString());
    }

    private static void object(Map<String, Object> row, JsonNode patch, String key, String column, boolean nullable) {
        if (!patch.has(key)) {
            return;
        }
        JsonNode value = patch.get(key);
        if (!value.isObject() && !(nullable && value.isNull())) {
            throw WorkbenchTaskJson.bad(key);
        }
        row.put(column, value.isNull() ? null : value.toString());
    }

    static void text(Map<String, Object> row, JsonNode patch, String key, String column, int max) {
        if (patch.has(key)) {
            row.put(column, WorkbenchTaskJson.text(patch, key, max));
        }
    }

    private static void nullableText(Map<String, Object> row, JsonNode patch, String key, String column, int max) {
        if (patch.has(key)) {
            row.put(column, patch.get(key).isNull() ? null : WorkbenchTaskJson.text(patch, key, max));
        }
    }

    private static void schedule(Map<String, Object> row, JsonNode patch) {
        date(row, patch, "plannedStart", "plan_start_at");
        date(row, patch, "plannedEnd", "plan_end_at");
        Instant start = instant(row.get("plan_start_at"));
        Instant end = instant(row.get("plan_end_at"));
        if (start != null && end != null && start.isAfter(end)) {
            throw WorkbenchTaskJson.bad("PLAN_INTERVAL");
        }
    }

    static Instant instant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Instant i) {
            return i;
        }
        if (value instanceof OffsetDateTime o) {
            return o.toInstant();
        }
        if (value instanceof java.util.Date d) {
            return d.toInstant();
        }
        return Instant.parse(value.toString());
    }

    private static void date(Map<String, Object> row, JsonNode patch, String key, String column) {
        if (patch.has(key)) {
            row.put(column, patch.hasNonNull(key) ? WorkbenchTaskPlanTime.instant(patch.get(key)) : null);
        }
    }
}
