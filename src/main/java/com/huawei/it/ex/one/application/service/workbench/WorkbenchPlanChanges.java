/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.args;

import com.huawei.it.ex.one.application.port.workbench.WorkbenchTaskRepository;
import com.huawei.it.ex.one.domain.workbench.WorkbenchChangeKind;
import com.huawei.it.ex.one.domain.workbench.WorkbenchPlan;
import com.huawei.it.ex.one.domain.workbench.WorkbenchStep;
import com.huawei.it.ex.one.domain.workbench.WorkbenchTask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

@Component
final class WorkbenchPlanChanges {
    record Batch(Map<String, Object> task, String sender, String event, WorkbenchPlan plan, Instant now) {
        String taskId() {
            return (String) task.get("task_id");
        }

        WorkbenchTask authority() {
            return WorkbenchSnapshotFields.task(task);
        }

        void requireReporter(WorkbenchChangeKind kind, WorkbenchStep step) {
            if (!kind.mayReport(authority(), sender, step)) {
                throw WorkbenchTaskJson.denied();
            }
        }
    }

    static final Set<String> STEP_FIELDS = Set.of("stepId", "groupId", "title", "sortOrder", "status", "description",
            "summary", "statusDescription", "executingAgents", "plannedStart", "plannedEnd", "executionDetails");
    private final WorkbenchTaskRepository store;
    private final WorkbenchTaskJson json;

    WorkbenchPlanChanges(WorkbenchTaskRepository store, WorkbenchTaskJson json) {
        this.store = store;
        this.json = json;
    }

    ObjectNode group(Batch batch, WorkbenchChangeKind kind, ObjectNode data) {
        batch.requireReporter(kind, null);
        boolean remove = kind == WorkbenchChangeKind.GROUP_REMOVED;
        WorkbenchTaskJson.only(data, remove ? Set.of("groupId") : Set.of("groupId", "title", "sortOrder"));
        var key = args("task_id", batch.taskId(), "group_id", WorkbenchTaskJson.id(data, "groupId"));
        var row = store.findGroup(key);
        if (row == null && remove) {
            throw WorkbenchTaskJson.missing();
        }
        if (row == null) {
            row = key;
            row.put("creation_date", batch.now());
            row.put("title", WorkbenchTaskJson.text(data, "title", 100));
            row.put("sort_order", WorkbenchSnapshotFields.order(data));
        } else if (row.get("removed_at") != null) {
            throw WorkbenchTaskJson.conflict("PLAN_ITEM_REMOVED");
        }
        if (remove) {
            row.put("removed_at", batch.now());
            batch.plan().removeGroup((String) row.get("group_id"));
        } else {
            WorkbenchSnapshotFields.text(row, data, "title", "title", 100);
            if (data.has("sortOrder")) {
                row.put("sort_order", WorkbenchSnapshotFields.order(data));
            }
        }
        row.put("last_update_date", batch.now());
        store.saveGroup(row);
        return notice(kind, (String) row.get("group_id"), data);
    }

    ObjectNode step(Batch batch, WorkbenchChangeKind kind, ObjectNode data, WorkbenchTaskAccess.Caller caller) {
        String id = WorkbenchTaskJson.id(data, "stepId");
        var key = args("task_id", batch.taskId(), "step_id", id);
        var row = store.lockStep(key);
        authorizeStep(batch, kind, data, row);
        if (row != null && row.get("removed_at") != null) {
            throw WorkbenchTaskJson.conflict("PLAN_ITEM_REMOVED");
        }
        String was = row == null ? null : (String) row.get("status");
        WorkbenchStep previousGrant = row != null && data.has("executingAgents")
                ? WorkbenchSnapshotFields.step(row, json)
                : null;
        if (row == null) {
            if (kind != WorkbenchChangeKind.STEP_UPSERT) {
                throw WorkbenchTaskJson.missing();
            }
            row = newStep(key, batch, data);
        }
        if (kind == WorkbenchChangeKind.STEP_REMOVED) {
            WorkbenchTaskJson.only(data, Set.of("stepId"));
            var model = WorkbenchSnapshotFields.step(row, json);
            if (!model.mayRemove(store.hasHistory(key) != 0)) {
                throw WorkbenchTaskJson.conflict("STEP_IN_USE");
            }
            row.put("removed_at", batch.now());
        } else {
            changeStep(batch, data, row, caller);
            Object next = row.get("status");
            if (!next.equals(was) && ("TERMINATED".equals(next) || "FAILED".equals(next))) {
                store.interruptOperations(args("task_id", batch.taskId(), "step_id", id, "now", batch.now()));
            }
        }
        boolean grantChanged = previousGrant != null
                && !previousGrant.sameGrant(WorkbenchSnapshotFields.step(row, json));
        if (grantChanged && !store.openOperations(row).isEmpty()) {
            throw WorkbenchTaskJson.conflict("STEP_HAS_OPEN_OPERATIONS");
        }
        row.put("step_version", batch.plan().revision(id, WorkbenchSnapshotFields.number(row, "step_version")));
        row.put("last_update_date", batch.now());
        store.saveStep(row);
        ObjectNode notice = notice(kind, id, data);
        if (grantChanged) {
            notice.put("executorsChanged", true);
        }
        if ("WAITING_HUMAN".equals(row.get("status")) && !"WAITING_HUMAN".equals(was)) {
            notice.withObject("/data").put("waitEventId", batch.event());
        }
        return notice;
    }

    private Map<String, Object> newStep(Map<String, Object> key, Batch batch, JsonNode data) {
        WorkbenchTaskJson.text(data, "title", 100);
        WorkbenchTaskJson.text(data, "status", 32);
        WorkbenchSnapshotFields.order(data);
        key.putAll(args("creation_date", batch.now(), "executing_agents_json", "[]", "step_version", 0L,
                "executor_assignment_version", batch.authority().assignment(), "last_output_seq", 0L));
        return key;
    }

    private void changeStep(Batch batch, JsonNode data, Map<String, Object> row, WorkbenchTaskAccess.Caller caller) {
        WorkbenchTaskJson.only(data, STEP_FIELDS);
        WorkbenchSnapshotFields.patchStep(row, data);
        if (data.hasNonNull("groupId")) {
            var g = store.findGroup(args("task_id", batch.taskId(), "group_id", row.get("group_id")));
            if (g == null || g.get("removed_at") != null) {
                throw WorkbenchTaskJson.missing();
            }
        }
        if (data.has("executingAgents")) {
            for (var agent : data.path("executingAgents")) {
                String target = agent.path("id").asText();
                if (!caller.canRepresent(target)) {
                    caller.handoff(target);
                }
            }
            long generation = batch.authority().assignment();
            row.put("executor_assignment_version", generation);
        }
        if ("COMPLETED".equals(data.path("status").asText()) && !"COMPLETED".equals(row.get("status"))) {
            if (row.get("status") == null) {
                throw WorkbenchTaskJson.bad("INITIAL_STATUS");
            }
            if (!WorkbenchSnapshotFields.step(row, json).canFinish((String) row.get("summary"),
                    !store.openOperations(row).isEmpty())) {
                throw WorkbenchTaskJson.conflict("STEP_NOT_SETTLED");
            }
        }
        captureExecutionDetails(row, data);
        WorkbenchSnapshotFields.transition(row, data, true, batch.now());
    }

    private static void captureExecutionDetails(Map<String, Object> row, JsonNode data) {
        if (!data.has("executionDetails")) {
            return;
        }
        if (!"RUNNING".equals(row.get("status")) || !"COMPLETED".equals(data.path("status").textValue())) {
            throw WorkbenchTaskJson.conflict("EXECUTION_DETAILS_NOT_AT_COMPLETION");
        }
        var details = WorkbenchTaskJson.items(data, "executionDetails", 128);
        for (var action : details) {
            WorkbenchTaskJson.only(action, Set.of("title", "result"));
            WorkbenchTaskJson.text(action, "title", 100);
            if (action.has("result")) {
                WorkbenchTaskJson.text(action, "result", 1000);
            }
        }
        if (!details.isEmpty()) {
            row.put("execution_details_json", details.toString());
        }
    }

    private void authorizeStep(Batch b, WorkbenchChangeKind kind, ObjectNode data, Map<String, Object> row) {
        if (b.authority().leads(b.sender())) {
            return;
        }
        b.requireReporter(kind, row == null ? null : WorkbenchSnapshotFields.step(row, json));
        var keys = data.fieldNames();
        Set<String> allowed = Set.of("stepId", "status", "statusDescription", "summary", "executionDetails");
        while (keys.hasNext()) {
            if (!allowed.contains(keys.next())) {
                throw WorkbenchTaskJson.denied();
            }
        }
    }

    void validateFinalPlan(Batch batch) {
        for (String group : batch.plan().groupsRequiringEmptyCheck()) {
            if (store.groupInUse(args("task_id", batch.taskId(), "group_id", group)) != 0) {
                throw WorkbenchTaskJson.conflict("GROUP_NOT_EMPTY");
            }
        }
    }

    ObjectNode notice(WorkbenchChangeKind kind, String id, JsonNode data) {
        var result = json.object().put("type", kind.wireType()).put("objectId", id);
        var delta = json.object();
        for (String field : java.util.List.of("groupId", "title", "sortOrder", "status", "summary")) {
            if (data.has(field)) {
                delta.set(field, data.get(field));
            }
        }
        if (!delta.isEmpty()) {
            result.set("data", delta);
        }
        int projected = delta.size() + (data.has("stepId") ? 1 : 0);
        if (delta.isEmpty() || projected < data.size()) {
            result.put("refresh", true);
        }
        return result;
    }
}
