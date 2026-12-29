/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface UserSkillUsageMapper {
    /**
     * 按归属和实际技能原子更新最近使用时间。
     *
     * @param row 可信用户、调用目标和调用发起时间
     */
    void upsert(UserSkillUsageRow row);
}
