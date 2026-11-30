/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.domain.workbench;

import java.util.Objects;
import java.util.Set;

/** The operation identity is immutable, including on receipt lookup after handoff. */
public record WorkbenchTaskOperation(String scope, String stepId, String agentId, long assignmentVersion, String status,
        long lastFrameNo, long inputBytes, String checkpointJson) {
    public boolean ownedBy(String requestedScope, String step, String agent, long assignment) {
        return scope.equals(requestedScope) && Objects.equals(stepId, step) && agentId.equals(agent)
                && assignmentVersion == assignment;
    }

    public boolean accepts(String taskStatus, String stepStatus) {
        if (!"RUNNING".equals(status)) {
            return false;
        }
        if (!active(taskStatus, stepId == null)) {
            return false;
        }
        return stepId == null || active(stepStatus, false);
    }

    private boolean active(String state, boolean planning) {
        return "RUNNING".equals(state) || planning && "PENDING".equals(state)
                || lastFrameNo > 0 && state != null && Set.of("PAUSED", "WAITING_HUMAN").contains(state);
    }

    public long expectedFrame() {
        return Math.incrementExact(lastFrameNo);
    }

    public long bytesAfter(long batchBytes) {
        return Math.addExact(inputBytes, batchBytes);
    }
}
