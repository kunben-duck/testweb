/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import com.huawei.it.ex.one.application.integration.agent.SkillUsageRecorder;

import java.time.LocalDateTime;

/** 单次调用的写入参数；无时区时间列统一存 UTC。 */
public record UserSkillUsageRow(String id, String tenantId, String userId, Long globalUserId,
                                SkillUsageRecorder.TargetType targetType, String skillId, LocalDateTime usedAt) {
}
