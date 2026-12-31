/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.args;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchTaskRepository;
import com.huawei.it.ex.one.domain.workbench.WorkbenchChangeKind;
import com.huawei.it.ex.one.domain.workbench.WorkbenchPlan;
import com.huawei.it.ex.one.domain.workbench.WorkbenchStatus;
import com.huawei.it.ex.one.domain.workbench.WorkbenchTask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

@Service
public class WorkbenchTaskStateChanges {
    private static final Set<String> PATCH = Set.of("title", "description", "businessCode", "tags", "owner",
            "participants", "progressSummary", "statusDescription", "executingAgents", "collaboratingAgents",
            "recommendedSkills", "taskContext", "plannedStart", "plannedEnd", "agentExecutionStatus", "extensions",
            "status");
    private static final Set<String> PROGRESS_EVENTS = Set.of("task.updated", "step.updated", "step.upsert", "group.upsert");
    private static final Set<String> ACCESS_FIELDS = Set.of("owner", "participants", "executingAgents",
            "collaboratingAgents", "humanConfirmations");
    private final WorkbenchTaskRepository store;
    private final WorkbenchTaskLedger ledger;
    private final WorkbenchTaskExtensions extensions;
    private final WorkbenchPlanChanges plans;
    private final WorkbenchTaskJson json;
    private final WorkbenchCardReceipts receipts;
    private final WorkbenchTaskOutputs outputs;
    private final WorkbenchProperties properties;

    private record CardFields(Object title, Object status, Object startedAt, Object finishedAt) {
        CardFields(Map<String, Object> task) {
            this(task.get("title"), task.get("status"), task.get("started_at"), task.get("finished_at"));
        }
    }

    public WorkbenchTaskStateChanges(WorkbenchTaskRepository store, WorkbenchTaskLedger ledger,
            WorkbenchTaskExtensions extensions, WorkbenchPlanChanges plans, WorkbenchTaskJson json,
            WorkbenchTaskOutputs outputs, WorkbenchProperties properties) {
        this.store = store;
        this.ledger = ledger;
        this.extensions = extensions;
        this.plans = plans;
        this.json = json;
        this.receipts = new WorkbenchCardReceipts(store, json);
        this.outputs = outputs;
        this.properties = properties;
    }

    @Transactional
    public ObjectNode sync(String taskId, ObjectNode body) {
        WorkbenchTaskJson.only(body,
                Set.of("kind", "eventId", "expectedTaskVersion", "assignmentVersion", "agentId", "changes"));
        String sender = WorkbenchTaskJson.id(body, "agentId");
        var task = store.lockTask(taskId);
        if (task == null) {
            throw WorkbenchTaskJson.missing();
        }
        String event = WorkbenchTaskJson.id(body, "eventId");
        String hash = json.hash(body);
        var prior = store.findEvent(args("task_id", taskId, "source_event_id", event));
        if (prior != null) {
            if (!sender.equals(prior.get("actor_id")) && !sender.equals(task.get("responsible_agent_id"))) {
                throw WorkbenchTaskJson.denied();
            }
            return ledger.replay(prior, hash, "EVENT_CONFLICT");
        }
        if (task.get("deleted_at") != null) {
            throw WorkbenchTaskJson.missing();
        }
        var state = WorkbenchSnapshotFields.task(task);
        if (state.assignment() != WorkbenchTaskJson.positive(body, "assignmentVersion")) {
            throw WorkbenchTaskJson.conflict("STALE_ASSIGNMENT");
        }
        boolean relaxed = properties.isRelaxedWorkflowValidation();
        checkExpectedVersion(body, state.version(), relaxed);
        var batch = new WorkbenchPlanChanges.Batch(task, sender, event, new WorkbenchPlan(), Instant.now(), relaxed);
        var before = new CardFields(task);
        var changes = applyBatch(batch, body);
        plans.validateFinalPlan(batch);
        if (!state.status().settled()) {
            checkSettlement(batch);
        }
        long version = Math.incrementExact(state.version());
        long feed = Math.incrementExact(WorkbenchSnapshotFields.number(task, "last_feed_seq"));
        task.putAll(args("task_version", version, "last_feed_seq", feed, "previous", state.version(),
                "last_update_date", batch.now()));
        if (store.updateTask(task) != 1) {
            throw WorkbenchTaskJson.conflict("STALE_TASK_VERSION");
        }
        var ack = json.object().put("eventId", event).put("taskVersion", Long.toString(version))
                .put("assignmentVersion", task.get("assignment_version").toString())
                .put("feedSeq", Long.toString(feed));
        ledger.record(task, new WorkbenchTaskLedger.Event(event, hash, changes, ack), sender, "AGENT", "APPLY_CHANGES");
        ledger.refreshCards(taskId, body.path("changes"), batch.plan().reorderedGroups(), !before.equals(new CardFields(task)));
        return ack;
    }

    private static void checkExpectedVersion(ObjectNode body, long current, boolean relaxed) {
        Long expected = body.has("expectedTaskVersion") ? WorkbenchTaskJson.positive(body, "expectedTaskVersion") : null;
        if (expected != null && expected == current) return;
        if (relaxed && (expected == null || expected < current) && ordinaryProgress(body.path("changes"))) return;
        if (expected == null) throw WorkbenchTaskJson.bad("expectedTaskVersion");
        throw WorkbenchTaskJson.conflict("STALE_TASK_VERSION");
    }

    private static boolean ordinaryProgress(JsonNode changes) {
        if (!changes.isArray() || changes.isEmpty()) return false;
        for (var change : changes) {
            var kind = change.path("type").asText();
            if (!PROGRESS_EVENTS.contains(kind)) return false;
            var data = change.path("data");
            if (ACCESS_FIELDS.stream().anyMatch(data::has)
                    || "TERMINATED".equals(data.path("status").textValue())) return false;
        }
        return true;
    }

    private ArrayNode applyBatch(WorkbenchPlanChanges.Batch b, ObjectNode body) {
        var input = WorkbenchTaskJson.items(body, "changes", 128);
        if (input.isEmpty()) {
            throw WorkbenchTaskJson.bad("changes");
        }
        var result = json.array();
        b.task().put("last_update_date", b.now());
        long cardCount = 0;
        for (int i = 0; i < input.size(); i++) {
            var change = input.get(i);
            WorkbenchTaskJson.only(change, Set.of("type", "data"));
            var data = WorkbenchTaskJson.object(change.get("data"));
            var current = b.authority().status();
            var kind = WorkbenchChangeKind.fromWireType(WorkbenchTaskJson.text(change, "type", 64))
                    .orElseThrow(() -> current.settled() ? WorkbenchTaskJson.conflict("TERMINAL")
                            : WorkbenchTaskJson.bad("changeType"));
            if (current.settled() && !kind.permitsStatus(current)
                    && !(b.relaxedWorkflow() && current == WorkbenchStatus.COMPLETED && completionReport(kind, data))) {
                throw WorkbenchTaskJson.conflict("TERMINAL");
            }
            if (kind != WorkbenchChangeKind.TASK_UPDATED) {
                requirePlacement(kind, current, i, input.size());
            }
            if (kind == WorkbenchChangeKind.STEP_UPDATED && data.get("humanConfirmations") instanceof ArrayNode cards) {
                cardCount += cards.size();
                outputs.requireFrameLimit(cardCount);
            }
            var notice = switch (kind) {
                case STEP_CARD_HANDLED -> receipts.record(b, data);
                case GROUP_UPSERT, GROUP_REMOVED -> plans.group(b, kind, data);
                case STEP_UPSERT, STEP_UPDATED, STEP_REMOVED -> stepChange(b, kind, data);
                case TASK_UPDATED, TASK_ASSIGNED, TASK_DELETED -> taskChange(b, kind, data);
            };
            if (kind == WorkbenchChangeKind.TASK_UPDATED
                    && !(b.relaxedWorkflow() && b.authority().status() == WorkbenchStatus.COMPLETED)) {
                requirePlacement(kind, b.authority().status(), i, input.size());
            }
            result.add(notice);
        }
        return result;
    }

    // A late report can finish an existing step or fill in a completed task's display fields.
    private static boolean completionReport(WorkbenchChangeKind kind, ObjectNode data) {
        Set<String> fields;
        if (kind == WorkbenchChangeKind.STEP_UPDATED) {
            if (data.has("status") && !Set.of("COMPLETED", "SKIPPED", "TERMINATED").contains(data.path("status").asText())) {
                return false;
            }
            fields = Set.of("stepId", "status", "statusDescription", "summary", "executionDetails", "resultUrl");
        } else if (kind == WorkbenchChangeKind.TASK_UPDATED) {
            if (data.has("status") && !"COMPLETED".equals(data.path("status").textValue())) return false;
            fields = Set.of("title", "description", "status", "statusDescription", "progressSummary");
        } else {
            return false;
        }
        return data.properties().stream().allMatch(field -> fields.contains(field.getKey()));
    }

    private ObjectNode stepChange(WorkbenchPlanChanges.Batch batch, WorkbenchChangeKind kind, ObjectNode data) {
        ObjectNode notice = plans.step(batch, kind, data);
        if (data.get("humanConfirmations") instanceof ArrayNode cards) {
            String stepId = data.path("stepId").textValue();
            String enteredWait = batch.plan().enteredWait(stepId) ? batch.event() : null;
            outputs.appendHumanCards(batch, stepId, cards, enteredWait);
        }
        return notice;
    }

    private void requirePlacement(WorkbenchChangeKind kind, WorkbenchStatus status, int index, int size) {
        var rule = kind.placement(status, index, size);
        if (rule != WorkbenchChangeKind.Placement.ALLOWED) {
            throw WorkbenchTaskJson.bad(rule.name());
        }
    }

    private ObjectNode taskChange(WorkbenchPlanChanges.Batch b, WorkbenchChangeKind kind, ObjectNode data) {
        b.requireReporter(kind, null);
        switch (kind) {
            case TASK_UPDATED -> patch(b, data);
            case TASK_ASSIGNED -> handoff(b, data);
            case TASK_DELETED -> delete(b, data);
            default -> throw new IllegalArgumentException("Not a task change: " + kind);
        }
        return plans.notice(kind, b.taskId(), data);
    }

    private void patch(WorkbenchPlanChanges.Batch b, ObjectNode data) {
        if (data.isEmpty()) {
            throw WorkbenchTaskJson.bad("task.updated");
        }
        WorkbenchTaskJson.only(data, PATCH);
        WorkbenchSnapshotFields.patchTask(b.task(), data);
        WorkbenchStatus before = b.authority().status();
        WorkbenchSnapshotFields.transition(b.task(), data, false, b.now(), b.relaxedWorkflow());
        if (before != WorkbenchStatus.FAILED && b.authority().status() == WorkbenchStatus.FAILED) {
            store.interruptOperations(args("task_id", b.taskId(), "now", b.now()));
        }
        if (data.has("participants")) {
            WorkbenchSnapshotFields.names(data, "participants");
            ledger.replaceMembers(b.task(), data.get("participants"));
        }
        if (data.has("extensions")) {
            extensions.update(b.task(), data.get("extensions"));
        }
    }

    private void handoff(WorkbenchPlanChanges.Batch b, ObjectNode data) {
        WorkbenchTaskJson.only(data, Set.of("responsibleAgent"));
        String target = WorkbenchTaskJson.id(data.path("responsibleAgent"), "id");
        WorkbenchTask state = b.authority();
        if (!state.leads(target)) {
            var key = args("task_id", b.taskId());
            if (!store.openOperations(key).isEmpty()) {
                throw WorkbenchTaskJson.conflict("HANDOFF_HAS_OPEN_OPERATIONS");
            }
            b.task().put("assignment_version", state.assign(target));
        }
        WorkbenchSnapshotFields.identity(b.task(), data.path("responsibleAgent"), "responsible_agent");
    }

    private void delete(WorkbenchPlanChanges.Batch b, ObjectNode data) {
        WorkbenchTaskJson.only(data, Set.of("requestId"));
        if (!WorkbenchChangeKind.TASK_DELETED.permitsStatus(b.authority().status())) {
            throw WorkbenchTaskJson.conflict("TASK_NOT_SETTLED");
        }
        var intent = store
                .deleteIntent(args("task_id", b.taskId(), "request_id", WorkbenchTaskJson.id(data, "requestId"),
                        "owner_id", b.authority().owner(), "confirmedAfter", b.now().minusSeconds(300)));
        if (intent == null) {
            throw WorkbenchTaskJson.denied();
        }
        var proof = json.read((String) intent.get("detail_json"));
        String expiry = proof.path("confirmationExpiresAt").textValue();
        if (expiry == null || !Instant.parse(expiry).isAfter(b.now())) {
            throw WorkbenchTaskJson.denied();
        }
        if (!proof.path("confirmed").asBoolean(false) || !b.authority()
                .current(proof.path("expectedTaskVersion").asLong(-1), proof.path("assignmentVersion").asLong(-1))) {
            throw WorkbenchTaskJson.denied();
        }
        b.task().put("deleted_at", b.now());
    }

    private void checkSettlement(WorkbenchPlanChanges.Batch b) {
        if (b.task().get("deleted_at") != null) {
            return;
        }
        var status = b.authority().status();
        var key = args("task_id", b.taskId(), "now", b.now());
        if (status == WorkbenchStatus.TERMINATED) {
            key.put("revisedSteps", b.plan().revisedSteps());
            store.terminateSteps(key);
            store.interruptOperations(key);
        } else if (status == WorkbenchStatus.COMPLETED) {
            if (b.relaxedWorkflow()) {
                store.interruptOperations(key);
                return;
            }
            var settlement = new WorkbenchTask.Settlement(store.blockedSteps(key), store.openOperations(key));
            if (!settlement.complete()) {
                throw WorkbenchTaskFault.unsettled(b.taskId(), b.authority().version(), settlement);
            }
        }
    }
}
