/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.workbench;

import com.huawei.it.ex.one.application.integration.workbench.TaskOwnerNameProvider;

/** 未接入人员服务时使用任务保存的姓名。 */
public class DefaultTaskOwnerNameProvider implements TaskOwnerNameProvider {
    @Override
    public String resolveName(String ownerId, String originalName) {
        return originalName;
    }
}
