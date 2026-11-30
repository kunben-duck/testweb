/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.domain.workbench;

import java.util.Set;

/** Facts accepted from an authorized agent; output completion is not a state transition. */
public enum WorkbenchStatus {
    PENDING, RUNNING, WAITING_HUMAN, PAUSED, FAILED, COMPLETED, TERMINATED, SKIPPED;

    public boolean settled() {
        return this == COMPLETED || this == SKIPPED || this == TERMINATED;
    }

    public boolean allows(WorkbenchStatus next, boolean step) {
        if (next == SKIPPED && !step) {
            return false;
        }
        if (next == this) {
            return true;
        }
        return switch (this) {
            case PENDING -> next == RUNNING || next == TERMINATED || next == SKIPPED;
            case RUNNING -> Set.of(WAITING_HUMAN, PAUSED, FAILED, COMPLETED, TERMINATED).contains(next);
            case WAITING_HUMAN, PAUSED -> next == RUNNING || next == FAILED || next == TERMINATED;
            case FAILED -> next == RUNNING || next == TERMINATED || next == SKIPPED;
            default -> false;
        };
    }
}
