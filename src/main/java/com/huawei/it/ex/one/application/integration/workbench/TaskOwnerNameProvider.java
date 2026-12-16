/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.workbench;

import com.huawei.it.ex.one.domain.auth.UserContext;

import java.util.Set;

/** 任务列表和详情的负责人姓名查询端口，仅用于前端展示。 */
@FunctionalInterface
public interface TaskOwnerNameProvider {
    /**
     * 根据任务负责人的用户 ID 获取当前姓名。查询不到时返回原名。
     *
     * @param ownerId 任务负责人 ID，可能与当前查询人不同
     * @param originalName 任务保存的负责人姓名
     * @return 当前展示姓名
     */
    String resolveName(String ownerId, String originalName);

    /** 为本次查询准备去重后的负责人姓名。查询人仅用于鉴权，已有的逐人实现可直接复用。 */
    default TaskOwnerNameProvider forQuery(UserContext viewer, Set<String> ownerIds) {
        return this;
    }
}
