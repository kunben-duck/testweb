/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarStore;

import org.apache.ibatis.annotations.Mapper;

import java.util.List;
import java.util.Map;

@Mapper
public interface WorkbenchCalendarMapper extends WorkbenchCalendarStore {
    /**
     * Insert a tenant-shared card. Names are not unique.
     * @param card calendarId, tenant, app, calendarname, user
     */
    int insertCalendar(Map<String, Object> card);

    /**
     * Read only card identifiers and display names.
     * @param scope tenant
     */
    List<Map<String, Object>> listCalendars(Map<String, Object> scope);

    /**
     * Resolve the card's application within the specified tenant.
     * @param scope tenant, calendarId
     */
    Map<String, Object> calendar(Map<String, Object> scope);

    /**
     * Resolve the registration scope. Only legacy receipt matching needs the calendar creator.
     * @param key calendarId
     */
    Map<String, Object> registrationCalendar(Map<String, Object> key);

    /**
     * Read the platform session and skill for the specified run, or the sole active run of a session.
     * @param source tenant, users (distinct arrangers), calendarId, sessionId, runId
     */
    CreationChat creationChat(Map<String, Object> source);

    /**
     * Page reminders visible to the calendar creator, activity arranger or participant.
     * Task permissions independently control whether to return the linked task ID.
     * @param page tenant, calendarId, user, afterTime, afterId, take
     */
    List<Map<String, Object>> reminders(Map<String, Object> page);

    /**
     * Compete for the registration key before inserting activities in the same transaction.
     * @param batch tenant, app, requestId, calendarId, payloadHash, ackJson
     * @return 1 if claimed, 0 if another committed batch owns the key
     */
    int insertReceipt(Map<String, Object> batch);

    /**
     * Read the winner's immutable response, never current activity state.
     * @param key tenant, app, requestId
     */
    Map<String, Object> receipt(Map<String, Object> key);

    /**
     * Insert a validated, nonempty registration batch; the database supplies initial dispatch state.
     * @param batch tenant, app, calendarId, rows
     */
    int insertActivities(Map<String, Object> batch);
}
