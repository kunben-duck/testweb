/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.port.workbench;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;

/** Contributes only to the private creation audit, not the public creation receipt or change feed. */
public interface WorkbenchCreationAuditContributor {
    void contribute(Map<String, Object> initialTask, ObjectNode auditDetail);
}
