/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.hook;

import java.time.Instant;

/** 只使用已知的服务端关联信息，缺失的 ID 不补查；occurredAt 为采集时间。 */
public record ChatFlowHookContext(String tenantId, String userId, String sessionId, String runId,
                                  Instant occurredAt, String turnTraceId) { }
