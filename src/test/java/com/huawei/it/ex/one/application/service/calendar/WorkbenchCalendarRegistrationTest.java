/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.*;

import com.huawei.it.ex.one.application.integration.notification.UserNotificationPublisher;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarStore.CreationChat;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;
import com.huawei.it.ex.one.domain.notification.UserNotification;
import com.huawei.it.ex.one.domain.notification.UserNotificationRecipient;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

class WorkbenchCalendarRegistrationTest {
    private final WorkbenchCalendarStore store = mock(WorkbenchCalendarStore.class);
    private final WorkbenchTaskJson json = new WorkbenchTaskJson(new ObjectMapper());
    private final UserNotificationPublisher notifications = mock(UserNotificationPublisher.class);
    private final WorkbenchCalendarRegistration registration = new WorkbenchCalendarRegistration(store, json, notifications);
    private final ObjectNode body = json.read("""
            {"requestId":"reg-1","activities":[
              {"name":"check","startTime":"2026-12-01T10:00:00+08:00","endTime":"2026-12-01T11:00:00+08:00",
               "triggerAt":"2026-11-30T23:00:00Z","agentId":"target","createdBy":"registrar","participant":["viewer"],
               "activityowner":"manager","content":"display only","taskDetail":"  task A  "},
              {"name":"review","startTime":"2026-12-01T10:00:00+08:00","endTime":"2026-12-01T11:00:00+08:00",
               "triggerAt":"2026-12-01T11:30:00+08:00","agentId":"target","createdBy":"registrar","participant":[],
               "activityowner":"reviewer","taskDetail":"task B"}]}
            """);
    private Map<String, Object> persistedReceipt;
    private List<Map<String, Object>> persistedRows;

    @BeforeEach
    void persistence() {
        when(store.registrationCalendar(anyMap())).thenReturn(
                Map.of("tenant_id", "tenant", "app_id", "finance", "created_by", "arranger"));
        when(store.insertReceipt(anyMap())).thenAnswer(call -> {
            if (persistedReceipt != null) return 0;
            Map<String, Object> batch = call.getArgument(0);
            persistedReceipt = Map.of("calendar_id", batch.get("calendarId"), "payload_hash", batch.get("payloadHash"),
                    "ack_json", batch.get("ackJson"));
            return 1;
        });
        when(store.receipt(anyMap())).thenAnswer(call -> persistedReceipt);
        when(store.insertActivities(anyMap())).thenAnswer(call -> {
            Map<String, List<Map<String, Object>>> batch = call.getArgument(0);
            persistedRows = batch.get("rows");
            return persistedRows.size();
        });
    }

    @Test
    void optionalContextDoesNotChangeReceiptOrOverwriteTheOriginalSchedule() {
        body.put("userId", "arranger").put("delegationRef", "ref-A").put("appId", "finance")
                .put("sessionId", "session").put("runId", "run");
        when(store.creationChat(Map.of("tenant", "tenant", "users", Set.of("arranger"), "calendarId", "cal",
                "sessionId", "session", "runId", "run"))).thenReturn(new CreationChat("origin", "session", "arranger"));
        var first = registration.register("cal", body);
        assertThat(first.created()).isTrue();
        var rows = first.response().withArray("activities");
        assertThat(rows.get(0).path("activityId").asText()).isNotEqualTo(rows.get(1).path("activityId").asText());
        assertThat(rows.get(0).path("taskDetail").asText()).isEqualTo("  task A  ");
        assertThat(rows.get(1).path("taskDetail").asText()).isEqualTo("task B");
        assertThat(rows.get(0).path("taskId").isNull()).isTrue();
        assertThat(rows.get(0).path("version").intValue()).isEqualTo(1);
        assertThat(rows.get(0).path("dispatchStatus").asText()).isEqualTo("PENDING");
        assertThat(persistedRows.getFirst()).containsEntry("taskOwnerId", "arranger").containsEntry("arrangerId", "arranger")
                .containsEntry("creationChatSkillId", "origin").containsEntry("activityowner", "manager")
                .containsEntry("agentId", "target");
        assertThat(persistedRows).allSatisfy(row -> assertThat(row).doesNotContainKey("delegationRef"));
        assertThat(persistedReceipt.get("ack_json").toString()).doesNotContain("delegationRef", "ref-A");
        persistedRows.getFirst().put("taskId", "real-task");
        var replay = registration.register("cal", body.deepCopy().put("delegationRef", "ref-B")
                .put("appId", "other-app").put("sessionId", "other-session").put("runId", "other-run"));
        assertThat(replay.created()).isFalse();
        assertThat(replay.response()).isEqualTo(first.response());
        body.remove(List.of("appId", "sessionId", "runId", "delegationRef"));
        assertThat(registration.register("cal", body).response()).isEqualTo(first.response());
        assertThat(persistedRows.getFirst()).containsEntry("creationChatSkillId", "origin");
        verify(store, times(1)).creationChat(anyMap());
        verify(store, times(1)).insertActivities(anyMap());
    }

    @Test
    void runOnlyNotifiesOncePerActivityAndRecipientWithoutSharingTheArrangersSession() {
        body.put("userId", "arranger").put("runId", "run");
        ((ArrayNode) body.at("/activities/0/participant")).add("viewer").add("arranger");
        when(store.creationChat(argThat(key -> "run".equals(key.get("runId")) && key.get("sessionId") == null)))
                .thenReturn(new CreationChat("origin", "session-from-run", "arranger"));

        var result = registration.register("cal", body);
        var first = result.response().at("/activities/0/activityId").textValue();
        var second = result.response().at("/activities/1/activityId").textValue();
        assertThat(registration.register("cal", body.put("sessionId", "other")).created()).isFalse();

        var arranger = new UserNotificationRecipient("tenant", "arranger");
        for (String id : List.of(first, second)) {
            verify(notifications).publish(arranger, new UserNotification("activity.created",
                    Map.of("activityId", id, "sessionId", "session-from-run")));
        }
        verify(notifications).publish(new UserNotificationRecipient("tenant", "viewer"),
                new UserNotification("activity.created", Map.of("activityId", first)));
        verifyNoMoreInteractions(notifications);
        verify(store).creationChat(anyMap());
        assertThat(persistedReceipt.get("ack_json").toString()).doesNotContain("session-from-run");
    }

    @Test
    void sourceSessionBelongsOnlyToTheMatchedArrangerOnASharedCalendar() {
        body.put("userId", "colleague").put("sessionId", "platform");
        when(store.creationChat(argThat(key -> Set.of("colleague").equals(key.get("users"))
                && "platform".equals(key.get("sessionId")) && key.get("runId") == null)))
                .thenReturn(new CreationChat("origin", "platform", "colleague"));
        body.withArray("activities").remove(0);
        ((ObjectNode) body.at("/activities/0")).remove("activityowner");
        var response = registration.register("cal", body).response();
        String id = response.at("/activities/0/activityId").textValue();
        verify(notifications, only()).publish(new UserNotificationRecipient("tenant", "colleague"),
                new UserNotification("activity.created", Map.of("activityId", id, "sessionId", "platform")));
    }

    @Test
    void incompleteInsertDoesNotPublishAnyActivity() {
        doReturn(1).when(store).insertActivities(anyMap());
        assertThatThrownBy(() -> registration.register("cal", body)).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(notifications);
    }

    @Test
    void changedUserCalendarOrderOrBusinessContentCannotReplay() {
        registration.register("cal", body);
        reject(409, () -> registration.register("cal", body.deepCopy().put("userId", "other-user")));
        reject(409, () -> registration.register("other", body));
        var reordered = body.deepCopy();
        ArrayNode rows = reordered.withArray("activities");
        rows.add(rows.remove(0));
        reject(409, () -> registration.register("cal", reordered));
        ObjectNode changed = body.deepCopy();
        ((ObjectNode) changed.withArray("activities").get(0)).put("content", "changed");
        reject(409, () -> registration.register("cal", changed));
        verify(store, times(1)).insertActivities(anyMap());
    }

    @Test
    void eachActivityUsesItsOwnArrangerAndPreservesItsCreatorAndAgent() {
        ((ObjectNode) body.withArray("activities").get(1)).put("createdBy", "other").put("agentId", "other-target");
        assertThat(registration.register("cal", body).created()).isTrue();
        assertThat(persistedRows.getFirst()).containsEntry("arrangerId", "manager").containsEntry("taskOwnerId", "manager");
        assertThat(persistedRows.get(1)).containsEntry("createdBy", "other").containsEntry("agentId", "other-target")
                .containsEntry("arrangerId", "reviewer").containsEntry("taskOwnerId", "reviewer")
                .doesNotContainKey("delegationRef").containsEntry("creationChatSkillId", null);
        verify(store).registrationCalendar(Map.of("calendarId", "cal"));
        verify(store, never()).calendar(anyMap());
        var retry = body.deepCopy().put("appId", "other-app").put("sessionId", "stale").put("runId", "later");
        retry.put("tenantId", "tenant");
        assertThat(registration.register("cal", retry).created()).isFalse();
        verify(store, never()).creationChat(anyMap());
        verify(store).receipt(Map.of("tenant", "tenant", "app", "finance", "requestId", "reg-1"));
        reject(409, () -> registration.register("cal", retry.put("userId", "manager")));
    }

    @Test
    void mixedBatchOnlySharesSessionAndSkillWithMatchingArranger() {
        body.put("sessionId", "s");
        ((ArrayNode) body.at("/activities/0/participant")).add("manager").add("reviewer");
        when(store.creationChat(argThat(key -> Set.of("manager", "reviewer").equals(key.get("users")))))
                .thenReturn(new CreationChat("review-skill", "s", "reviewer"));

        var result = registration.register("cal", body);
        String first = result.response().at("/activities/0/activityId").textValue();
        String second = result.response().at("/activities/1/activityId").textValue();
        assertThat(persistedRows.getFirst()).containsEntry("creationChatSkillId", null);
        assertThat(persistedRows.get(1)).containsEntry("creationChatSkillId", "review-skill");
        assertThat(registration.register("cal", body).created()).isFalse();
        verify(store, times(1)).creationChat(anyMap());
        for (String user : List.of("viewer", "manager", "reviewer")) {
            verify(notifications).publish(new UserNotificationRecipient("tenant", user),
                    new UserNotification("activity.created", Map.of("activityId", first)));
        }
        verify(notifications).publish(new UserNotificationRecipient("tenant", "reviewer"),
                new UserNotification("activity.created", Map.of("activityId", second, "sessionId", "s")));
        verifyNoMoreInteractions(notifications);
    }

    @Test
    void anExplicitCreatorOverrideCannotReplayAsDifferentActivityOwners() {
        registration.register("cal", body.put("userId", "arranger"));
        body.remove("userId");
        reject(409, () -> registration.register("cal", body));
        verify(store, times(1)).insertActivities(anyMap());
    }

    @Test
    void sameEffectiveArrangerCanReplayWithExplicitUserId() {
        body.withArray("activities").remove(1);
        registration.register("cal", body);
        assertThat(registration.register("cal", body.put("userId", "manager")).created()).isFalse();
        verify(store, times(1)).insertActivities(anyMap());
    }

    @Test
    void anotherArrangerOnSharedCalendarMayStillBeSpecifiedWithoutTenant() {
        body.put("userId", "colleague").put("sessionId", "s").put("runId", "r");
        when(store.creationChat(Map.of("tenant", "tenant", "users", Set.of("colleague"), "calendarId", "cal",
                "sessionId", "s", "runId", "r"))).thenReturn(new CreationChat("skill", "s", "colleague"));
        assertThat(registration.register("cal", body).created()).isTrue();
        assertThat(persistedRows).allSatisfy(row -> assertThat(row)
                .containsEntry("taskOwnerId", "colleague").containsEntry("arrangerId", "colleague")
                .containsEntry("creationChatSkillId", "skill"));
        assertThat(registration.register("cal", body.put("tenantId", "tenant")).created()).isFalse();
        body.remove("userId");
        reject(409, () -> registration.register("cal", body));
        verify(store, times(1)).insertActivities(anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"sessionId\":\"s\"}", "{\"runId\":\"r\"}",
            "{\"sessionId\":\"s\",\"runId\":\"r\"}"})
    void acceptsOriginalRequestsForOlderReceiptsWithoutDuplicateActivities(String source) {
        ((ObjectNode) body.at("/activities/1")).remove("activityowner");
        body.setAll(json.read(source));
        var oldEnvelope = json.object().put("calendarId", "cal").put("arrangerId", "arranger")
                .put("registeringSubject", "registrar");
        oldEnvelope.set("request", body);
        persistedReceipt = Map.of("calendar_id", "cal", "payload_hash", json.hash(oldEnvelope),
                "ack_json", "{\"calendarId\":\"cal\",\"activities\":[]}");
        assertThat(registration.register("cal", body).created()).isFalse();
        reject(409, () -> registration.register("cal", body.deepCopy().put("userId", "other-user")));
        verify(store, never()).creationChat(anyMap());
        verifyNoInteractions(notifications);
        verify(store, never()).insertActivities(anyMap());
    }

    @Test
    void onlyTheCalendarDeterminesTheTenantAndApplication() {
        body.put("tenantId", "other-tenant").put("appId", "other-app");
        assertThat(registration.register("cal", body).created()).isTrue();
        verify(store).insertReceipt(argThat(batch -> "finance".equals(batch.get("app"))
                && "tenant".equals(batch.get("tenant"))));
        verify(store).insertActivities(argThat(batch -> "finance".equals(batch.get("app"))
                && "tenant".equals(batch.get("tenant"))));
        assertThat(persistedRows.getFirst()).containsEntry("arrangerId", "manager");
    }

    @Test
    void unknownCalendarCannotReadOrWriteReceipts() {
        when(store.registrationCalendar(Map.of("calendarId", "missing"))).thenReturn(null);
        reject(404, () -> registration.register("missing", body.put("tenantId", "tenant").put("userId", "user")));
        verify(store, never()).insertReceipt(anyMap());
        verify(store, never()).receipt(anyMap());
        verify(store, never()).insertActivities(anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"requestId", "activities"})
    void requiresRequestIdAndActivities(String field) {
        body.remove(field);
        reject(400, () -> registration.register("cal", body));
        verify(store, never()).insertReceipt(anyMap());
    }

    @Test
    void blankRequestIdIsInvalid() {
        reject(400, () -> registration.register("cal", body.put("requestId", "  ")));
        verify(store, never()).insertReceipt(anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "\"  \"", "\"\"", "42", "false", "{}", "[]"})
    void unusableOptionalContextIsTreatedAsAbsent(String raw) {
        for (String field : List.of("tenantId", "userId", "appId", "sessionId", "runId", "delegationRef")) {
            body.set(field, json.parse(raw));
        }
        assertThat(registration.register("cal", body).created()).isTrue();
        assertThat(persistedRows.getFirst()).doesNotContainKey("delegationRef")
                .containsEntry("creationChatSkillId", null).containsEntry("arrangerId", "manager")
                .containsEntry("taskOwnerId", "manager");
        assertThat(persistedRows.get(1)).containsEntry("arrangerId", "reviewer").containsEntry("taskOwnerId", "reviewer");
        verify(store, never()).creationChat(anyMap());
    }

    @Test
    void unmatchedSourceAndLongContextDoNotBlockRegistration() {
        String longId = "x".repeat(256);
        body.put("appId", longId).put("sessionId", longId).put("runId", longId).put("delegationRef", "a\0b");
        assertThat(registration.register("cal", body).created()).isTrue();
        assertThat(persistedRows.getFirst()).containsEntry("creationChatSkillId", null)
                .doesNotContainKey("delegationRef");
        verify(notifications, times(3)).publish(any(), argThat(message ->
                message.type().equals("activity.created") && message.data().keySet().equals(java.util.Set.of("activityId"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"creationChatSkillId", "dispatchSkillId", "arrangerId", "triggerId", "taskId", "allowedAgentIds"})
    void rejectsServerFieldsOnBatch(String field) {
        reject(400, () -> registration.register("cal", body.put(field, "spoofed")));
        verify(store, never()).insertReceipt(anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"triggerAt", "agentId", "taskDetail", "name", "endTime", "createdBy", "participant", "activityowner"})
    void invalidLaterItemRejectsWholeBatchBeforeWriting(String missing) {
        ((ObjectNode) body.withArray("activities").get(1)).remove(missing);
        reject(400, () -> registration.register("cal", body));
        verify(store, never()).insertReceipt(anyMap());
        verify(store, never()).insertActivities(anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"tenantId", "appId", "userId", "delegationRef", "arrangerId", "taskOwnerId", "creationChatSkillId",
            "dispatchSkillId", "activityId", "taskId", "dispatchStatus", "triggerId", "activityCategoryCode"})
    void rejectsUnacceptedAndServerOwnedFields(String name) {
        ((ObjectNode) body.withArray("activities").get(0)).put(name, "spoofed");
        reject(400, () -> registration.register("cal", body));
        verify(store, never()).insertReceipt(anyMap());
    }

    @Test
    void defaultsOnlyTimesWithoutAnOffsetToBeijingTime() {
        var item = (ObjectNode) body.withArray("activities").get(0);
        item.put("startTime", "2024-09-01T00:00:00").put("endTime", "2024-09-30T23:59:59")
                .put("triggerAt", "2026-12-15T14:06:00");
        ((ObjectNode) body.withArray("activities").get(1)).put("startTime", "2026-12-01T07:30:00+05:30")
                .put("triggerAt", "2026-12-15T06:06:00Z");

        registration.register("cal", body);

        assertThat(persistedRows.getFirst())
                .containsEntry("startTime", OffsetDateTime.parse("2024-09-01T00:00:00+08:00"))
                .containsEntry("endTime", OffsetDateTime.parse("2024-09-30T23:59:59+08:00"))
                .containsEntry("triggerAt", OffsetDateTime.parse("2026-12-15T14:06:00+08:00"));
        assertThat(persistedRows.get(1))
                .containsEntry("startTime", OffsetDateTime.parse("2026-12-01T07:30:00+05:30"))
                .containsEntry("triggerAt", OffsetDateTime.parse("2026-12-15T06:06:00Z"));
    }

    @Test
    void rejectsInvalidDateReversedIntervalAndUnrepresentablePrecision() {
        var item = (ObjectNode) body.withArray("activities").get(0);
        for (String value : List.of("2026-12-32T09:00:00", "2026-11-01T00:00:00Z", "2026-12-02T00:00:00.0000001Z")) {
            item.put("endTime", value);
            reject(400, () -> registration.register("cal", body));
        }
        verify(store, never()).insertReceipt(anyMap());
    }

    private static void reject(int status, Runnable work) {
        assertThatThrownBy(work::run).isInstanceOfSatisfying(WorkbenchTaskFault.class,
                fault -> assertThat(fault.status()).isEqualTo(status));
    }
}
