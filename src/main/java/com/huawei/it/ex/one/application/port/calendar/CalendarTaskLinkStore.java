/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.port.calendar;

public interface CalendarTaskLinkStore {
    /** Bind one bounded batch using committed, original task identities. */
    int reconcile(String createdTaskId);
}
