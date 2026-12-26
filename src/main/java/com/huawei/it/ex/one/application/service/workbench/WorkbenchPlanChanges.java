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
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Component
final class WorkbenchPlanChanges {
    record Batch(Map<String, Object> task, String sender, String event, WorkbenchPlan plan, Instant now,
                 boolean relaxedWorkflow) {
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

    private static final Set<String> STEP_FIELDS = Set.of("stepId", "groupId", "title", "sortOrder", "status",
            "description", "summary", "statusDescription", "executingAgents", "plannedStart", "plannedEnd",
            "executionDetails", "resultUrl", "humanConfirmations");
    private static final Set<String> HUMAN_CARD_FIELDS = Set.of("cardId", "cardType", "cardUrl", "title", "visibleUserIds", "data");
    private final WorkbenchTaskRepository store;
    private final WorkbenchTaskJson json;

    WorkbenchPlanChanges(WorkbenchTaskRepository store, WorkbenchTaskJson json) {
        this.store = store;
        this.json = json;
    }

    ObjectNode group(Batch batch, WorkbenchChangeKind kind, ObjectNode data) {
        batch.requireReporter(kind, null);
        boolean remove = kind == WorkbenchChangeKind.GROUP_REMOVED;
        WorkbenchTaskJson.only(data, remove ? Set.of("groupId") : Set.of("groupId", "title", "sortOrder", "summary"));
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
            WorkbenchSnapshotFields.patchSummary(row, data);
        }
        row.put("last_update_date", batch.now());
        store.saveGroup(row);
        return notice(kind, (String) row.get("group_id"), data);
    }

    ObjectNode step(Batch batch, WorkbenchChangeKind kind, ObjectNode data) {
        String id = WorkbenchTaskJson.id(data, "stepId");
        var key = args("task_id", batch.taskId(), "step_id", id);
        var row = store.lockStep(key);
        authorizeStep(batch, kind, data, row);
        if (row != null && row.get("removed_at") != null) {
            throw WorkbenchTaskJson.conflict("PLAN_ITEM_REMOVED");
        }
        if (data.has("humanConfirmations")) {
            validateHumanConfirmations(batch, kind, row, data);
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
        String oldGroup = (String) row.get("group_id");
        Object oldOrder = row.get("sort_order");
        if (kind == WorkbenchChangeKind.STEP_REMOVED) {
            WorkbenchTaskJson.only(data, Set.of("stepId"));
            var model = WorkbenchSnapshotFields.step(row, json);
            if (!model.mayRemove(store.hasHistory(key) != 0)) {
                throw WorkbenchTaskJson.conflict("STEP_IN_USE");
            }
            row.put("removed_at", batch.now());
        } else {
            changeStep(batch, data, row);
        }
        String newGroup = kind == WorkbenchChangeKind.STEP_REMOVED ? null : (String) row.get("group_id");
        if (!Objects.equals(oldGroup, newGroup) || !Objects.equals(oldOrder, row.get("sort_order"))) {
            batch.plan().recordStepPlacementChange(oldGroup, newGroup);
        }
        String next = (String) row.get("status");
        boolean statusChanged = !next.equals(was);
        if (statusChanged && ("TERMINATED".equals(next) || "FAILED".equals(next))) {
            interruptStepOperations(batch, id);
        }
        boolean grantChanged = previousGrant != null
                && !previousGrant.sameGrant(WorkbenchSnapshotFields.step(row, json));
        if (grantChanged && !store.openOperations(row).isEmpty()) {
            throw WorkbenchTaskJson.conflict("STEP_HAS_OPEN_OPERATIONS");
        }
        if (batch.relaxedWorkflow() && statusChanged && ("COMPLETED".equals(next) || "SKIPPED".equals(next))) {
            interruptStepOperations(batch, id);
        }
        boolean enteredWait = recordWait(batch, data, was, next, grantChanged);
        row.put("step_version", batch.plan().revision(id, WorkbenchSnapshotFields.number(row, "step_version")));
        row.put("last_update_date", batch.now());
        store.saveStep(row);
        return stepNotice(batch, kind, data, grantChanged, enteredWait);
    }

    private boolean recordWait(Batch batch, ObjectNode data, String was, String next, boolean grantChanged) {
        String id = data.path("stepId").textValue();
        boolean wasWaiting = "WAITING_HUMAN".equals(was);
        boolean waiting = "WAITING_HUMAN".equals(next);
        if (!batch.plan().recordWaitChange(id, wasWaiting, waiting, grantChanged, data.has("humanConfirmations"))) {
            throw WorkbenchTaskJson.conflict("HUMAN_CONFIRMATIONS_AMBIGUOUS_WAIT");
        }
        return waiting && !wasWaiting;
    }

    private void interruptStepOperations(Batch batch, String stepId) {
        store.interruptOperations(args("task_id", batch.taskId(), "step_id", stepId, "now", batch.now()));
    }

    private ObjectNode stepNotice(Batch batch, WorkbenchChangeKind kind, ObjectNode data, boolean grantChanged,
            boolean enteredWait) {
        String id = data.path("stepId").textValue();
        ObjectNode notice = notice(kind, id, data);
        if (grantChanged) {
            batch.plan().changeGrant(id);
            notice.put("executorsChanged", true);
        }
        if (enteredWait) {
            notice.withObject("/data").put("waitEventId", batch.event());
        }
        return notice;
    }

    private void validateHumanConfirmations(Batch batch, WorkbenchChangeKind kind, Map<String, Object> row,
            ObjectNode data) {
        if (kind != WorkbenchChangeKind.STEP_UPDATED) {
            throw WorkbenchTaskJson.bad("humanConfirmations");
        }
        if (row == null) {
            throw WorkbenchTaskJson.missing();
        }
        // Check the existing grant before the same change can replace executingAgents.
        if (!WorkbenchSnapshotFields.step(row, json).delegatedTo(batch.sender(), batch.authority().assignment())) {
            throw WorkbenchTaskJson.denied();
        }
        String was = (String) row.get("status");
        String next = data.has("status") ? WorkbenchTaskJson.text(data, "status", 32) : was;
        if (!"WAITING_HUMAN".equals(next)
                || (!batch.relaxedWorkflow() && !Set.of("RUNNING", "WAITING_HUMAN").contains(was))) {
            throw WorkbenchTaskJson.conflict("HUMAN_CONFIRMATIONS_NOT_IN_WAIT");
        }
        if (!(data.get("humanConfirmations") instanceof ArrayNode cards) || cards.isEmpty()) {
            throw WorkbenchTaskJson.bad("humanConfirmations");
        }
        Set<String> ids = new HashSet<>();
        for (JsonNode card : cards) {
            WorkbenchTaskJson.only(card, HUMAN_CARD_FIELDS);
            if (!ids.add(WorkbenchTaskJson.id(card, "cardId"))) {
                throw WorkbenchTaskJson.bad("cardId");
            }
        }
    }

    private Map<String, Object> newStep(Map<String, Object> key, Batch batch, JsonNode data) {
        WorkbenchTaskJson.text(data, "title", 100);
        WorkbenchTaskJson.text(data, "status", 32);
        WorkbenchSnapshotFields.order(data);
        key.putAll(args("creation_date", batch.now(), "executing_agents_json", "[]", "step_version", 0L,
                "executor_assignment_version", batch.authority().assignment(), "last_output_seq", 0L));
        return key;
    }

    private void changeStep(Batch batch, JsonNode data, Map<String, Object> row) {
        WorkbenchTaskJson.only(data, STEP_FIELDS);
        WorkbenchSnapshotFields.patchStep(row, data);
        if (data.hasNonNull("groupId")) {
            var g = store.findGroup(args("task_id", batch.taskId(), "group_id", row.get("group_id")));
            if (g == null || g.get("removed_at") != null) {
                throw WorkbenchTaskJson.missing();
            }
        }
        if (data.has("executingAgents")) {
            long generation = batch.authority().assignment();
            row.put("executor_assignment_version", generation);
        }
        if (!batch.relaxedWorkflow() && "COMPLETED".equals(data.path("status").asText())
                && !"COMPLETED".equals(row.get("status"))) {
            if (row.get("status") == null) {
                throw WorkbenchTaskJson.bad("INITIAL_STATUS");
            }
            if (!WorkbenchSnapshotFields.step(row, json).canFinish((String) row.get("summary"),
                    !store.openOperations(row).isEmpty())) {
                throw WorkbenchTaskJson.conflict("STEP_NOT_SETTLED");
            }
        }
        captureCompletionResult(row, data, batch.relaxedWorkflow());
        WorkbenchSnapshotFields.transition(row, data, true, batch.now(), batch.relaxedWorkflow());
    }

    private static void captureCompletionResult(Map<String, Object> row, JsonNode data, boolean relaxedWorkflow) {
        boolean hasDetails = data.has("executionDetails");
        boolean hasUrl = data.has("resultUrl");
        if (!hasDetails && !hasUrl) {
            return;
        }
        String previous = (String) row.get("status");
        String next = data.has("status") ? data.path("status").textValue() : previous;
        if (!"COMPLETED".equals(next) || (!relaxedWorkflow && !"RUNNING".equals(previous))) {
            String reason = hasDetails ? "EXECUTION_DETAILS_NOT_AT_COMPLETION" : "RESULT_URL_NOT_AT_COMPLETION";
            throw WorkbenchTaskJson.conflict(reason);
        }
        if (hasUrl) {
            String url = WorkbenchTaskJson.text(data, "resultUrl", 2048);
            if (!WorkbenchStepCards.trusted(url)) {
                throw WorkbenchTaskJson.bad("resultUrl");
            }
            row.put("result_url", url);
        }
        if (hasDetails) {
            captureExecutionDetails(row, data, relaxedWorkflow);
        }
    }

    private static void captureExecutionDetails(Map<String, Object> row, JsonNode data, boolean relaxedWorkflow) {
        var details = WorkbenchTaskJson.items(data, "executionDetails", 128);
        for (var action : details) {
            WorkbenchTaskJson.only(action, Set.of("title", "result"));
            WorkbenchTaskJson.text(action, "title", 100);
            if (action.has("result")) {
                WorkbenchTaskJson.text(action, "result", 1000);
            }
        }
        if (!details.isEmpty()) row.put("execution_details_json", details.toString());
        else if (relaxedWorkflow) row.put("execution_details_json", null);
    }

    private void authorizeStep(Batch b, WorkbenchChangeKind kind, ObjectNode data, Map<String, Object> row) {
        if (b.authority().leads(b.sender())) {
            return;
        }
        b.requireReporter(kind, row == null ? null : WorkbenchSnapshotFields.step(row, json));
        var keys = data.fieldNames();
        Set<String> allowed = Set.of("stepId", "status", "statusDescription", "summary", "executionDetails", "resultUrl",
                "humanConfirmations");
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
