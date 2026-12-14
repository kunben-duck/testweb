/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.args;
import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.bad;
import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.newId;

import com.huawei.it.ex.one.application.service.workbench.WorkbenchQueryCursor;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;
import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;

import java.sql.Timestamp;

@Service
@ConditionalOnProperty(prefix = "financeex.workbench", name = {"enabled", "calendar.enabled"}, havingValue = "true")
public class WorkbenchCalendarService {
    private final WorkbenchCalendarStore store;
    private final WorkbenchCalendarProperties properties;
    private final WorkbenchQueryCursor cursors;
    private final WorkbenchTaskJson json;

    public WorkbenchCalendarService(WorkbenchCalendarStore store, WorkbenchCalendarProperties properties,
            WorkbenchQueryCursor cursors, WorkbenchTaskJson json) {
        this.store = store;
        this.properties = properties;
        this.cursors = cursors;
        this.json = json;
    }

    public ObjectNode create(UserContext user, ObjectNode body) {
        WorkbenchCalendarInput.only(body, Set.of("calendarname"));
        String name = WorkbenchCalendarInput.required(body, "calendarname", 300);
        String app = properties.getAppByTenant().get(user.tenantId());
        if (!WorkbenchCalendarInput.valid(app, 128)) throw new WorkbenchTaskFault(503, "CALENDAR_APP_NOT_CONFIGURED");
        String id = newId("cal");
        store.insertCalendar(args("tenant", user.tenantId(), "app", app, "user", user.ownerUserId(),
                "calendarId", id, "calendarname", name));
        return card(id, name);
    }

    public ObjectNode list(UserContext user) {
        var result = json.object();
        var items = result.putArray("items");
        for (var row : store.listCalendars(args("tenant", user.tenantId()))) {
            items.add(card((String) row.get("calendar_id"), (String) row.get("calendar_name")));
        }
        return result;
    }

    private ObjectNode card(String id, String name) {
        return json.object().put("calendarId", id).put("calendarname", name);
    }

    public ObjectNode reminders(UserContext user, String calendarId, int limit, String cursor) {
        if (limit < 1 || limit > 200) throw bad("limit");
        if (!WorkbenchCalendarInput.valid(calendarId, 64)
                || store.calendar(args("tenant", user.tenantId(), "calendarId", calendarId)) == null) {
            throw new WorkbenchTaskFault(404, "CALENDAR_NOT_FOUND");
        }
        // Shared calendar tokens locate a row; they never grant the issuing user's task permissions.
        String binding = json.hash(json.object().put("resource", "calendar-reminders/v1")
                .put("tenant", user.tenantId()).put("calendar", calendarId));
        var after = position(binding, cursor);
        var rows = store.reminders(args("tenant", user.tenantId(), "calendarId", calendarId, "user", user.ownerUserId(),
                "afterTime", after == null ? null : OffsetDateTime.parse(after.value()),
                "afterId", after == null ? null : after.id(), "take", limit + 1));
        var result = json.object().put("calendarId", calendarId);
        var items = result.putArray("items");
        for (var row : rows.subList(0, Math.min(rows.size(), limit))) {
            items.addObject().put("activityId", (String) row.get("activity_id")).put("name", (String) row.get("name"))
                    .put("startTime", instant(row, "start_time")).put("endTime", instant(row, "end_time"))
                    .put("triggerAt", instant(row, "trigger_at")).put("taskCreated", (boolean) row.get("task_created"))
                    .put("taskId", (String) row.get("task_id"));
        }
        if (rows.size() > limit) {
            var last = rows.get(limit - 1);
            var position = new WorkbenchQueryCursor.Position((String) last.get("activity_id"), instant(last, "start_time"));
            result.put("nextCursor", cursors.encode(binding, position));
        } else {
            result.putNull("nextCursor");
        }
        return result;
    }

    private WorkbenchQueryCursor.Position position(String binding, String cursor) {
        if (cursor == null) return null;
        if (cursor.length() > 4096 || !cursor.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]{43}")) throw bad("cursor");
        var position = cursors.decode(binding, cursor);
        if (!WorkbenchCalendarInput.valid(position.id(), 64) || position.value() == null) throw bad("cursor");
        try {
            Instant.parse(position.value());
        } catch (DateTimeParseException ex) {
            throw bad("cursor");
        }
        if (!cursor.equals(cursors.encode(binding, position))) throw bad("cursor");
        return position;
    }

    private static String instant(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value instanceof Timestamp timestamp) return timestamp.toInstant().toString();
        if (value instanceof OffsetDateTime time) return time.toInstant().toString();
        return ((Instant) value).toString();
    }
}
