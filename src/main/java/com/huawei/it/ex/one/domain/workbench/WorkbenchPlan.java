/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.domain.workbench;

import java.util.HashSet;
import java.util.Set;

/** A plan change set versions each affected step once, even if several changes address it. */
public final class WorkbenchPlan {
    private final Set<String> changedSteps = new HashSet<>();
    private final Set<String> removedGroups = new HashSet<>();

    public long revision(String stepId, long previous) {
        return changedSteps.add(stepId) ? Math.incrementExact(previous) : previous;
    }

    public void removeGroup(String id) {
        removedGroups.add(id);
    }

    public Set<String> revisedSteps() {
        return Set.copyOf(changedSteps);
    }

    public Set<String> groupsRequiringEmptyCheck() {
        return Set.copyOf(removedGroups);
    }
}
