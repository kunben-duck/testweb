/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.domain.chat;

import java.util.List;
import java.util.Map;

/**
 * 聊天会话分页结果。
 *
 * @param items 当前页会话，按最近更新时间倒序排列。
 * @param nextCursor 下一页游标；为空表示没有更多会话。
 * @param matchedMessages 当前页正文命中的消息预览，按会话 ID 索引。
 */
public record ChatSessionPage(
        List<ChatSession> items,
        String nextCursor,
        Map<String, ChatSessionMessageMatch> matchedMessages
) {
    public ChatSessionPage(List<ChatSession> items, String nextCursor) {
        this(items, nextCursor, Map.of());
    }

    public ChatSessionPage {
        items = items == null ? List.of() : List.copyOf(items);
        matchedMessages = Map.copyOf(matchedMessages);
    }
}
