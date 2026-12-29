/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.hook;

import com.huawei.it.ex.one.domain.chat.ChatRunMode;

import java.time.Instant;

/** Run 准入时可能尚未选择路由。 */
public record RunStartedHookEvent(ChatFlowHookContext context, ChatRunMode runMode, String userMessageId,
                                  Instant startedAt, String routeType, String agentCode) { }
