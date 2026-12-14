/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Claim;

/** Database admission fence shared by the scheduler and the chat transaction. */
public interface WorkbenchCalendarChatStore {
    String eligibility(Claim claim);
    int attach(Claim claim, String sessionId, String runId);
}
