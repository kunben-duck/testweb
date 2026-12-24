/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputDisplay;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputWriter;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputWriter.Batch;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputWriter.HumanCard;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputWriter.Key;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.workbench.WorkbenchTaskOperation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class WorkbenchTaskOutputs implements WorkbenchPublicOutputReader {
    private final WorkbenchOutputWriter writes;
    private final WorkbenchOutputReader reads;
    private final WorkbenchOutputDisplay display;
    private final WorkbenchTaskJson json;
    private final WorkbenchProperties limits;
    private final WorkbenchTaskSignals signals;
    private final WorkbenchOutputViews views;

    public WorkbenchTaskOutputs(WorkbenchOutputWriter writes, WorkbenchOutputReader reads, WorkbenchOutputDisplay display,
                                WorkbenchTaskJson json, WorkbenchProperties limits, WorkbenchTaskSignals signals) {
        this.writes = writes;
        this.reads = reads;
        this.display = display;
        this.json = json;
        this.limits = limits;
        this.signals = signals;
        this.views = new WorkbenchOutputViews(reads, json);
    }

    @Transactional
    public ObjectNode append(String taskId, ObjectNode body) {
        Key k = key(taskId, body);
        boolean taskScope = k.stepId() == null;
        var task = writes.lockTask(taskId, taskScope);
        if (task == null) throw WorkbenchTaskJson.missing();
        var step = taskScope ? null : writes.lockStep(taskId, k.stepId());
        if (!taskScope && step == null) throw WorkbenchTaskJson.missing();
        var scope = new WorkbenchStepCards.Scope(task.tenantId(), taskId, k.stepId(), task, step);
        var cards = new WorkbenchStepCards(reads, json, scope, limits.isRelaxedWorkflowValidation());
        var op = writes.lockOperation(k);
        String hash = json.hash(body);
        if (op != null && op.ownedBy(k.scope(), k.stepId(), k.agentId(), k.assignment())) {
            var receipt = writes.receipt(k);
            if (receipt != null) {
                if (!hash.equals(receipt.hash())) throw WorkbenchTaskJson.conflict("BATCH_CONFLICT");
                return json.read(receipt.ackJson());
            }
        }
        if (task.assignmentVersion() != k.assignment()) throw WorkbenchTaskJson.conflict("STALE_ASSIGNMENT");
        if (!task.responsibleAgentId().equals(k.agentId()) && !cards.executor(k.agentId())) throw WorkbenchTaskJson.denied();
        if (step != null && step.removedAt() != null) throw WorkbenchTaskJson.conflict("STEP_REMOVED");
        if (op == null) {
            if (k.firstFrame() != 1) throw new WorkbenchTaskFault(409, "FRAME_GAP", 1L);
            writes.reserve(k);
            // Another step can concurrently claim the same task-wide operation ID.
            op = writes.lockOperation(k);
        }
        if (!op.ownedBy(k.scope(), k.stepId(), k.agentId(), k.assignment())) throw WorkbenchTaskJson.conflict("OPERATION_MISMATCH");
        if (!op.accepts(task.status(), step == null ? null : step.status())) throw WorkbenchTaskJson.conflict("OPERATION_CLOSED");
        if (k.firstFrame() != op.expectedFrame()) throw new WorkbenchTaskFault(409, "FRAME_GAP", op.expectedFrame());
        return appendNew(new Pending(k, scope, cards, op, hash), frames(body), false);
    }

    /** State changes already hold the task lock and have saved this step's new state and grant. */
    void appendHumanCards(WorkbenchPlanChanges.Batch batch, String stepId, ArrayNode descriptors, String enteredWaitEventId) {
        requireFrameLimit(descriptors.size());
        if (bytes(descriptors) > limits.getMaxBatchBytes()) throw new WorkbenchTaskFault(413, "BATCH_TOO_LARGE");
        var step = writes.lockStep(batch.taskId(), stepId);
        if (step == null || step.removedAt() != null || !"WAITING_HUMAN".equals(step.status())) {
            throw WorkbenchTaskJson.conflict("HUMAN_CONFIRMATIONS_NOT_IN_WAIT");
        }
        var row = batch.task();
        var state = batch.authority();
        var task = new WorkbenchOutputReader.Task((String) row.get("app_id"), state.agent(), state.status().name(),
                state.assignment(), WorkbenchSnapshotFields.number(row, "last_feed_seq"),
                WorkbenchSnapshotFields.number(row, "last_task_output_seq"), state.owner(),
                Math.incrementExact(state.version()), (String) row.get("tenant_id"));
        var scope = new WorkbenchStepCards.Scope(task.tenantId(), batch.taskId(), stepId, task, step);
        var cards = new WorkbenchStepCards(reads, json, scope, batch.relaxedWorkflow());
        if (!cards.executor(batch.sender())) throw WorkbenchTaskJson.denied();
        String wait = enteredWaitEventId != null ? enteredWaitEventId : cards.waitEventId();
        if (wait == null) throw WorkbenchTaskJson.conflict("HUMAN_CONFIRMATIONS_NOT_IN_WAIT");

        ArrayNode frames = json.array();
        for (JsonNode descriptor : descriptors) {
            ObjectNode frame = frames.addObject();
            frame.setAll(WorkbenchTaskJson.object(descriptor));
            frame.put("type", WorkbenchStepCards.TYPE).put("purpose", "HUMAN").put("action", "UPSERT")
                    .put("appId", task.appId()).put("waitEventId", wait);
        }
        var key = new Key(batch.taskId(), WorkbenchTaskJson.newId("card"), "STEP", stepId, batch.sender(),
                state.assignment(), 1L, batch.now());
        // The task event is the retry key. Never append to a preexisting client operation on an ID collision.
        if (writes.reserve(key) != 1) throw new IllegalStateException("Generated card operation ID is already used");
        var op = writes.lockOperation(key);
        appendNew(new Pending(key, scope, cards, op, json.hash(frames)), frames, true);
    }

    void requireFrameLimit(long count) {
        if (count > limits.getMaxFrames()) throw new WorkbenchTaskFault(413, "TOO_MANY_FRAMES");
    }

    private Key key(String id, ObjectNode body) {
        WorkbenchStepCards.fields(body, Set.of("kind", "agentId", "assignmentVersion", "scope", "stepId",
                "operationId", "firstFrameNo", "frames"));
        if (!"OUTPUT_FRAMES".equals(body.path("kind").textValue())) throw WorkbenchTaskJson.bad("kind");
        String scope = WorkbenchTaskJson.text(body, "scope", 4);
        String step = switch (scope) {
            case "STEP" -> WorkbenchTaskJson.id(body, "stepId");
            case "TASK" -> {
                if (body.has("stepId")) throw WorkbenchTaskJson.bad("stepId");
                yield null;
            }
            default -> throw WorkbenchTaskJson.bad("scope");
        };
        if (bytes(body) > limits.getMaxBatchBytes()) throw new WorkbenchTaskFault(413, "BATCH_TOO_LARGE");
        return new Key(id, WorkbenchTaskJson.id(body, "operationId"), scope, step, WorkbenchTaskJson.id(body, "agentId"),
                WorkbenchTaskJson.positive(body, "assignmentVersion"), WorkbenchTaskJson.positive(body, "firstFrameNo"), Instant.now());
    }

    private ArrayNode frames(ObjectNode body) {
        if (!(body.get("frames") instanceof ArrayNode arr) || arr.isEmpty()) throw WorkbenchTaskJson.bad("frames");
        requireFrameLimit(arr.size());
        return arr;
    }

    private record Pending(Key k, WorkbenchStepCards.Scope scope, WorkbenchStepCards cards, WorkbenchTaskOperation op,
                           String hash) { }

    private ObjectNode appendNew(Pending p, ArrayNode frames, boolean inlineCards) {
        Key k = p.k();
        long input = p.op().inputBytes();
        boolean hasCard = false;
        for (var frame : frames) {
            input = Math.addExact(input, bytes(WorkbenchTaskJson.object(frame)));
            hasCard |= WorkbenchStepCards.TYPE.equals(frame.path("type").textValue());
        }
        if (input > limits.getMaxOperationBytes()) throw new WorkbenchTaskFault(413, "OPERATION_TOO_LARGE");
        Set<String> members = new HashSet<>();
        if (hasCard) {
            if (!p.cards().executor(k.agentId())) throw WorkbenchTaskJson.denied();
            members.addAll(writes.members(p.scope().tenant(), k.taskId()));
            members.add(p.scope().task().ownerId());
        }
        boolean task = k.stepId() == null;
        long start = task ? p.scope().task().outputSeq() : p.scope().step().outputSeq();
        var d = display.assemble(k.operationId(), p.op().lastFrameNo() == 0 ? null : p.op().checkpointJson(),
                frames, start, k.now(), (f, seq) -> acceptCard(p, f, seq, members));
        long last = Math.addExact(k.firstFrame(), frames.size() - 1L);
        long end = Math.addExact(start, d.events().size());
        long feed = task ? Math.addExact(p.scope().task().feedSeq(), d.events().size()) : 0;
        var ack = json.object().put("lastAcceptedFrameNo", Long.toString(last)).put("lastOutputSeq", Long.toString(end));
        if (task) ack.put("lastFeedSeq", Long.toString(feed));
        boolean visible = !d.events().isEmpty();
        Batch row = new Batch(k, last, p.hash(), visible ? start + 1 : null, visible ? end : null,
                visible && task ? p.scope().task().feedSeq() + 1 : null, visible && task ? feed : null,
                ack.toString(), d.events().toString(), k.now().plus(limits.getReplayRetention()));
        String checkpoint = inlineCards ? WorkbenchOutputWriter.INLINE_CARD_CHECKPOINT : d.checkpoint();
        changed(writes.saveOperation(new WorkbenchOutputWriter.Update(k, last, input, d.content(), checkpoint,
                inlineCards || d.finished())));
        for (var part : d.parts()) writes.savePart(new WorkbenchOutputWriter.StoredPart(k, part));
        writes.insertBatch(row);
        if (visible) {
            changed(task ? writes.advanceTask(row) : writes.advanceStep(row));
            signals.changed(k.taskId(), task ? null : "s:" + k.stepId());
        }
        return ack;
    }

    private ObjectNode acceptCard(Pending p, ObjectNode frame, long seq, Set<String> members) {
        Key k = p.k();
        var card = p.cards().accept(frame, seq, k.operationId(), k.agentId(), members);
        if (!"HUMAN".equals(card.path("purpose").textValue())) return card;
        String wait = card.path("waitEventId").textValue();
        String id = card.path("cardId").textValue();
        String action = card.path("action").textValue();
        var row = new HumanCard(k, wait, id, seq, p.scope().task().taskVersion(), action,
                card.path("visibleUserIds").toString(), card.path("appId").textValue(), card.path("cardType").textValue(),
                card.path("title").textValue(), card.path("cardUrl").textValue(), card.path("data").toString());
        if ("REMOVE".equals(action)) {
            writes.withdrawHumanCard(row);
        } else {
            if (reads.handledCard(k.taskId(), k.stepId(), wait, id)) throw WorkbenchTaskJson.conflict("HUMAN_CARD_ALREADY_HANDLED");
            writes.saveHumanCard(row);
        }
        signals.cardsChanged(k.taskId(), k.stepId(), wait, id);
        return card;
    }

    private static void changed(int count) {
        if (count != 1) throw new IllegalStateException("Locked workbench output row missing");
    }

    private static int bytes(JsonNode obj) { return obj.toString().getBytes(StandardCharsets.UTF_8).length; }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Event> range(UserContext user, String taskId, String stepId, long afterExclusive, long throughInclusive) {
        return views.range(user, taskId, stepId, afterExclusive, throughInclusive);
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Map<String, ArrayNode> parts(UserContext user, String taskId, String stepId, List<String> operationIds) {
        return views.parts(user, taskId, stepId, operationIds);
    }

}
