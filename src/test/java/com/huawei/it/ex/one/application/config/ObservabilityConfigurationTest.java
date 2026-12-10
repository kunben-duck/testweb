/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.integration.observation.ObservationExporter;
import com.huawei.it.ex.one.application.integration.observation.ObservationIdGenerator;
import com.huawei.it.ex.one.application.integration.observation.ObservationRepository;
import com.huawei.it.ex.one.application.service.observation.AgentObservationRecorder;
import com.huawei.it.ex.one.application.service.observation.ObservationWriter;
import com.huawei.it.ex.one.application.service.observation.TurnTraceCoordinator;
import com.huawei.it.ex.one.domain.auth.UserContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.PlatformTransactionManager;

class ObservabilityConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
            .withUserConfiguration(ObservabilityConfiguration.class)
            .withBean(ObservationRepository.class, () -> mock(ObservationRepository.class))
            .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));

    @Test
    void disabledByDefaultAndWriterHasNoExecutor() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ObservationExporter.class);
            assertThat(context.getBean(ObservationIdGenerator.class).newTurnTraceId()).matches("[0-9a-f]{32}");
            assertThat(context.getBean(TurnTraceCoordinator.class).enabled()).isFalse();
            assertThat(org.springframework.test.util.ReflectionTestUtils.getField(
                    context.getBean(ObservationWriter.class), "executor")).isNull();
        });
    }

    @Test
    void enterpriseBeanReplacesOnlyTheObservationIdsForBothScopes() {
        runner.withPropertyValues("financeex.observability.enabled=true")
                .withUserConfiguration(EnterpriseOverrides.class).run(context -> {
                    assertThat(context).hasSingleBean(ObservationIdGenerator.class).doesNotHaveBean(ObservationExporter.class);
                    var turns = context.getBean(TurnTraceCoordinator.class);
                    turns.begin(new UserContext("tenant", "user", "Owner"), "run", "NEXT", "session");
                    var turn = turns.context("run");
                    assertThat(turn.traceId()).isEqualTo("Finance-0007");
                    var call = context.getBean(AgentObservationRecorder.class).begin(turn,
                            new AgentObservationRecorder.Target("INTENT", null, "RECOGNIZE", null, null));
                    assertThat(call.id()).isEqualTo("000013");
                });
    }

    static class EnterpriseOverrides {
        @Bean
        ObservationIdGenerator enterpriseIds() {
            var ids = mock(ObservationIdGenerator.class);
            when(ids.newTurnTraceId()).thenReturn("Finance-0007");
            when(ids.newObservationId()).thenReturn("000013");
            return ids;
        }
    }

    @Test
    void exportRequiresBothSwitchesAndAConfiguredDestination() {
        runner.withPropertyValues("financeex.observability.langfuse.enabled=true")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(ObservationExporter.class));
        runner.withPropertyValues("financeex.observability.enabled=true", "financeex.observability.langfuse.enabled=true")
                .run(context -> assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void bindsLangfuseAddressOnlyWhenExportIsEnabled(boolean observe, boolean export) {
        runner.withPropertyValues("financeex.observability.enabled=" + observe,
                "financeex.observability.langfuse.enabled=" + export,
                "financeex.observability.langfuse.base-url=https://[",
                "financeex.observability.langfuse.project-id=test", "financeex.observability.langfuse.secret-key=test")
                .run(context -> {
                    if (observe && export) {
                        assertThat(context).hasFailed();
                        assertThat(context.getStartupFailure()).hasStackTraceContaining("langfuse.base-url");
                    } else {
                        assertThat(context).hasNotFailed().doesNotHaveBean(LangfuseExportProperties.class)
                                .doesNotHaveBean(ObservationExporter.class);
                        assertThat(context.getBean(TurnTraceCoordinator.class).enabled()).isEqualTo(observe);
                    }
                });
    }

    @Test
    void positiveConfigurationBindsAndInvalidValuesFailStartup() {
        runner.withPropertyValues("financeex.observability.enabled=true").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(TurnTraceCoordinator.class).enabled()).isTrue();
            assertThat(context.getBean(ObservabilityProperties.class).getWriter().getQueueCapacity()).isEqualTo(1024);
        });
        for (String value : new String[]{"worker-count=0", "queue-capacity=0", "queue-wait-timeout=0s",
                "transaction-timeout=-1s"}) {
            runner.withPropertyValues("financeex.observability.writer." + value)
                    .run(context -> assertThat(context).hasFailed());
        }
    }
}
