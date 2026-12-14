/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatRunMode;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** An existing admission is never posted again, including after a crash before the HTTP request. */
public interface WorkbenchCalendarChatPort {
    Result dispatch(Claim claim);

    enum Result { ADMITTED, ALREADY_ADMITTED, CHAT_ACCESS_DENIED, HISTORY_REQUIRED, STALE_CLAIM, VERIFYING, MISSED }

    record Claim(String tenantId, String appId, String activityId, String triggerId, String arrangerUserId,
                 String dispatchSkillId, String taskDetail, String leaseOwner,
                 long leaseVersion, Instant firstSendDeadline) {
        ChatCommand command(String sessionId) {
            return new ChatCommand(triggerId, tenantId, arrangerUserId, sessionId, null, null, taskDetail,
                    List.of(), Map.of(), "DOMAIN_AGENT", dispatchSkillId, ChatRunMode.NEXT,
                    null, null, null, null, null, null, null, Map.of(), appId, null);
        }

        @Override public String toString() { return "CalendarChatClaim[activityId=" + activityId + "]"; }
    }
}
