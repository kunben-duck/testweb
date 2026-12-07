/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.domain.workbench;

import java.util.Optional;

/** Agent-reported state changes. Creation and output frames are separate operations. */
public enum WorkbenchChangeKind {
    TASK_UPDATED("task.updated"), TASK_ASSIGNED("task.assigned"), TASK_DELETED("task.deleted"),
    GROUP_UPSERT("group.upsert"), GROUP_REMOVED("group.removed"), STEP_UPSERT("step.upsert"),
    STEP_UPDATED("step.updated"), STEP_REMOVED("step.removed"), STEP_CARD_HANDLED("step.card_handled");

    public enum Placement {
        ALLOWED, HANDOFF_MUST_BE_LAST, DELETE_MUST_BE_ALONE, TERMINAL_MUST_BE_LAST
    }

    private final String wireType;

    WorkbenchChangeKind(String wireType) {
        this.wireType = wireType;
    }

    public String wireType() {
        return wireType;
    }

    public static Optional<WorkbenchChangeKind> fromWireType(String type) {
        for (var kind : values()) {
            if (kind.wireType.equals(type)) {
                return Optional.of(kind);
            }
        }
        return Optional.empty();
    }

    public boolean permitsStatus(WorkbenchStatus status) {
        return this == STEP_CARD_HANDLED || (this == TASK_DELETED ? status.settled() : !status.settled());
    }

    /** For TASK_UPDATED pass the resulting status, after the transition itself was authorized and validated. */
    public Placement placement(WorkbenchStatus status, int index, int size) {
        boolean last = index == size - 1;
        if (this == TASK_ASSIGNED && !last) {
            return Placement.HANDOFF_MUST_BE_LAST;
        }
        if (this == TASK_DELETED && size != 1) {
            return Placement.DELETE_MUST_BE_ALONE;
        }
        if (this == TASK_UPDATED && status.settled() && !last) {
            return Placement.TERMINAL_MUST_BE_LAST;
        }
        return Placement.ALLOWED;
    }

    public boolean mayReport(WorkbenchTask task, String sender, WorkbenchStep step) {
        if (this == STEP_CARD_HANDLED) {
            return step != null && step.delegatedTo(sender, task.assignment());
        }
        return task.leads(sender)
                || (this == STEP_UPDATED && step != null && step.delegatedTo(sender, task.assignment()));
    }
}
