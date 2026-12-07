/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import java.util.List;
import java.util.Map;

/** All child reads run in the same repeatable-read snapshot as the authorization query. */
public interface WorkbenchQueryReadPort {
    Map<String, Object> task(Map<String, Object> key);
    Long feedHead(Map<String, Object> key);
    Long stepHead(Map<String, Object> key);
    boolean retained(Map<String, Object> key);
    List<Map<String, Object>> list(Map<String, Object> page);
    List<Map<String, Object>> progress(Map<String, Object> page);
    Map<String, Object> schema(Map<String, Object> key);
    List<Map<String, Object>> members(Map<String, Object> key);
    List<Map<String, Object>> groups(Map<String, Object> key);
    List<Map<String, Object>> steps(Map<String, Object> key);
    Map<String, Object> step(Map<String, Object> key);
    List<Map<String, Object>> humanConfirmations(Map<String, Object> page);
    List<Map<String, Object>> operations(Map<String, Object> page);
    List<Map<String, Object>> stateRange(Map<String, Object> range);
    List<Map<String, Object>> previousStates(Map<String, Object> key);
    List<Map<String, Object>> logs(Map<String, Object> page);
}
