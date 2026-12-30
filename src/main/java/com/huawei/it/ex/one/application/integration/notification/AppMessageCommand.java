/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.notification;

/** Business locator only. The enterprise adapter owns address and template resolution. */
public record AppMessageCommand(String tenantId, String globalUserId, String businessId, String messageType,
                                String eventKey, String title, String content, Target target) {
    public record Target(String sessionId, String appId, String channel, String messageId, String interactionId) { }
}
