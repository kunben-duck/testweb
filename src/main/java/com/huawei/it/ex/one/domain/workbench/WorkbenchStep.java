/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.domain.workbench;

import java.util.Set;

/** A grant belongs to a particular step and does not survive a handoff by default. */
public record WorkbenchStep(WorkbenchStatus status, Set<String> executors, long grantedAssignment) {
    public WorkbenchStep {
        executors = Set.copyOf(executors);
    }

    public boolean delegatedTo(String sender, long currentAssignment) {
        return currentAssignment == grantedAssignment && executors.contains(sender);
    }

    public boolean sameGrant(WorkbenchStep other) {
        return grantedAssignment == other.grantedAssignment && executors.equals(other.executors);
    }

    public boolean mayRemove(boolean hasHistory) {
        return status.settled() || status == WorkbenchStatus.PENDING && !hasHistory;
    }

    public boolean canFinish(String summary, boolean hasOpenOperation) {
        return status.allows(WorkbenchStatus.COMPLETED, true) && !hasOpenOperation && summary != null
                && !summary.isBlank();
    }
}
