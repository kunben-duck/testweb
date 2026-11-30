/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * 前端创建异步聊天 run 后收到的创建结果。
 *
 * @param runId 本轮执行追踪标识。
 * @param sessionId 前端聊天会话标识。
 * @param firstSeq run.started 事件的持久化序号。
 * @param createdAt run.started 创建时间。
 * @param streamTopicId 本轮回答的 WebSocket run 级订阅 topic；连接地址由前端 SDK 或网关配置管理。
 * @param userMessageId 本轮实际关联的 user 消息标识；兼容旧调用时可为空。
 * @param turnTraceId ChatService 整轮监测 ID；没有可信快照时不返回。
 */
public record ChatRunStartDto(
        String runId,
        String sessionId,
        long firstSeq,
        Instant createdAt,
        String streamTopicId,
        String userMessageId,
        @JsonInclude(JsonInclude.Include.NON_NULL) String turnTraceId
) {
    public ChatRunStartDto(String runId, String sessionId, long firstSeq, Instant createdAt,
                           String streamTopicId, String userMessageId) {
        this(runId, sessionId, firstSeq, createdAt, streamTopicId, userMessageId, null);
    }

    public ChatRunStartDto(String runId, String sessionId, long firstSeq, Instant createdAt,
                          String streamTopicId) {
        this(runId, sessionId, firstSeq, createdAt, streamTopicId, null);
    }
}
