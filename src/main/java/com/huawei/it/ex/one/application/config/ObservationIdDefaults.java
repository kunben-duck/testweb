/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.config;

import com.huawei.it.ex.one.application.integration.observation.ObservationIdGenerator;
import com.huawei.it.ex.one.infrastructure.observation.OpenTelemetryObservationIdGenerator;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/** Deferred import, deliberately not component-scanned ahead of enterprise configuration. */
class ObservationIdDefaults {
    @Bean
    @ConditionalOnMissingBean(ObservationIdGenerator.class)
    ObservationIdGenerator observationIdGenerator() { return new OpenTelemetryObservationIdGenerator(); }
}
