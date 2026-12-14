/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import java.time.Instant;
import java.util.List;

/** Scheduler-only storage. Registration, chat admission and task reconciliation own separate writes. */
public interface ScheduledActivityStore {
    record Candidate(String activityId, String tenantId, String appId, long version) { }

    // For a takeover the owner, agent, skill and query come from the persisted dispatch snapshot.
    record Due(String dispatchStatus, Instant triggerAt, String triggerId, String agentId, String arrangerId,
               String delegationRef, String taskDetail, String creationChatSkillId, String dispatchSkillId,
               boolean possiblySent, long leaseVersion, int attemptCount, Instant dbNow) {
        @Override public String toString() { return "Due[dispatchStatus=" + dispatchStatus + "]"; }
    }

    record Acquisition(Candidate key, boolean first, String triggerId, String skill, String source,
                       String leaseOwner, Instant leaseUntil) { }
    record Stop(Candidate key, String status, String error) { }
    record Completion(WorkbenchCalendarChatPort.Claim claim, String status, String error, long waitMillis) { }

    List<Candidate> scan(int limit);
    Due lockDue(Candidate key);
    int acquire(Acquisition command);
    int stop(Stop command);
    int finish(Completion command);
}
