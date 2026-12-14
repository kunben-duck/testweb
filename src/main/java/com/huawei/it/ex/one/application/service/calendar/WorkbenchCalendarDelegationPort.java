/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/** Exchange a protected reference, never a browser credential. Null means no authorized grant. */
public interface WorkbenchCalendarDelegationPort {
    String PURPOSE = "WORKBENCH_CALENDAR_TASK_CREATE";

    Grant exchange(WorkbenchCalendarChatPort.Claim claim);

    record Grant(UserContext user, String appId, String skillId, String purpose, boolean scheduledTaskCreation,
                 boolean triggerDeduplication, boolean historyAllowed, Instant expiresAt,
                 @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String bearer) {
        boolean permits(WorkbenchCalendarChatPort.Claim claim) {
            return matchesUser(claim) && matchesScope(claim) && scheduledTaskCreation
                    && triggerDeduplication && historyAllowed && validBearer();
        }

        private boolean matchesUser(WorkbenchCalendarChatPort.Claim claim) {
            return user != null && user.userId() != null && !user.userId().isBlank()
                    && claim.tenantId().equals(user.tenantId()) && claim.arrangerUserId().equals(user.ownerUserId());
        }

        private boolean matchesScope(WorkbenchCalendarChatPort.Claim claim) {
            return claim.appId().equals(appId) && claim.dispatchSkillId().equals(skillId) && PURPOSE.equals(purpose);
        }

        private boolean validBearer() {
            Instant now = Instant.now();
            return expiresAt != null && expiresAt.isAfter(now) && !expiresAt.isAfter(now.plusSeconds(900))
                    && bearer != null && bearer.length() <= 8192 && bearer.matches("[a-zA-Z0-9._~+/=-]+");
        }

        @Override public String toString() { return "CalendarDelegationGrant[redacted]"; }
    }
}
