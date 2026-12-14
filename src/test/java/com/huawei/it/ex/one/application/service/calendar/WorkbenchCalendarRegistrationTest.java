/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.*;

import com.huawei.it.ex.one.application.service.calendar.CalendarRegistrationAuthority.Grant;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;

class WorkbenchCalendarRegistrationTest {
    private final WorkbenchCalendarStore store = mock(WorkbenchCalendarStore.class);
    private final WorkbenchTaskJson json = new WorkbenchTaskJson(new ObjectMapper());
    private final WorkbenchCalendarRegistration registration = new WorkbenchCalendarRegistration(store, json);
    private final Grant grant = grant("cal", "arranger", "ref-A");
    private final ObjectNode body = json.read("""
            {"requestId":"reg-1","activities":[
              {"name":"check","startTime":"2026-12-01T10:00:00+08:00","endTime":"2026-12-01T11:00:00+08:00",
               "triggerAt":"2026-11-30T23:00:00Z","agentId":"target","createdBy":"registrar","participant":["viewer"],
               "activityowner":"manager","content":"display only","taskDetail":"  task A  "},
              {"name":"review","startTime":"2026-12-01T10:00:00+08:00","endTime":"2026-12-01T11:00:00+08:00",
               "triggerAt":"2026-12-01T11:30:00+08:00","agentId":"target","createdBy":"registrar","participant":[],
               "taskDetail":"task B"}]}
            """);
    private Map<String, Object> persistedReceipt;
    private List<Map<String, Object>> persistedRows;

    @BeforeEach
    void persistence() {
        when(store.calendar(anyMap())).thenReturn(Map.of("app_id", "finance"));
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
    void originalOrderedReceiptIsIndependentOfCurrentStateAndRotatingDelegationReference() {
        var first = registration.register("cal", body, grant);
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
                .containsEntry("delegationRef", "ref-A").containsEntry("agentId", "target");
        persistedRows.getFirst().put("taskId", "real-task");
        var replay = registration.register("cal", body.deepCopy(), grant("cal", "arranger", "ref-B"));
        assertThat(replay.created()).isFalse();
        assertThat(replay.response()).isEqualTo(first.response());
        verify(store, times(1)).insertActivities(anyMap());
    }

    @Test
    void changedPrincipalCalendarOrderOrBusinessContentCannotReplay() {
        registration.register("cal", body, grant);
        reject(409, () -> registration.register("cal", body, grant("cal", "other-user", "ref-A")));
        reject(409, () -> registration.register("other", body, grant("other", "arranger", "ref-A")));
        var reordered = body.deepCopy();
        ArrayNode rows = reordered.withArray("activities");
        rows.add(rows.remove(0));
        reject(409, () -> registration.register("cal", reordered, grant));
        ObjectNode changed = body.deepCopy();
        ((ObjectNode) changed.withArray("activities").get(0)).put("content", "changed");
        reject(409, () -> registration.register("cal", changed, grant));
        verify(store, times(1)).insertActivities(anyMap());
    }

    @Test
    void deniedAgentCreatorDelegationOrAppCannotReadPriorReceipt() {
        registration.register("cal", body, grant);
        reject(403, () -> registration.register("cal", body, grant("other", "arranger", "ref")));
        reject(403, () -> registration.register("cal", body, grant("cal", "arranger", " ")));
        reject(403, () -> registration.register("cal", body, new Grant("cal", "tenant", "finance", "u", "ref",
                "registrar", null, Set.of("other-target"))));
        reject(403, () -> registration.register("cal", body, new Grant("cal", "tenant", "finance", "u", "ref",
                "other-registrar", null, Set.of("target"))));
        when(store.calendar(anyMap())).thenReturn(Map.of("app_id", "other")).thenReturn(null);
        reject(403, () -> registration.register("cal", body, grant));
        reject(404, () -> registration.register("cal", body, grant));
        verify(store, never()).receipt(anyMap());
        verify(store, times(1)).insertReceipt(anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"triggerAt", "agentId", "taskDetail", "name", "endTime", "createdBy", "participant"})
    void invalidLaterItemRejectsWholeBatchBeforeWriting(String missing) {
        ((ObjectNode) body.withArray("activities").get(1)).remove(missing);
        reject(400, () -> registration.register("cal", body, grant));
        verify(store, never()).insertReceipt(anyMap());
        verify(store, never()).insertActivities(anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"tenantId", "appId", "delegationRef", "arrangerId", "taskOwnerId", "creationChatSkillId",
            "dispatchSkillId", "activityId", "taskId", "dispatchStatus", "triggerId", "activityCategoryCode"})
    void rejectsUnacceptedAndServerOwnedFields(String name) {
        ((ObjectNode) body.withArray("activities").get(0)).put(name, "spoofed");
        reject(400, () -> registration.register("cal", body, grant));
        verify(store, never()).insertReceipt(anyMap());
    }

    @Test
    void rejectsMissingZoneReversedIntervalAndUnrepresentablePrecision() {
        var item = (ObjectNode) body.withArray("activities").get(0);
        for (String value : List.of("2026-12-01T09:00:00", "2026-11-01T00:00:00Z", "2026-12-02T00:00:00.0000001Z")) {
            item.put("endTime", value);
            reject(400, () -> registration.register("cal", body, grant));
        }
        verify(store, never()).insertReceipt(anyMap());
    }

    private static Grant grant(String calendar, String arranger, String reference) {
        return new Grant(calendar, "tenant", "finance", arranger, reference, "registrar", "origin", Set.of("target"));
    }

    private static void reject(int status, Runnable work) {
        assertThatThrownBy(work::run).isInstanceOfSatisfying(WorkbenchTaskFault.class,
                fault -> assertThat(fault.status()).isEqualTo(status));
    }
}
