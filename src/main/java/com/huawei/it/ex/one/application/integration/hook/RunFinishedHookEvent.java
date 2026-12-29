/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.hook;

import com.huawei.it.ex.one.domain.chat.ChatInteractionType;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;

import java.time.Instant;

/** 仅 WAITING_USER 附带本次产生的交互信息，不复用上一轮的交互标识。 */
public record RunFinishedHookEvent(ChatFlowHookContext context, ChatRunStatus status,
                                   Instant startedAt, Instant finishedAt, Long durationMs,
                                   String routeType, String agentCode, String runtimeProvider,
                                   String userMessageId, String assistantMessageId,
                                   String interactionId, ChatInteractionType interactionType) { }
