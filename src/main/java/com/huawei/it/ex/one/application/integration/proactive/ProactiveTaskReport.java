/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.proactive;

/** Immutable first-Run projection. Never log this record or its fields. */
public record ProactiveTaskReport(
        String globalUserId, String employeeName, String employeeNumber, String entrance, String appId,
        String triggerType, String appName, String sessionId, String queryMessageId, String queryContent,
        String hasAttachment, int nodeOrder, String selectionMethod, String isPassClear, String lastAgentName,
        String lastAgentId, String lastMessageId, String contentText, String errorCode, String errorMessage,
        String subScreenId, String sessionTitle, String selectedSkillId, String selectedSkillName,
        String selectedSkillIsReject) {
}
