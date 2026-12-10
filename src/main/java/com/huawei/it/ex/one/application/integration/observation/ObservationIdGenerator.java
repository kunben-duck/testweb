/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.observation;

/** Thread-safe source of global trace IDs and per-trace span IDs, independent of business IDs. */
public interface ObservationIdGenerator {
    String newTurnTraceId();
    String newObservationId();
}
