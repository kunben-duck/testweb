/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.session;

/** 当前页一个会话的最近消息命中；snippet 只包含命中附近的原文。 */
public record SessionMessageMatchRow(String sessionId, String messageId, String role, String snippet) {}
