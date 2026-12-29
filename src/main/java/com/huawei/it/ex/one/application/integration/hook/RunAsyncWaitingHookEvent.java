/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.hook;

import java.time.Instant;

/** 异步受理只挂起执行，不结束 Run。 */
public record RunAsyncWaitingHookEvent(ChatFlowHookContext context, String assistantMessageId,
                                       String agentCode, Instant expiresAt) { }
