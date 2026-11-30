/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.huawei.it.ex.one.domain.workbench.WorkbenchTask;

import java.util.LinkedHashMap;
import java.util.Map;

/** Only explicitly public details may be attached to a rejection. */
public final class WorkbenchTaskFault extends RuntimeException {
    private final int status;
    private final Map<String,Object> details;

    public WorkbenchTaskFault(int status, String code) { this(status, code, Map.of()); }
    public WorkbenchTaskFault(int status, String code, Long expected) {
        this(status,code,expected == null ? Map.of() : Map.of("expectedFrameNo",expected.toString()));
    }

    private WorkbenchTaskFault(int status, String code, Map<String,Object> details) {
        super(code);
        this.status = status;
        this.details = Map.copyOf(details);
    }

    static WorkbenchTaskFault unsettled(String taskId, long version, WorkbenchTask.Settlement state) {
        return new WorkbenchTaskFault(409,"TASK_NOT_SETTLED",Map.of("taskId",taskId,"taskVersion",Long.toString(version),
                "blockedStepIds",state.blockingSteps(),"blockedOperationIds",state.openOperations()));
    }

    public int status() { return status; }
    public Long expected() {
        Object expected = details.get("expectedFrameNo");
        return expected == null ? null : Long.valueOf(expected.toString());
    }

    public Map<String,Object> publicResponse() {
        var result = new LinkedHashMap<>(details);
        result.put("code",getMessage());
        return Map.copyOf(result);
    }
}
