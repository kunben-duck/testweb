/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.observation;

import com.huawei.it.ex.one.application.integration.observation.ObservationIdGenerator;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.function.LongSupplier;

/** Generates W3C trace and span IDs using only the JDK. */
public final class OpenTelemetryObservationIdGenerator implements ObservationIdGenerator {
    private static final HexFormat HEX = HexFormat.of();
    private final LongSupplier randomLong;

    public OpenTelemetryObservationIdGenerator() {
        this(new SecureRandom()::nextLong);
    }

    OpenTelemetryObservationIdGenerator(LongSupplier randomLong) {
        this.randomLong = randomLong;
    }

    @Override
    public String newTurnTraceId() {
        long high;
        long low;
        do {
            high = randomLong.getAsLong();
            low = randomLong.getAsLong();
        } while (high == 0L && low == 0L);
        return HEX.toHexDigits(high) + HEX.toHexDigits(low);
    }

    @Override
    public String newObservationId() {
        long value;
        do {
            value = randomLong.getAsLong();
        } while (value == 0L);
        return HEX.toHexDigits(value);
    }
}
