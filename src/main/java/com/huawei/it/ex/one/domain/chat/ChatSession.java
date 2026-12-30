/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.domain.chat;

import java.time.Instant;

/**
 * 前端聊天会话。
 *
 * @param id 会话唯一标识。
 * @param tenantId 租户标识。
 * @param userId 用户标识。
 * @param title 会话标题。
 * @param status 会话状态，例如 ACTIVE、ARCHIVED、DELETED。
 * @param channel 会话来源渠道，例如 web、im、mobile。
 * @param appId 会话所属应用标识，用于前端分组和可选列表过滤。
 * @param appName 会话所属应用名称快照，仅用于展示。
 * @param currentLeafMessageId 当前会话激活路径的叶子消息。
 * @param rootSessionId 分支族根会话 ID，普通会话等于自身。
 * @param branchSourceSessionId 当前会话由哪个源会话分支而来。
 * @param branchSourceMessageId 当前会话从源会话哪条消息分支而来。
 * @param lastNodeOrder 当前会话内最大消息节点序号。
 * @param latestMessageSeq 当前会话最新需要用户查看的 assistant 消息事件水位。
 * @param lastReadSeq 当前用户已确认展示的消息事件水位。
 * @param metadataJson 会话扩展元数据 JSON。
 * @param createdAt 创建时间。
 * @param updatedAt 最近更新时间。
 * @param hidden 主动首问等待交付；仅限内部执行快照。
 */
public record ChatSession(
        String id,
        String tenantId,
        String userId,
        String title,
        String status,
        String channel,
        String appId,
        String appName,
        String currentLeafMessageId,
        String rootSessionId,
        String branchSourceSessionId,
        String branchSourceMessageId,
        Long lastNodeOrder,
        long latestMessageSeq,
        long lastReadSeq,
        String metadataJson,
        Instant createdAt,
        Instant updatedAt,
        boolean hidden
) {
    public ChatSession(String id, String tenantId, String userId, String title, String status, String channel,
                       String appId, String appName, String currentLeafMessageId, String rootSessionId,
                       String branchSourceSessionId, String branchSourceMessageId, Long lastNodeOrder,
                       long latestMessageSeq, long lastReadSeq, String metadataJson, Instant createdAt, Instant updatedAt) {
        this(id, tenantId, userId, title, status, channel, appId, appName, currentLeafMessageId, rootSessionId,
                branchSourceSessionId, branchSourceMessageId, lastNodeOrder, latestMessageSeq, lastReadSeq,
                metadataJson, createdAt, updatedAt, false);
    }

    /**
     * 兼容普通会话创建的便捷构造器；新代码应显式维护 current leaf 和分支字段。
     */
    public ChatSession(String id, String tenantId, String userId, String title, String status, String channel,
                       Instant createdAt, Instant updatedAt) {
        this(id, tenantId, userId, title, status, channel, null, null,
                null, id, null, null, 0L, 0L, 0L, null, createdAt, updatedAt);
    }

    /**
     * 兼容尚未携带 App Tag 的完整会话快照构造器。
     */
    public ChatSession(String id, String tenantId, String userId, String title, String status, String channel,
                       String currentLeafMessageId, String rootSessionId, String branchSourceSessionId,
                       String branchSourceMessageId, Long lastNodeOrder, String metadataJson,
                       Instant createdAt, Instant updatedAt) {
        this(id, tenantId, userId, title, status, channel, null, null,
                currentLeafMessageId, rootSessionId, branchSourceSessionId, branchSourceMessageId,
                lastNodeOrder, 0L, 0L, metadataJson, createdAt, updatedAt);
    }

    /**
     * 兼容尚未携带消息已读水位的完整会话快照构造器。
     */
    public ChatSession(String id, String tenantId, String userId, String title, String status, String channel,
                       String appId, String appName, String currentLeafMessageId, String rootSessionId,
                       String branchSourceSessionId, String branchSourceMessageId, Long lastNodeOrder,
                       String metadataJson, Instant createdAt, Instant updatedAt) {
        this(id, tenantId, userId, title, status, channel, appId, appName, currentLeafMessageId, rootSessionId,
                branchSourceSessionId, branchSourceMessageId, lastNodeOrder, 0L, 0L,
                metadataJson, createdAt, updatedAt);
    }

    public ChatSession {
        appId = normalize(appId);
        appName = normalize(appName);
        if (appId == null && appName != null) {
            throw new IllegalArgumentException("appName 不能脱离 appId 单独使用");
        }
        if (appId != null && appId.length() > 128) {
            throw new IllegalArgumentException("appId 长度不能超过 128");
        }
        if (appName != null && appName.length() > 256) {
            throw new IllegalArgumentException("appName 长度不能超过 256");
        }
        lastNodeOrder = lastNodeOrder == null ? 0L : lastNodeOrder;
        latestMessageSeq = Math.max(0L, latestMessageSeq);
        lastReadSeq = Math.max(0L, Math.min(lastReadSeq, latestMessageSeq));
        rootSessionId = rootSessionId == null || rootSessionId.isBlank() ? id : rootSessionId;
    }

    public boolean hasUnread() {
        return latestMessageSeq > lastReadSeq;
    }

    public ChatSession withMessageWatermarks(long latestSeq, long readSeq) {
        return new ChatSession(id, tenantId, userId, title, status, channel, appId, appName,
                currentLeafMessageId, rootSessionId, branchSourceSessionId, branchSourceMessageId,
                lastNodeOrder, latestSeq, readSeq, metadataJson, createdAt, updatedAt, hidden);
    }

    private static String normalize(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
