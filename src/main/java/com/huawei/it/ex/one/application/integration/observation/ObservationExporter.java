/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.observation;

import com.huawei.it.ex.one.domain.observation.AgentObservationSnapshot;
import com.huawei.it.ex.one.domain.observation.TurnTraceSnapshot;

/** Implementations must enqueue without waiting for network I/O. */
public interface ObservationExporter {
    boolean acceptsTraceId(String traceId);
    boolean acceptsSpanId(String spanId);
    void stage(TurnTraceSnapshot snapshot, String spanId, String rootSpanId);
    void call(AgentObservationSnapshot snapshot, String rootSpanId);
}
