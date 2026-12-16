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

import com.huawei.it.ex.one.application.integration.notification.UserNotificationPublisher;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarStore.CreationChat;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;
import com.huawei.it.ex.one.domain.notification.UserNotification;
import com.huawei.it.ex.one.domain.notification.UserNotificationRecipient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@ConditionalOnProperty(prefix = "financeex.workbench", name = {"enabled", "calendar.enabled"}, havingValue = "true")
public class WorkbenchCalendarRegistration {
    private static final String ACTIVITY_CREATED = "activity.created";
    // Keep accepting legacy batch fields. appId and delegationRef are ignored.
    private static final Set<String> BATCH_FIELDS = Set.of("requestId", "activities",
            "tenantId", "userId", "appId", "sessionId", "runId", "delegationRef");
    private static final Set<String> FIELDS = Set.of("name", "startTime", "endTime", "participant", "activityowner",
            "createdBy", "content", "extensions", "agentId", "taskDetail", "triggerAt");
    private static final int INSERT_GROUP = 256;
    private final WorkbenchCalendarStore store;
    private final WorkbenchTaskJson json;
    private final UserNotificationPublisher notifications;

    public WorkbenchCalendarRegistration(WorkbenchCalendarStore store, WorkbenchTaskJson json,
            UserNotificationPublisher notifications) {
        this.store = store;
        this.json = json;
        this.notifications = notifications;
    }

    public record Result(boolean created, ObjectNode response) { }
    private record Batch(List<Map<String, Object>> rows, ObjectNode ack) { }

    private record Registration(String calendarId, String tenantId, String appId, String userId, String calendarCreator) {
        String legacyArranger() { return userId != null ? userId : calendarCreator; }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result register(String calendarId, ObjectNode body) {
        only(body, BATCH_FIELDS);
        String requestId = required(body, "requestId", 128);
        Registration registration = resolve(calendarId, body);
        var activities = body.path("activities");
        var batch = prepare(activities, registration);
        var arrangers = batch.rows().stream().map(row -> (String) row.get("arrangerId")).toList();
        String hash = fingerprint(body, calendarId, arrangers);
        var key = args("tenant", registration.tenantId(), "app", registration.appId(), "requestId", requestId);
        // Older clients could omit both IDs. Only a previously accepted request may replay without an arranger.
        if (arrangers.contains(null)) {
            var prior = store.receipt(key);
            if (prior == null) throw bad("activityowner");
            return replay(registration, body, hash, prior);
        }
        var receipt = args("calendarId", calendarId, "payloadHash", hash, "ackJson", batch.ack().toString());
        receipt.putAll(key);
        if (store.insertReceipt(receipt) == 0) return replay(registration, body, hash, store.receipt(key));
        var source = creationChat(registration, body, arrangers);
        for (var row : batch.rows()) {
            boolean matched = source != null && row.get("arrangerId").equals(source.userId());
            row.put("creationChatSkillId", matched ? source.skillId() : null);
        }
        insert(registration, batch.rows());
        for (int i = 0; i < activities.size(); i++) {
            String activityId = (String) batch.rows().get(i).get("activityId");
            notifyCreated(registration.tenantId(), arrangers.get(i), activityId,
                    activities.get(i).path("participant"), source);
        }
        return new Result(true, batch.ack());
    }

    private Registration resolve(String calendarId, ObjectNode body) {
        var card = valid(calendarId, 64) ? store.registrationCalendar(args("calendarId", calendarId)) : null;
        if (card == null) throw new WorkbenchTaskFault(404, "CALENDAR_NOT_FOUND");
        String user = body.path("userId").textValue();
        return new Registration(calendarId, (String) card.get("tenant_id"), (String) card.get("app_id"),
                valid(user, 128) ? user : null, (String) card.get("created_by"));
    }

    private CreationChat creationChat(Registration registration, ObjectNode body, List<String> arrangers) {
        String session = hint(body, "sessionId");
        String run = hint(body, "runId");
        return session == null && run == null ? null : store.creationChat(args(
                "tenant", registration.tenantId(), "users", new LinkedHashSet<>(arrangers),
                "calendarId", registration.calendarId(), "sessionId", session, "runId", run));
    }

    private void notifyCreated(String tenantId, String arranger, String activityId, JsonNode participants,
                               CreationChat source) {
        var recipients = new LinkedHashSet<String>();
        recipients.add(arranger);
        for (var participant : participants) {
            recipients.add(participant.textValue());
        }
        // 登记会话仅对安排人可见，与日程到点后新建的执行会话无关。
        String sessionId = source != null && arranger.equals(source.userId()) ? source.sessionId() : null;
        var activity = new UserNotification(ACTIVITY_CREATED, Map.of("activityId", activityId));
        for (String userId : recipients) {
            var notification = userId.equals(arranger) && sessionId != null && !sessionId.isBlank()
                    ? new UserNotification(ACTIVITY_CREATED, Map.of("activityId", activityId, "sessionId", sessionId))
                    : activity;
            notifications.publish(new UserNotificationRecipient(tenantId, userId), notification);
        }
    }

    private static String hint(ObjectNode body, String name) {
        String value = body.path(name).textValue();
        return value == null || value.isBlank() || !WorkbenchCalendarInput.storable(value) ? null : value;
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

    private String fingerprint(ObjectNode body, String calendarId, List<String> arrangers) {
        var envelope = json.object().put("calendarId", calendarId).put("requestId", body.get("requestId").textValue());
        envelope.set("activities", body.get("activities"));
        envelope.set("arrangerIds", json.tree(arrangers));
        return json.hash(envelope);
    }

    private String legacyFingerprint(ObjectNode body, Registration registration, boolean includeChat) {
        var request = json.object().put("requestId", body.get("requestId").textValue());
        request.set("activities", body.get("activities"));
        // Only old receipts included the conversation identifiers. Never write that format again.
        if (includeChat && body.has("sessionId")) request.set("sessionId", body.get("sessionId"));
        if (includeChat && body.has("runId")) request.set("runId", body.get("runId"));
        var envelope = json.object().put("calendarId", registration.calendarId()).put("arrangerId", registration.legacyArranger())
                .put("registeringSubject", body.path("activities").get(0).path("createdBy").textValue());
        envelope.set("request", request);
        return json.hash(envelope);
    }

    private Result replay(Registration registration, ObjectNode body, String hash, Map<String, Object> prior) {
        if (prior == null || !registration.calendarId().equals(prior.get("calendar_id"))
                || !matchesReceipt(prior.get("payload_hash"), hash, body, registration)) {
            throw new WorkbenchTaskFault(409, "CALENDAR_REQUEST_CONFLICT");
        }
        return new Result(false, json.read((String) prior.get("ack_json")));
    }

    private boolean matchesReceipt(Object saved, String hash, ObjectNode body, Registration registration) {
        if (hash.equals(saved) || legacyFingerprint(body, registration, false).equals(saved)) return true;
        return (body.has("sessionId") || body.has("runId"))
                && legacyFingerprint(body, registration, true).equals(saved);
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
        String arranger = registration.userId() != null ? registration.userId() : owner;
        String content = activity.path("content").textValue();
        if (activity.has("content") && (content == null || !WorkbenchCalendarInput.storable(content))) throw bad("content");
        var extensions = activity.get("extensions");
        if (extensions != null && !extensions.isObject()) throw bad("extensions");
        return args("activityId", newId("act"), "name", name, "startTime", start, "endTime", end,
                "participantJson", participants.toString(), "activityowner", owner, "createdBy", creator,
                "content", content, "extensionsJson", extensions == null ? "{}" : extensions.toString(),
                "agentId", agent, "taskDetail", detail, "triggerAt", trigger, "arrangerId", arranger,
                "taskOwnerId", arranger);
    }
}
