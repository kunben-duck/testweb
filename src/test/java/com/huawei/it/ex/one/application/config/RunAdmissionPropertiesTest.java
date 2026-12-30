/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class RunAdmissionPropertiesTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    ConfigurationPropertiesAutoConfiguration.class, ValidationAutoConfiguration.class))
            .withUserConfiguration(RunAdmissionProperties.class);

    @Test
    void proactiveOverridesLeaveOrdinaryLimitsIntact() {
        runner.withPropertyValues("financeex.run-admission.proactive-max-runs-per-user-per-minute=3",
                        "financeex.run-admission.proactive-max-concurrent=5")
                .run(context -> {
                    var limits = context.getBean(RunAdmissionProperties.class);
                    assertThat(limits.getProactiveMaxConcurrent()).isEqualTo(5);
                    assertThat(limits.getProactiveMaxRunsPerUserPerMinute()).isEqualTo(3);
                    assertThat(limits.normalizedMaxConcurrentRunsPerTenant()).isEqualTo(200);
                    assertThat(limits.normalizedMaxRunsPerUserPerMinute()).isEqualTo(60);
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"proactive-max-runs-per-user-per-minute=0", "proactive-max-concurrent=-1"})
    void rejectsNonPositiveLimits(String invalid) {
        runner.withPropertyValues("financeex.run-admission." + invalid).run(context -> assertThat(context).hasFailed());
    }
}
