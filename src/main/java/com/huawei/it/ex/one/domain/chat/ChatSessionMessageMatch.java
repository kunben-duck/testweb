/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.domain.chat;

/** 会话搜索结果中最近命中正文的消息定位与预览。 */
public record ChatSessionMessageMatch(String messageId, String role, String snippet) {}
