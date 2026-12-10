/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.observation;

import com.huawei.it.ex.one.application.integration.observation.ObservationIdGenerator;

import io.opentelemetry.sdk.trace.IdGenerator;

public final class OpenTelemetryObservationIdGenerator implements ObservationIdGenerator {
    private final IdGenerator ids = IdGenerator.random();

    @Override
    public String newTurnTraceId() { return ids.generateTraceId(); }

    @Override
    public String newObservationId() { return ids.generateSpanId(); }
}
