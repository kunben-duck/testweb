/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.observation;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.TraceId;

import org.junit.jupiter.api.Test;

import java.util.stream.LongStream;

class OpenTelemetryObservationIdGeneratorTest {
    @Test
    void retriesAllZeroTraceButAcceptsEitherZeroHalf() {
        var words = LongStream.of(0L, 0L, 0L, 10L, -1L, 0L).iterator();
        var ids = new OpenTelemetryObservationIdGenerator(words::nextLong);

        assertThat(ids.newTurnTraceId()).isEqualTo("0000000000000000000000000000000a");
        assertThat(ids.newTurnTraceId()).isEqualTo("ffffffffffffffff0000000000000000");
    }

    @Test
    void retriesAllZeroSpanAndPreservesLeadingZeros() {
        var words = LongStream.of(0L, 15L).iterator();
        var ids = new OpenTelemetryObservationIdGenerator(words::nextLong);

        assertThat(ids.newObservationId()).isEqualTo("000000000000000f");
    }

    @Test
    void defaultIdsPassLangfuseExporterValidators() {
        var ids = new OpenTelemetryObservationIdGenerator();

        assertThat(TraceId.isValid(ids.newTurnTraceId())).isTrue();
        assertThat(SpanId.isValid(ids.newObservationId())).isTrue();
    }
}
