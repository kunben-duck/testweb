/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.hook;

import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeInteractionResponseRequest;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeRequest;
import com.huawei.it.ex.one.application.integration.intent.IntentAgentRouteRequest;
import com.huawei.it.ex.one.domain.chat.ChatInteractionRequest;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;
import com.huawei.it.ex.one.domain.intent.IntentRecognitionRecord;

import java.time.Instant;

/** 主流程内部采集入口。入参只用于同步提取摘要，不能直接交给处理器或后台队列。 */
public interface ChatFlowHookPublisher {
    ChatFlowHookPublisher NOOP = new ChatFlowHookPublisher() { };

    default void runStarted(ChatRun run) { }

    default void beforeIntent(IntentAgentRouteRequest request) { }

    default void intentRecorded(IntentRecognitionRecord record) { }

    default void beforeSkillInvoke(String provider, AgentRuntimeRequest request) { }

    default void beforeSkillInvoke(AgentRuntimeInteractionResponseRequest request, String routeSource,
                                   String userMessageId) { }

    default void runAsyncWaiting(ChatRun run, Instant expiresAt) { }

    default void runFinished(ChatRun saved, ChatRunStatus expected, long sequence,
                             ChatInteractionRequest waiting) { }
}
