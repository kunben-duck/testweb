/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.domain.chat;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** A user's explicit request, never an authorization. Authority is checked during Run admission. */
public record WorkbenchAction(String action, String requestId, String expectedTaskVersion,
                              @com.fasterxml.jackson.annotation.JsonIgnore String confirmationToken) {
    private static final Set<String> ACTIONS = Set.of("START", "PAUSE", "RESUME", "TERMINATE", "DELETE");
    private static final Set<String> RESERVED = Set.of("workbenchAction", "workbenchCommand", "taskCreationContext", "chatSessionId",
            "taskActionContext", "referenceToken", "taskId", "taskVersion", "expectedTaskVersion",
            "assignmentVersion", "actorUserId", "taskAllowedActions", "confirmationToken");

    public WorkbenchAction {
        if (action == null || !ACTIONS.contains(action)) throw new IllegalArgumentException("INVALID_workbenchAction");
        if (requestId == null || !requestId.matches("[A-Za-z0-9_.-]{1,128}"))
            throw new IllegalArgumentException("INVALID_workbenchAction");
        if (expectedTaskVersion == null || !expectedTaskVersion.matches("[1-9][0-9]{0,18}"))
            throw new IllegalArgumentException("INVALID_workbenchAction");
        Long.parseLong(expectedTaskVersion);
        if (confirmationToken != null && (confirmationToken.isBlank() || confirmationToken.length() > 256)) {
            throw new IllegalArgumentException("INVALID_confirmationToken");
        }
    }

    @Override
    public String toString() { return "WorkbenchAction[" + action + "]"; }

    public boolean destructive() {
        return "TERMINATE".equals(action) || "DELETE".equals(action);
    }

    public static List<String> allowed(String status, boolean owner) {
        if (!owner) return List.of();
        return switch (status) {
            case "PENDING" -> List.of("START", "TERMINATE");
            case "RUNNING" -> List.of("PAUSE", "TERMINATE");
            case "PAUSED" -> List.of("RESUME", "TERMINATE");
            case "WAITING_HUMAN", "FAILED" -> List.of("TERMINATE");
            case "COMPLETED", "TERMINATED" -> List.of("DELETE");
            default -> List.of();
        };
    }

    public static void removeReserved(Map<String, Object> mutable) {
        mutable.keySet().removeAll(RESERVED);
    }
}
