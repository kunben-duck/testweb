/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import java.util.List;
import java.util.Map;

/** Calendar ingress persistence contract. Reminder rows contain only viewer-safe task IDs. */
public interface WorkbenchCalendarStore {
    record CreationChat(String skillId, String sessionId, String userId) { }

    int insertCalendar(Map<String, Object> args);
    List<Map<String, Object>> listCalendars(Map<String, Object> args);
    Map<String, Object> calendar(Map<String, Object> args);
    Map<String, Object> registrationCalendar(Map<String, Object> key);
    CreationChat creationChat(Map<String, Object> source);
    List<Map<String, Object>> reminders(Map<String, Object> args);
    int insertReceipt(Map<String, Object> args);
    Map<String, Object> receipt(Map<String, Object> args);
    int insertActivities(Map<String, Object> args);
}
