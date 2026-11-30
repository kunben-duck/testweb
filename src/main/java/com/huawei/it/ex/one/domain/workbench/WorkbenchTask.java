/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.domain.workbench;

import java.util.List;
import java.util.Objects;

/** Authority and business revision of a task, independent of its display fields. */
public record WorkbenchTask(String owner, String agent, WorkbenchStatus status, long version, long assignment) {

    public WorkbenchTask {
        Objects.requireNonNull(owner);
        Objects.requireNonNull(agent);
        Objects.requireNonNull(status);
    }

    public boolean owns(String user) {
        return owner.equals(user);
    }

    public boolean leads(String sender) {
        return agent.equals(sender);
    }

    public boolean current(long expectedVersion, long delegation) {
        return expectedVersion == version && delegation == assignment;
    }

    public long assign(String successor) {
        return leads(successor) ? assignment : Math.incrementExact(assignment);
    }

    public record Settlement(List<String> blockingSteps, List<String> openOperations) {
        public Settlement {
            blockingSteps = List.copyOf(blockingSteps);
            openOperations = List.copyOf(openOperations);
        }

        public boolean complete() {
            return blockingSteps.isEmpty() && openOperations.isEmpty();
        }
    }
}
