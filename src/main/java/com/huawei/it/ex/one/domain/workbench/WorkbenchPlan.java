/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.domain.workbench;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** A plan change set versions each affected step once, even if several changes address it. */
public final class WorkbenchPlan {
    private final Set<String> changedSteps = new HashSet<>();
    private final Set<String> changedGrants = new HashSet<>();
    private final Set<String> removedGroups = new HashSet<>();
    private final Set<String> reorderedGroups = new HashSet<>();
    private final Map<String, Integer> waitEntries = new HashMap<>();
    private final Set<String> stepsWithInlineCards = new HashSet<>();

    public long revision(String stepId, long previous) {
        return changedSteps.add(stepId) ? Math.incrementExact(previous) : previous;
    }

    public void changeGrant(String stepId) {
        changedGrants.add(stepId);
    }

    public boolean grantChanged(String stepId) {
        return changedGrants.contains(stepId);
    }

    /** An event identifies one committed waiting round per step. Cards must retain that round and grant. */
    public boolean recordWaitChange(String stepId, boolean wasWaiting, boolean waiting, boolean grantChanged,
            boolean hasCards) {
        if (stepsWithInlineCards.contains(stepId) && (!waiting || grantChanged)) {
            return false;
        }
        if (waiting && !wasWaiting) {
            waitEntries.merge(stepId, 1, Integer::sum);
        }
        if (hasCards) {
            if (waitEntries.getOrDefault(stepId, 0) > 1) {
                return false;
            }
            stepsWithInlineCards.add(stepId);
        }
        return true;
    }

    public boolean enteredWait(String stepId) {
        return waitEntries.containsKey(stepId);
    }

    public void removeGroup(String id) {
        removedGroups.add(id);
    }

    public void recordStepPlacementChange(String oldGroup, String newGroup) {
        if (oldGroup != null) reorderedGroups.add(oldGroup);
        if (newGroup != null) reorderedGroups.add(newGroup);
    }

    public Set<String> reorderedGroups() {
        return Set.copyOf(reorderedGroups);
    }

    public Set<String> revisedSteps() {
        return Set.copyOf(changedSteps);
    }

    public Set<String> groupsRequiringEmptyCheck() {
        return Set.copyOf(removedGroups);
    }
}
