/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.args;

import com.huawei.it.ex.one.application.port.workbench.WorkbenchCreationAuditContributor;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchTaskRepository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

@Component
public class WorkbenchTaskLedger {
    private final WorkbenchTaskRepository store;
    private final WorkbenchTaskSignals signals;
    private final WorkbenchTaskJson json;
    private WorkbenchCreationAuditContributor creationAudit;

    @Autowired(required = false)
    void setCreationAudit(WorkbenchCreationAuditContributor creationAudit) {
        this.creationAudit = creationAudit;
    }

    public WorkbenchTaskLedger(WorkbenchTaskRepository store, WorkbenchTaskSignals signals, WorkbenchTaskJson json) {
        this.store = store;
        this.signals = signals;
        this.json = json;
    }

    record Event(String id, String fingerprint, JsonNode changes, ObjectNode ack) {
    }

    void record(Map<String, Object> task, Event event, String actor, String actorType, String action) {
        var now = task.get("last_update_date");
        String taskId = (String) task.get("task_id");
        store.insertEvent(args("task_id", taskId, "task_version", task.get("task_version"), "feed_seq",
                task.get("last_feed_seq"), "source_event_id", event.id(), "payload_hash", event.fingerprint(),
                "changes_json", event.changes().toString(), "ack_json", event.ack().toString(), "creation_date", now,
                "last_update_date", now));
        ObjectNode detail = json.object();
        if ("APPLY_CHANGES".equals(action)) {
            detail.put("count", event.changes().size());
        } else {
            detail.put("channel", (String) task.get("channel"));
            if (creationAudit != null && "CREATE".equals(action)) {
                creationAudit.contribute(task, detail);
            }
        }
        store.audit(args("audit_id", WorkbenchTaskJson.newId("audit"), "task_id", taskId, "actor_type", actorType,
                "actor_id", actor, "object_type", "TASK", "object_id", taskId, "action", action, "source_id",
                event.id(), "outcome", "APPLIED", "detail_json", detail.toString(), "creation_date", now,
                "last_update_date", now));
        signals.changed(taskId, null);
    }

    void refreshCards(String taskId, JsonNode changes, Set<String> reorderedGroups) {
        refreshGroups(taskId, changes, reorderedGroups);
        var steps = new LinkedHashSet<String>();
        for (var change : changes) {
            String type = change.path("type").asText();
            var data = change.path("data");
            if (affectsTaskCards(type, data)) {
                signals.cardsChanged(taskId, null, null, null);
                return;
            }
            if (type.startsWith("step.") && (data.has("status")
                    || data.has("executingAgents") || "step.removed".equals(type)
                    || "step.card_handled".equals(type))) {
                steps.add(data.path("stepId").asText());
            }
        }
        steps.forEach(step -> signals.cardsChanged(taskId, step, null, null));
    }

    // Collect the whole batch first: a task-level change can precede the group's final summary.
    private void refreshGroups(String taskId, JsonNode changes, Set<String> reorderedGroups) {
        var summaries = new LinkedHashSet<String>();
        // A step move may change the first step in both groups without changing either summary.
        var refresh = new LinkedHashSet<>(reorderedGroups);
        boolean refreshAll = false;
        for (var change : changes) {
            var data = change.path("data");
            switch (change.path("type").asText()) {
                case "group.upsert" -> {
                    String group = data.path("groupId").asText();
                    if (data.has("summary") || data.has("title")) refresh.add(group);
                    if (data.hasNonNull("summary")) summaries.add(group);
                }
                case "group.removed" -> refresh.add(data.path("groupId").asText());
                case "task.updated" -> refreshAll |= data.has("owner") || data.has("participants");
                case "task.deleted" -> refreshAll = true;
                default -> { }
            }
        }
        if (refreshAll || !refresh.isEmpty()) {
            signals.groupsChanged(new WorkbenchTaskSignals.GroupChange(taskId, summaries, refresh, refreshAll));
        }
    }

    private static boolean affectsTaskCards(String type, JsonNode data) {
        if (!"task.updated".equals(type)) return "task.assigned".equals(type) || "task.deleted".equals(type);
        String status = data.path("status").asText();
        return data.has("participants") || data.has("owner") || "COMPLETED".equals(status) || "TERMINATED".equals(status);
    }

    ObjectNode replay(Map<String, Object> row, String hash, String code) {
        if (!hash.equals(row.get("payload_hash"))) {
            throw WorkbenchTaskJson.conflict(code);
        }
        return json.read((String) row.get("ack_json"));
    }

    void replaceMembers(Map<String, Object> task, JsonNode people) {
        var existing = new HashMap<String, String>();
        store.members(task).forEach(r -> existing.put((String) r.get("user_id"), (String) r.get("display_name")));
        var key = args("task_id", task.get("task_id"), "tenant_id", task.get("tenant_id"), "creation_date",
                task.get("last_update_date"), "last_update_date", task.get("last_update_date"));
        for (JsonNode person : people) {
            String user = person.path("id").textValue();
            String name = person.path("name").textValue();
            if (!name.equals(existing.remove(user))) {
                key.put("user_id", user);
                key.put("display_name", name);
                store.saveMember(key);
            }
        }
        existing.keySet().forEach(user -> {
            key.put("user_id", user);
            store.deleteMember(key);
        });
    }
}
