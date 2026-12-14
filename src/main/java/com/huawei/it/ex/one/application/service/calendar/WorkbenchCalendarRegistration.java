/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import static com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarInput.only;
import static com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarInput.required;
import static com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarInput.valid;
import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.args;
import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.bad;
import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.newId;

import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@ConditionalOnProperty(prefix = "financeex.workbench", name = {"enabled", "calendar.enabled"}, havingValue = "true")
public class WorkbenchCalendarRegistration {
    private static final Set<String> BATCH_FIELDS = Set.of("requestId", "tenantId", "appId", "userId",
            "sessionId", "runId", "delegationRef", "activities");
    private static final Set<String> FIELDS = Set.of("name", "startTime", "endTime", "participant", "activityowner",
            "createdBy", "content", "extensions", "agentId", "taskDetail", "triggerAt");
    private static final int INSERT_GROUP = 256;
    private final WorkbenchCalendarStore store;
    private final WorkbenchTaskJson json;

    public WorkbenchCalendarRegistration(WorkbenchCalendarStore store, WorkbenchTaskJson json) {
        this.store = store;
        this.json = json;
    }

    public record Result(boolean created, ObjectNode response) { }
    private record Batch(List<Map<String, Object>> rows, ObjectNode ack) { }

    private record Registration(String calendarId, String tenantId, String appId, String userId,
                                String delegationRef, String creationChatSkillId) { }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result register(String calendarId, ObjectNode body) {
        only(body, BATCH_FIELDS);
        String requestId = required(body, "requestId", 128);
        Registration registration = resolve(calendarId, body);
        var batch = prepare(body.path("activities"), registration);
        String hash = fingerprint(body, registration);
        var receipt = args("tenant", registration.tenantId(), "app", registration.appId(), "requestId", requestId,
                "calendarId", calendarId, "payloadHash", hash, "ackJson", batch.ack().toString());
        if (store.insertReceipt(receipt) == 0) return replay(registration, requestId, hash);
        insert(registration, batch.rows());
        return new Result(true, batch.ack());
    }

    private Registration resolve(String calendarId, ObjectNode body) {
        String tenant = required(body, "tenantId", 64);
        String user = required(body, "userId", 64);
        String app = optional(body, "appId", 128);
        String delegation = optional(body, "delegationRef", Integer.MAX_VALUE);
        var card = valid(calendarId, 64) ? store.calendar(args("tenant", tenant, "calendarId", calendarId)) : null;
        if (card == null || (app != null && !app.equals(card.get("app_id")))) {
            throw new WorkbenchTaskFault(404, "CALENDAR_NOT_FOUND");
        }
        String session = optional(body, "sessionId", 64);
        String run = optional(body, "runId", 64);
        String skill = session == null && run == null ? null : store.creationChatSkill(args("tenant", tenant,
                "user", user, "calendarId", calendarId, "sessionId", session, "runId", run));
        return new Registration(calendarId, tenant, (String) card.get("app_id"), user, delegation, skill);
    }

    private static String optional(ObjectNode body, String name, int max) {
        return body.has(name) ? required(body, name, max) : null;
    }

    private Batch prepare(JsonNode activities, Registration registration) {
        if (!activities.isArray() || activities.isEmpty()) throw bad("activities");
        var rows = new ArrayList<Map<String, Object>>(activities.size());
        var ack = json.object().put("calendarId", registration.calendarId());
        var receipts = ack.putArray("activities");
        for (JsonNode activity : activities) {
            var row = activityRow(activity, registration);
            rows.add(row);
            receipts.addObject().put("activityId", (String) row.get("activityId")).put("version", 1)
                    .put("taskDetail", (String) row.get("taskDetail")).put("triggerAt", activity.get("triggerAt").textValue())
                    .put("dispatchStatus", "PENDING").putNull("taskId");
        }

        return new Batch(rows, ack);
    }

    private String fingerprint(ObjectNode body, Registration registration) {
        // Preserve the original key for batches registered before the change. The card scopes app and tenant.
        // A refreshed reference on a retry must never update the original schedule.
        var request = json.object().put("requestId", body.get("requestId").textValue());
        request.set("activities", body.get("activities"));
        if (body.has("sessionId")) request.set("sessionId", body.get("sessionId"));
        if (body.has("runId")) request.set("runId", body.get("runId"));
        var envelope = json.object().put("calendarId", registration.calendarId()).put("arrangerId", registration.userId())
                .put("registeringSubject", body.path("activities").get(0).path("createdBy").textValue());
        envelope.set("request", request);
        return json.hash(envelope);
    }

    private Result replay(Registration registration, String requestId, String hash) {
        var key = args("tenant", registration.tenantId(), "app", registration.appId(), "requestId", requestId);
        var prior = store.receipt(key);
        if (prior == null || !registration.calendarId().equals(prior.get("calendar_id"))
                || !hash.equals(prior.get("payload_hash"))) {
            throw new WorkbenchTaskFault(409, "CALENDAR_REQUEST_CONFLICT");
        }
        return new Result(false, json.read((String) prior.get("ack_json")));
    }

    private void insert(Registration registration, List<Map<String, Object>> rows) {
        // Keep the SQL parameter count bounded; every group and its receipt share this transaction.
        for (int i = 0; i < rows.size(); i += INSERT_GROUP) {
            var group = rows.subList(i, Math.min(i + INSERT_GROUP, rows.size()));
            int count = store.insertActivities(args("tenant", registration.tenantId(), "app", registration.appId(),
                    "calendarId", registration.calendarId(), "rows", group));
            if (count != group.size()) throw new IllegalStateException("Incomplete calendar registration");
        }
    }

    private Map<String, Object> activityRow(JsonNode activity, Registration registration) {
        only(activity, FIELDS);
        String name = required(activity, "name", 300);
        String creator = required(activity, "createdBy", 128);
        String agent = required(activity, "agentId", 128);
        String detail = required(activity, "taskDetail", Integer.MAX_VALUE);
        var start = WorkbenchCalendarInput.time(activity, "startTime");
        var end = WorkbenchCalendarInput.time(activity, "endTime");
        var trigger = WorkbenchCalendarInput.time(activity, "triggerAt");
        if (!end.isAfter(start)) throw bad("endTime");
        var participants = activity.path("participant");
        if (!participants.isArray()) throw bad("participant");
        for (var id : participants) {
            if (!valid(id.textValue(), 128)) throw bad("participant");
        }
        String owner = activity.has("activityowner") ? required(activity, "activityowner", 128) : null;
        String content = activity.path("content").textValue();
        if (activity.has("content") && (content == null || !WorkbenchCalendarInput.storable(content))) throw bad("content");
        var extensions = activity.get("extensions");
        if (extensions != null && !extensions.isObject()) throw bad("extensions");
        return args("activityId", newId("act"), "name", name, "startTime", start, "endTime", end,
                "participantJson", participants.toString(), "activityowner", owner, "createdBy", creator,
                "content", content, "extensionsJson", extensions == null ? "{}" : extensions.toString(),
                "agentId", agent, "taskDetail", detail, "triggerAt", trigger, "arrangerId", registration.userId(),
                "delegationRef", registration.delegationRef(), "taskOwnerId", registration.userId(),
                "creationChatSkillId", registration.creationChatSkillId());
    }
}
