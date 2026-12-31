/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;

final class WorkbenchQueryView {
    private final WorkbenchTaskJson json;
    private final Instant now;
    private static final DateTimeFormatter PLAN = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm")
            .withZone(ZoneId.of("Asia/Shanghai"));
    WorkbenchQueryView(WorkbenchTaskJson json, Instant now) {
        this.json = json;
        this.now = now;
    }
    static Instant instant(Object v) {
        if (v instanceof Instant t) return t;
        if (v instanceof java.sql.Timestamp t) return t.toInstant();
        if (v instanceof OffsetDateTime t) return t.toInstant();
        return Instant.parse(v.toString());
    }
    ObjectNode summary(Map<String, Object> r) {
        var item = json.object();
        text(item, r, "task_id", "taskId", "title", "title", "status", "status", "app_id", "appId", "app_name", "appName");
        text(item.putObject("owner"), r, "owner_id", "id", "owner_name", "name");
        text(item.putObject("responsibleAgent"), r, "responsible_agent_name", "name");
        item.put("createdAt", instant(r.get("creation_date")).toString());
        elapsed(item, r, now);
        return item;
    }
    static void cardTask(ObjectNode item, Map<String, Object> r) {
        text(item, r, "task_id", "taskId", "task_title", "taskTitle", "task_status", "taskStatus");
        text(item.putObject("responsibleAgent"), r, "responsible_agent_name", "name");
    }
    static void elapsed(ObjectNode item, Map<String, Object> r, Instant now) {
        if (r.get("started_at") == null) return;
        Instant start = instant(r.get("started_at"));
        Instant end = r.get("finished_at") == null ? now : instant(r.get("finished_at"));
        item.put("elapsedSeconds", Math.max(0, Duration.between(start, end).toSeconds()));
    }
    ObjectNode detail(Map<String, Object> r) {
        var t = summary(r);
        text(t, r, "locale", "locale", "business_code", "businessCode", "status_description", "statusDescription",
                "progress_summary", "progressSummary", "description", "description", "task_version", "taskVersion",
                "assignment_version", "assignmentVersion", "last_feed_seq", "feedSeq", "last_task_output_seq", "lastTaskOutputSeq");
        text(t.putObject("creator"), r, "creator_type", "type", "creator_id", "id", "creator_name", "name");
        json(t, r, "tags_json", "tags", "extensions_json", "extensions");
        names(t, r, "collaborators_json", "collaboratingAgents");
        names(t, r, "executing_agents_json", "executingAgents");
        names(t, r, "skills_json", "recommendedSkills");
        times(t, r);
        return t;
    }
    ObjectNode step(Map<String, Object> r) {
        var item = json.object();
        text(item, r, "step_id", "stepId", "group_id", "groupId", "title", "title", "status", "status",
                "description", "description", "summary", "summary", "status_description", "statusDescription",
                "step_version", "stepVersion", "last_output_seq", "lastOutputSeq");
        item.put("sortOrder", ((Number)r.get("sort_order")).intValue());
        names(item, r, "executing_agents_json", "executingAgents");
        elapsed(item, r, now);
        times(item, r);
        return item;
    }
    private void times(ObjectNode item, Map<String, Object> r) {
        if (r.get("plan_start_at") != null) item.put("plannedStart", PLAN.format(instant(r.get("plan_start_at"))));
        if (r.get("plan_end_at") != null) {
            var end = instant(r.get("plan_end_at"));
            item.put("plannedEnd", PLAN.format(end)).put("remainingSeconds", Duration.between(now, end).toSeconds());
        }
        if (r.get("started_at") != null) item.put("startedAt", instant(r.get("started_at")).toString());
        if (r.get("finished_at") != null && "COMPLETED".equals(r.get("status"))) {
            item.put("completedAt", instant(r.get("finished_at")).toString());
        }
    }
    static void text(ObjectNode out, Map<String, Object> r, String... pairs) {
        for (int i = 0; i < pairs.length; i += 2) {
            if (r.get(pairs[i]) != null) out.put(pairs[i+1], r.get(pairs[i]).toString());
        }
    }
    private void json(ObjectNode out, Map<String, Object> r, String... pairs) {
        for (int i = 0; i < pairs.length; i += 2) {
            if (r.get(pairs[i]) != null) out.set(pairs[i+1], json.parse((String)r.get(pairs[i])));
        }
    }
    private void names(ObjectNode out, Map<String, Object> r, String col, String field) {
        ArrayNode names = out.putArray(field);
        if (r.get(col) == null) return;
        for (var entry : json.parse((String)r.get(col))) {
            if (entry.path("name").isTextual()) names.addObject().put("name", entry.get("name").textValue());
        }
    }
    ObjectNode state(Map<String, Object> row) {
        return WorkbenchPublicState.project(json, row.get("task_version").toString(), (String) row.get("source_event_id"),
                (String) row.get("changes_json"));
    }
}
