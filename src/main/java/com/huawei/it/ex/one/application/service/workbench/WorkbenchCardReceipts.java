/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.args;

import com.huawei.it.ex.one.application.port.workbench.WorkbenchTaskRepository;
import com.huawei.it.ex.one.domain.workbench.WorkbenchChangeKind;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

/** Records product-confirmed outcomes within the task state transaction, independently of step progress. */
final class WorkbenchCardReceipts {
    private final WorkbenchTaskRepository store;
    private final WorkbenchTaskJson json;

    WorkbenchCardReceipts(WorkbenchTaskRepository store, WorkbenchTaskJson json) {
        this.store = store;
        this.json = json;
    }

    ObjectNode record(WorkbenchPlanChanges.Batch batch, ObjectNode data, int maxBatchBytes) {
        WorkbenchTaskJson.only(data, Set.of("stepId", "cardId", "waitEventId", "receiptId", "handledAt", "handledBy",
                "resultSummary", "resultData"));
        String stepId = WorkbenchTaskJson.id(data, "stepId");
        var key = args("task_id", batch.taskId(), "step_id", stepId, "card_id", WorkbenchTaskJson.id(data, "cardId"),
                "wait_event_id", WorkbenchTaskJson.id(data, "waitEventId"), "assignment_version", batch.authority().assignment());
        var step = store.lockStep(key);
        if (step == null || step.get("removed_at") != null) {
            throw WorkbenchTaskJson.missing();
        }
        var grant = WorkbenchSnapshotFields.step(step, json);
        batch.requireReporter(WorkbenchChangeKind.STEP_CARD_HANDLED, grant);
        var card = store.receivableHumanCard(key);
        if (batch.plan().grantChanged(stepId) || card == null
                || !grant.delegatedTo((String) card.get("agent_id"), batch.authority().assignment())) {
            throw WorkbenchTaskJson.conflict("CARD_RECEIPT_UNAVAILABLE");
        }
        key.putAll(outcome(data, batch));
        key.put("result_data_json", resultData(data, batch.relaxedWorkflow(), maxBatchBytes));
        if (card.get("receipt_id") != null || store.recordHumanCardReceipt(key) != 1) {
            throw WorkbenchTaskJson.conflict("CARD_RECEIPT_CONFLICT");
        }
        step.put("step_version", batch.plan().revision(stepId, WorkbenchSnapshotFields.number(step, "step_version")));
        step.put("last_update_date", batch.now());
        store.saveStep(step);
        return json.object().put("type", WorkbenchChangeKind.STEP_CARD_HANDLED.wireType())
                .put("objectId", stepId).put("refresh", true);
    }

    private Map<String, Object> outcome(ObjectNode data, WorkbenchPlanChanges.Batch batch) {
        return args("receipt_id", WorkbenchTaskJson.id(data, "receiptId"), "receipt_event_id", batch.event(),
                "receipt_hash", json.hash(data), "handled_at", handledAt(data), "now", batch.now(),
                "handled_by", data.has("handledBy") ? WorkbenchTaskJson.id(data, "handledBy") : null,
                "result_summary", data.has("resultSummary") ? WorkbenchTaskJson.text(data, "resultSummary", 1000) : null);
    }

    private static Instant handledAt(ObjectNode data) {
        if (!data.has("handledAt")) {
            return null;
        }
        try {
            return Instant.parse(WorkbenchTaskJson.text(data, "handledAt", 64));
        } catch (DateTimeException invalid) {
            throw WorkbenchTaskJson.bad("handledAt");
        }
    }

    private static String resultData(ObjectNode data, boolean relaxed, int maxBytes) {
        if (!data.has("resultData")) return null;
        if (!(data.get("resultData") instanceof ObjectNode object)) throw WorkbenchTaskJson.bad("resultData");
        WorkbenchHumanCardData.validate(object, "resultData", relaxed);
        String encoded = object.toString();
        if (encoded.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new WorkbenchTaskFault(413, "BATCH_TOO_LARGE");
        }
        return encoded;
    }
}
