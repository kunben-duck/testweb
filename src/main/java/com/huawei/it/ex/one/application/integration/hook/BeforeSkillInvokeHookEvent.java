/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.hook;

/** 一次调用尝试。DomainAgent 只填 skillId，Relay 专家只填 roleName，Delegate 两者均为空。 */
public record BeforeSkillInvokeHookEvent(
        ChatFlowHookContext context,
        String targetType,
        String invocationType,
        String skillId,
        String roleName,
        String routeSource,
        String userMessageId,
        String interactionId
) { }
