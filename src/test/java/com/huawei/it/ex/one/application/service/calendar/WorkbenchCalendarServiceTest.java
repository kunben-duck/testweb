/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.args;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.*;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchQueryCursor;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;
import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import java.sql.Timestamp;

class WorkbenchCalendarServiceTest {
    private final WorkbenchCalendarStore store = mock(WorkbenchCalendarStore.class);
    private final WorkbenchTaskJson json = new WorkbenchTaskJson(new ObjectMapper());
    private final UserContext user = new UserContext("tenant", "user", "User");
    private final Instant at = Instant.parse("2026-12-01T00:00:00.123456Z");
    private WorkbenchCalendarService service;

    @BeforeEach
    void prepare() {
        var shared = new WorkbenchProperties();
        shared.setSigningKey("test-only-secret-for-calendar-cursors");
        service = new WorkbenchCalendarService(store, new WorkbenchQueryCursor(json, shared), json);
    }

    @Test
    void createUsesTheRequestedAppForEachCalendarAndTheLoggedInIdentity() {
        var first = service.create(user, json.object().put("calendarname", "tax").put("appId", "finance"));
        var second = service.create(user, json.object().put("calendarname", "tax").put("appId", "tax_2.v1-cn"));
        assertThat(first.size()).isEqualTo(2);
        assertThat(first.get("calendarId")).isNotEqualTo(second.get("calendarId"));
        verify(store).insertCalendar(args("tenant", "tenant", "user", "user", "app", "finance",
                "calendarId", first.path("calendarId").textValue(), "calendarname", "tax"));
        verify(store).insertCalendar(args("tenant", "tenant", "user", "user", "app", "tax_2.v1-cn",
                "calendarId", second.path("calendarId").textValue(), "calendarname", "tax"));
    }

    @Test
    void requiredAppIdFollowsTaskIdRulesBeforeWriting() {
        var body = json.object().put("calendarname", "tax");
        for (var request : List.of(body, body.deepCopy().putNull("appId"), body.deepCopy().put("appId", 123),
                body.deepCopy().put("appId", "  "), body.deepCopy().put("appId", "bad/id"),
                body.deepCopy().put("appId", "a".repeat(129)))) {
            assertThatThrownBy(() -> service.create(user, request)).isInstanceOfSatisfying(WorkbenchTaskFault.class,
                    fault -> {
                        assertThat(fault.status()).isEqualTo(400);
                        assertThat(fault.getMessage()).isEqualTo("INVALID_appId");
                    });
        }
        verify(store, never()).insertCalendar(anyMap());
        service.create(user, body.put("appId", "a".repeat(128)));
        verify(store).insertCalendar(anyMap());
    }

    @Test
    void createStillRequiresANameAndRejectsClientSuppliedIdentity() {
        var body = json.object().put("appId", "finance");
        reject(400, () -> service.create(user, body));
        reject(400, () -> service.create(user, body.put("calendarname", "  ")));
        body.put("calendarname", "tax");
        for (var field : List.of("tenantId", "userId", "createdBy")) {
            reject(400, () -> service.create(user, body.deepCopy().put(field, "other")));
        }
        verify(store, never()).insertCalendar(anyMap());
    }

    @Test
    void tenantListHasNoCreatorOrAppFilter() {
        when(store.listCalendars(Map.of("tenant", "tenant"))).thenReturn(List.of(
                Map.of("calendar_name", "tax", "calendar_id", "cal2", "created_by", "not-user", "app_id", "other-app")));
        assertThat(service.list(user)).isEqualTo(json.read("""
                {"items":[{"calendarId":"cal2","calendarname":"tax"}]}"""));
    }

    @Test
    void reminderCursorIsBoundToTheViewerTenantAndCalendar() {
        when(store.calendar(anyMap())).thenReturn(Map.of("app_id", "finance"));
        when(store.reminders(anyMap())).thenReturn(List.of(row("A", false, null), row("B", true, null), row("C", true, "task-3")))
                .thenReturn(List.of(row("C", true, "task-3")));
        var first = service.reminders(user, "cal", 2, null);
        var items = first.withArray("items");
        assertThat(items.size()).isEqualTo(2);
        assertThat(items.get(0).path("taskCreated").booleanValue()).isFalse();
        assertThat(items.get(1).path("taskCreated").booleanValue()).isTrue();
        assertThat(items.get(1).path("taskId").isNull()).isTrue();
        assertThat(items.get(1).size()).isEqualTo(7);
        String cursor = first.path("nextCursor").textValue();
        var nextUser = new UserContext("tenant", "other-viewer", "Other");
        reject(400, () -> service.reminders(nextUser, "cal", 2, cursor));
        var second = service.reminders(user, "cal", 2, cursor);
        assertThat(second.path("nextCursor").isNull()).isTrue();
        assertThat(second.withArray("items").get(0).path("taskId").textValue()).isEqualTo("task-3");
        verify(store).reminders(args("tenant", "tenant", "calendarId", "cal", "user", "user",
                "afterTime", OffsetDateTime.parse(at.toString()), "afterId", "B", "take", 3));
        reject(400, () -> service.reminders(user, "other", 2, cursor));
        reject(400, () -> service.reminders(new UserContext("elsewhere", "user", "User"), "cal", 2, cursor));
        reject(400, () -> service.reminders(user, "cal", 2, cursor + "="));
        reject(400, () -> service.reminders(user, "cal", 2, "bad" + cursor));
        verify(store, times(2)).reminders(anyMap());
    }

    @Test
    void emptyCalendarDiffersFromUnknownOrCrossTenantCalendar() {
        when(store.calendar(anyMap())).thenReturn(null);
        when(store.calendar(Map.of("tenant", "tenant", "calendarId", "cal"))).thenReturn(Map.of("app_id", "finance"));
        assertThat(service.reminders(user, "cal", 50, null)).isEqualTo(json.read("""
                {"calendarId":"cal","items":[],"nextCursor":null}"""));
        reject(404, () -> service.reminders(user, "unknown", 50, null));
        reject(404, () -> service.reminders(new UserContext("other", "user", "User"), "cal", 50, null));
        reject(400, () -> service.reminders(user, "cal", 201, null));
    }

    private Map<String, Object> row(String id, boolean created, String visibleId) {
        return args("activity_id", id, "name", "reminder", "start_time", Timestamp.from(at), "end_time", at.plusSeconds(30),
                "trigger_at", at, "task_created", created, "task_id", visibleId, "task_detail", "private");
    }

    private static void reject(int status, Runnable work) {
        assertThatThrownBy(work::run).isInstanceOfSatisfying(WorkbenchTaskFault.class,
                fault -> assertThat(fault.status()).isEqualTo(status));
    }
}
