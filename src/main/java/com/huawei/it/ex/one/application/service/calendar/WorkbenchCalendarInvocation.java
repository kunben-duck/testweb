/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import com.huawei.it.ex.one.application.integration.agent.DomainAgentRequest;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatCommand;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Process-local authority for exactly one query. Not reconstructed from persisted metadata. */
public final class WorkbenchCalendarInvocation {
    private final WorkbenchCalendarChatPort.Claim claim;
    private final WorkbenchCalendarDelegationPort.Grant grant;
    private final AtomicBoolean submitted = new AtomicBoolean();
    private final AtomicReference<Ids> admission = new AtomicReference<>();

    WorkbenchCalendarInvocation(WorkbenchCalendarChatPort.Claim claim, WorkbenchCalendarDelegationPort.Grant grant) {
        this.claim = claim;
        this.grant = grant;
    }

    WorkbenchCalendarChatPort.Claim claim() { return claim; }
    WorkbenchCalendarDelegationPort.Grant grant() { return grant; }
    public UserContext user() { return grant.user(); }
    public ChatCommand command() { return claim.command(null); }

    public void committed(String session, String run, String message) {
        if (!admission.compareAndSet(null, new Ids(session, run, message))) {
            throw new IllegalStateException("Calendar invocation already admitted");
        }
    }

    public Map<String, String> trigger(DomainAgentRequest request) {
        var ids = new Ids(request.sessionId(), request.runId(), request.messageId());
        if (!ids.equals(admission.get()) || !grant.permits(claim) || !sameUser(request.user())
                || !claim.dispatchSkillId().equals(request.domainAgentId()) || !claim.taskDetail().equals(request.query())) {
            throw new IllegalStateException("Calendar query does not match delegated scope");
        }
        return Map.of("activityId", claim.activityId(), "triggerId", claim.triggerId());
    }

    private boolean sameUser(UserContext user) {
        return user != null && claim.tenantId().equals(user.tenantId()) && claim.arrangerUserId().equals(user.ownerUserId());
    }

    private record Ids(String session, String run, String message) {}

    public String takeBearer() {
        if (admission.get() == null || !grant.permits(claim) || Instant.now().isAfter(claim.firstSendDeadline())
                || !submitted.compareAndSet(false, true)) {
            throw new IllegalStateException("Calendar delegation no longer available");
        }
        return grant.bearer();
    }
}
