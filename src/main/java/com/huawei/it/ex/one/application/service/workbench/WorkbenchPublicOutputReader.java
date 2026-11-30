/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/** Output-owned projection. Called inside an authorized snapshot; raw frame/Part JSON must not escape. */
public interface WorkbenchPublicOutputReader {
    record Event(long offset, ObjectNode event) { }

    /** For TASK use feed offsets, for STEP use step output offsets. Include invisible events as refresh markers. */
    List<Event> range(UserContext user, String taskId, String stepId, long afterExclusive, long throughInclusive);

    /** Only Parts of these operations, in part order. No active-card collection or recipient lists. */
    Map<String, ArrayNode> parts(UserContext user, String taskId, String stepId, List<String> operationIds);

}
