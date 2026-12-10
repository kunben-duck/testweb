/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchQueryView.instant;
import static com.huawei.it.ex.one.application.service.workbench.WorkbenchQueryView.text;

import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;

final class WorkbenchConfirmationHistory {
    private final WorkbenchQueryReadPort db;
    private final WorkbenchTaskJson json;
    private final WorkbenchQueryCursor cursors;

    WorkbenchConfirmationHistory(WorkbenchQueryReadPort db, WorkbenchTaskJson json, WorkbenchQueryCursor cursors) {
        this.db = db;
        this.json = json;
        this.cursors = cursors;
    }

    ObjectNode read(UserContext user, Map<String, Object> key, ObjectNode process, WorkbenchTaskQueries.StepProcessOptions options) {
        int limit = options.confirmationLimit() == null ? 50 : options.confirmationLimit();
        if (limit < 1 || limit > 200) throw WorkbenchTaskJson.bad("confirmationLimit");
        key.put("stepOutput", process.path("lastOutputSeq").asText());
        // Changes to authorization, receipts, or card revisions invalidate the history page anchor.
        String binding = cursors.binding(user, "human-confirmations", key);
        var anchor = cursors.decode(binding, options.confirmationCursor());
        if (anchor != null) key.put("beforeSeq", Long.parseLong(anchor.id()));
        key.put("take", limit + 1);
        key.put("audience", json.array().add(user.ownerUserId()).toString());
        key.put("currentWait", process.path("waitEventId").textValue());

        var result = json.object();
        var pending = result.putArray("pending");
        var page = result.putObject("history");
        var items = page.putArray("items");
        page.putNull("nextCursor");
        String last = null;
        for (var row : db.humanConfirmations(key)) {
            if ("PENDING".equals(row.get("card_status"))) {
                pending.add(card(row));
            } else if (items.size() < limit) {
                items.add(card(row));
                last = row.get("first_output_seq").toString();
            } else {
                page.put("nextCursor", cursors.encode(binding, new WorkbenchQueryCursor.Position(last, null)));
            }
        }
        return result;
    }

    private ObjectNode card(Map<String, Object> row) {
        var result = json.object();
        text(result, row, "card_id", "cardId", "wait_event_id", "waitEventId", "card_status", "status",
                "title", "title", "card_type", "cardType", "app_id", "appId");
        WorkbenchStepCards.copyCardUrl(result, (String) row.get("card_url"));
        result.put("createdAt", instant(row.get("creation_date")).toString());
        var data = json.readCardData((String) row.get("data_json"));
        boolean pending = "PENDING".equals(row.get("card_status"));
        result.put("canHandle", pending);
        if (pending) {
            result.set("data", data);
        } else {
            result.set("displayData", data);
            if ("HANDLED".equals(row.get("card_status"))) {
                text(result, row, "handled_by", "handledBy", "result_summary", "resultSummary");
                if (row.get("result_data_json") instanceof String encoded) {
                    result.set("resultData", mergeReceipt(data, json.readCardData(encoded)));
                }
                if (row.get("handled_at") != null) result.put("handledAt", instant(row.get("handled_at")).toString());
            }
        }
        return result;
    }

    private static ObjectNode mergeReceipt(ObjectNode cardData, ObjectNode receipt) {
        ObjectNode merged = cardData.objectNode();
        merged.setAll(cardData);
        for (var entry : receipt.properties()) {
            String key = entry.getKey();
            var value = entry.getValue();
            if (cardData.get(key) instanceof ObjectNode original && value instanceof ObjectNode answer) {
                merged.set(key, mergeReceipt(original, answer));
            } else {
                merged.set(key, value);
            }
        }
        return merged;
    }
}
