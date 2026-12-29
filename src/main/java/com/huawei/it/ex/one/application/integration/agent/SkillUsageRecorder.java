/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.agent;

/** 仅记录实际发起的业务调用，不等待数据库或下游结果。 */
@FunctionalInterface
public interface SkillUsageRecorder {
    SkillUsageRecorder NOOP = (tenant, owner, actor, type, skill) -> { };

    enum TargetType {
        DOMAIN_AGENT,
        DOMAIN_EXPERT
    }

    void record(String tenantId, String userId, Long globalUserId, TargetType targetType, String skillId);
}
