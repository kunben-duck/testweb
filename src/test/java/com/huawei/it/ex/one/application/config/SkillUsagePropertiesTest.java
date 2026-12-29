/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.huawei.it.ex.one.application.integration.id.IdGenerator;
import com.huawei.it.ex.one.infrastructure.id.UuidIdGenerator;
import com.huawei.it.ex.one.infrastructure.persistence.AsyncSkillUsageRecorder;
import com.huawei.it.ex.one.infrastructure.persistence.UserSkillUsageMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;

class SkillUsagePropertiesTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(AsyncSkillUsageRecorder.class)
            .withBean(UserSkillUsageMapper.class, () -> mock(UserSkillUsageMapper.class))
            .withBean(IdGenerator.class, UuidIdGenerator::new)
            .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));

    @Test
    void defaultsAreIndependentOfObservationWriter() {
        runner.withPropertyValues("financeex.observability.writer.queue-wait-timeout=30s",
                "financeex.observability.writer.transaction-timeout=40s").run(context -> {
                    assertThat(context).hasSingleBean(AsyncSkillUsageRecorder.class);
                    var properties = context.getBean(SkillUsageProperties.class);
                    assertThat(properties.getQueueWaitTimeout()).isEqualTo(Duration.ofSeconds(5));
                    assertThat(properties.getTransactionTimeout()).isEqualTo(Duration.ofSeconds(2));
                });
    }

    @Test
    void bindsApplicationYamlPlaceholdersAndFullPropertyNames() {
        runner.withPropertyValues("FINANCEEX_SKILL_USAGE_QUEUE_WAIT_TIMEOUT=250ms",
                "FINANCEEX_SKILL_USAGE_TRANSACTION_TIMEOUT=3s").run(context -> {
                    var properties = context.getBean(SkillUsageProperties.class);
                    assertThat(properties.getQueueWaitTimeout()).isEqualTo(Duration.ofMillis(250));
                    assertThat(properties.getTransactionTimeout()).isEqualTo(Duration.ofSeconds(3));
                });
        runner.withPropertyValues("financeex.skill-usage.queue-wait-timeout=1s",
                "financeex.skill-usage.transaction-timeout=3200ms").run(context -> {
                    var properties = context.getBean(SkillUsageProperties.class);
                    assertThat(properties.getQueueWaitTimeout()).isEqualTo(Duration.ofSeconds(1));
                    assertThat(properties.getTransactionTimeout()).isEqualTo(Duration.ofMillis(3200));
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"queue-wait-timeout=0s", "queue-wait-timeout=-1s", "queue-wait-timeout=10000000000s",
            "transaction-timeout=0ms", "transaction-timeout=-1ms", "transaction-timeout=2147483648s",
            "transaction-timeout=invalid"})
    void rejectsInvalidOrUnrepresentableTimeouts(String value) {
        runner.withPropertyValues("financeex.skill-usage." + value).run(context -> assertThat(context).hasFailed());
    }
}
