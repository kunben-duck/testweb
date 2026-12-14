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
    private final WorkbenchCalendarDelegationPort delegations;
    private final WorkbenchCalendarChatLauncher chat;
    private final PermissionChecker permissions;
    private final boolean durableHistory;

    public WorkbenchCalendarChatAdapter(WorkbenchCalendarChatStore mapper, WorkbenchCalendarDelegationPort delegations,
                                        WorkbenchCalendarChatLauncher chat, PermissionChecker permissions,
                                        @Value("${financeex.memory.short-term.storage.database-required:false}")
                                        boolean durableHistory) {
        this.mapper = mapper;
        this.delegations = delegations;
        this.chat = chat;
        this.permissions = permissions;
        this.durableHistory = durableHistory;
    }

    @Override
    @Transactional(propagation = Propagation.NEVER)
    public Result dispatch(Claim claim) {
        Result previous = state(claim);
        if (previous != null) return previous;
        if (!durableHistory || claim.delegationRef() == null || claim.delegationRef().isBlank()) {
            return currentOr(claim, Result.AUTH_REQUIRED);
        }
        var invocation = authorize(claim);
        if (invocation == null) return currentOr(claim, Result.AUTH_REQUIRED);
        try {
            // Only the persisted first-event handoff is awaited; the chat service owns the SSE subscription.
            var result = chat.startRun(invocation).block();
            return result != null ? Result.ADMITTED : currentOr(claim, Result.VERIFYING);
        } catch (RuntimeException failure) {
            // A lost first-event handoff cannot establish that no request was made.
            return currentOr(claim, Result.VERIFYING);
        }
    }

    private WorkbenchCalendarInvocation authorize(Claim claim) {
        try {
            var grant = delegations.exchange(claim);
            if (grant == null || !grant.permits(claim)) return null;
            permissions.checkChatPermission(grant.user());
            return new WorkbenchCalendarInvocation(claim, grant);
        } catch (RuntimeException deniedOrUnavailable) {
            // No chat has been admitted here. Do not propagate credential-bearing provider errors.
            return null;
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
