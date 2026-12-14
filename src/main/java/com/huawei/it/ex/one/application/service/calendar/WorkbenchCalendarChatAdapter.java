/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import com.huawei.it.ex.one.application.service.chat.WorkbenchCalendarChatLauncher;
import com.huawei.it.ex.one.application.service.security.PermissionChecker;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(prefix = "financeex.workbench", name = {"enabled", "calendar.enabled"}, havingValue = "true")
public class WorkbenchCalendarChatAdapter implements WorkbenchCalendarChatPort {
    private final WorkbenchCalendarChatStore mapper;
    private final WorkbenchCalendarChatLauncher chat;
    private final PermissionChecker permissions;
    private final boolean durableHistory;

    public WorkbenchCalendarChatAdapter(WorkbenchCalendarChatStore mapper, WorkbenchCalendarChatLauncher chat,
                                        PermissionChecker permissions,
                                        @Value("${financeex.memory.short-term.storage.database-required:false}")
                                        boolean durableHistory) {
        this.mapper = mapper;
        this.chat = chat;
        this.permissions = permissions;
        this.durableHistory = durableHistory;
    }

    @Override
    @Transactional(propagation = Propagation.NEVER)
    public Result dispatch(Claim claim) {
        Result previous = state(claim);
        if (previous != null) return previous;
        if (!durableHistory) return currentOr(claim, Result.HISTORY_REQUIRED);
        var invocation = new WorkbenchCalendarInvocation(claim);
        try {
            permissions.checkChatPermission(invocation.user());
        } catch (RuntimeException denied) {
            return currentOr(claim, Result.CHAT_ACCESS_DENIED);
        }
        try {
            // Only the persisted first-event handoff is awaited; the chat service owns the SSE subscription.
            var result = chat.startRun(invocation).block();
            return result != null ? Result.ADMITTED : currentOr(claim, Result.VERIFYING);
        } catch (RuntimeException failure) {
            // A lost first-event handoff cannot establish that no request was made.
            return currentOr(claim, Result.VERIFYING);
        }
    }

    private Result currentOr(Claim claim, Result fallback) {
        Result current = state(claim);
        return current == null ? fallback : current;
    }

    private Result state(Claim claim) {
        String value = mapper.eligibility(claim);
        return value == null ? Result.STALE_CLAIM : "READY".equals(value) ? null : Result.valueOf(value);
    }
}
