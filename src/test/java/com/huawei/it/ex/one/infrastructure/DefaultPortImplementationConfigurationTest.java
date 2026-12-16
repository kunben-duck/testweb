/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeRecoveryPort;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeRecoveryRequest;
import com.huawei.it.ex.one.application.integration.auth.AuthHeaderRequest;
import com.huawei.it.ex.one.application.integration.auth.SgovTokenResolver;
import com.huawei.it.ex.one.application.integration.identity.ApplicationInstanceIdProvider;
import com.huawei.it.ex.one.application.integration.intent.IntentRetryPolicy;
import com.huawei.it.ex.one.application.integration.trace.TraceContextProvider;
import com.huawei.it.ex.one.application.integration.workbench.TaskOwnerNameProvider;
import com.huawei.it.ex.one.common.trace.TraceContext;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.infrastructure.auth.DefaultSgovTokenResolver;
import com.huawei.it.ex.one.infrastructure.id.GeneratedApplicationInstanceIdProvider;
import com.huawei.it.ex.one.infrastructure.intent.DefaultIntentRetryPolicy;
import com.huawei.it.ex.one.infrastructure.runtime.UnsupportedAgentRuntimeRecoveryPort;
import com.huawei.it.ex.one.infrastructure.trace.JalorTraceContextProvider;

import reactor.core.publisher.Flux;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.Optional;

class DefaultPortImplementationConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(DefaultPortImplementationConfiguration.class);

    @Test
    void createsDefaultPortImplementationsWhenNoCustomBeanExists() {
        contextRunner.run(context -> {
            assertThat(context).hasSingleBean(TaskOwnerNameProvider.class);
            assertThat(context.getBean(TaskOwnerNameProvider.class).resolveName("u-1", "林会计")).isEqualTo("林会计");
            assertThat(context).hasSingleBean(ApplicationInstanceIdProvider.class);
            assertThat(context.getBean(ApplicationInstanceIdProvider.class))
                    .isInstanceOf(GeneratedApplicationInstanceIdProvider.class);
            assertThat(context).hasSingleBean(AgentRuntimeRecoveryPort.class);
            assertThat(context.getBean(AgentRuntimeRecoveryPort.class))
                    .isInstanceOf(UnsupportedAgentRuntimeRecoveryPort.class);
            assertThat(context).hasSingleBean(SgovTokenResolver.class);
            assertThat(context.getBean(SgovTokenResolver.class))
                    .isInstanceOf(DefaultSgovTokenResolver.class);
            assertThat(context).hasSingleBean(IntentRetryPolicy.class);
            assertThat(context.getBean(IntentRetryPolicy.class))
                    .isInstanceOf(DefaultIntentRetryPolicy.class);
            assertThat(context).hasSingleBean(TraceContextProvider.class);
            assertThat(context.getBean(TraceContextProvider.class))
                    .isInstanceOf(JalorTraceContextProvider.class);
            assertThat(context.getBean(TraceContextProvider.class).resolve()).isEqualTo(TraceContext.empty());
        });
    }

    @Test
    void customTaskOwnerNameProviderReplacesDefault() {
        TaskOwnerNameProvider custom = (ownerId, originalName) -> "新姓名";
        contextRunner.withBean(TaskOwnerNameProvider.class, () -> custom).run(context -> {
            assertThat(context).hasSingleBean(TaskOwnerNameProvider.class);
            assertThat(context.getBean(TaskOwnerNameProvider.class)).isSameAs(custom);
        });
    }

    @Test
    void defaultInstanceIdProviderUsesConfiguredInstanceId() {
        contextRunner
                .withPropertyValues("financeex.instance-id=configured-instance")
                .run(context -> assertThat(context.getBean(ApplicationInstanceIdProvider.class).currentInstanceId())
                        .isEqualTo("configured-instance"));
    }

    @Test
    void customInstanceIdProviderOverridesDefaultPortImplementation() {
        ApplicationInstanceIdProvider custom = () -> "custom-instance";

        contextRunner
                .withBean(ApplicationInstanceIdProvider.class, () -> custom)
                .run(context -> {
                    assertThat(context).hasSingleBean(ApplicationInstanceIdProvider.class);
                    assertThat(context.getBean(ApplicationInstanceIdProvider.class)).isSameAs(custom);
                });
    }

    @Test
    void customRuntimeRecoveryPortOverridesDefaultPortImplementation() {
        AgentRuntimeRecoveryPort custom = new AgentRuntimeRecoveryPort() {
            @Override
            public boolean supports(AgentRuntimeRecoveryRequest request) {
                return true;
            }

            @Override
            public Flux<ChatEvent> recover(AgentRuntimeRecoveryRequest request) {
                return Flux.empty();
            }
        };

        contextRunner
                .withBean(AgentRuntimeRecoveryPort.class, () -> custom)
                .run(context -> {
                    assertThat(context).hasSingleBean(AgentRuntimeRecoveryPort.class);
                    assertThat(context.getBean(AgentRuntimeRecoveryPort.class)).isSameAs(custom);
                });
    }

    @Test
    void customSgovTokenResolverOverridesDefaultPortImplementation() {
        SgovTokenResolver custom = new SgovTokenResolver() {
            @Override
            public Optional<String> resolve(AuthHeaderRequest request, String appId, String secret) {
                return Optional.of("custom-token");
            }
        };

        contextRunner
                .withBean(SgovTokenResolver.class, () -> custom)
                .run(context -> {
                    assertThat(context).hasSingleBean(SgovTokenResolver.class);
                    assertThat(context.getBean(SgovTokenResolver.class)).isSameAs(custom);
                });
    }

    @Test
    void customIntentRetryPolicyOverridesDefaultPortImplementation() {
        IntentRetryPolicy custom = context -> false;

        contextRunner
                .withBean(IntentRetryPolicy.class, () -> custom)
                .run(context -> {
                    assertThat(context).hasSingleBean(IntentRetryPolicy.class);
                    assertThat(context.getBean(IntentRetryPolicy.class)).isSameAs(custom);
                });
    }

    @Test
    void customTraceContextProviderOverridesDefaultPortImplementation() {
        TraceContextProvider custom = () -> new TraceContext("jalor-trace-1");

        contextRunner
                .withBean(TraceContextProvider.class, () -> custom)
                .run(context -> {
                    assertThat(context).hasSingleBean(TraceContextProvider.class);
                    assertThat(context.getBean(TraceContextProvider.class)).isSameAs(custom);
                });
    }
}
