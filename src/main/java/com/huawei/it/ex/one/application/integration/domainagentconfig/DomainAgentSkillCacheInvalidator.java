/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.domainagentconfig;

/** Management-only single-key eviction, independent of chat configuration reads and writes. */
@FunctionalInterface
public interface DomainAgentSkillCacheInvalidator {
    void invalidate(String tenantId, String skillId);
}
