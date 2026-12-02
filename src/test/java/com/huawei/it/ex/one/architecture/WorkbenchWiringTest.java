/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.architecture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.huawei.it.ex.one.application.config.ChatStreamProperties;
import com.huawei.it.ex.one.application.config.DomainAgentProperties;
import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.facade.ChatSessionFacade;
import com.huawei.it.ex.one.application.integration.conversation.SessionRepository;
import com.huawei.it.ex.one.application.integration.identity.AuthContextProvider;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.application.integration.notification.UserNotificationBus;
import com.huawei.it.ex.one.application.service.chat.ChatStreamApplicationService;
import com.huawei.it.ex.one.application.service.security.PermissionChecker;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskAccess;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskChatBinding;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskCreation;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskOutputs;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskStateChanges;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.infrastructure.notification.WorkbenchTaskTopicHints;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchConversationMapper;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchMapper;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchOutputMapper;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchQueryMapper;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.DomainAgentChatRequestMapper;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.DomainAgentResponseNormalizer;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.WorkbenchOutputDisplayAdapter;
import com.huawei.it.ex.one.interfaces.chat.ChatEventTranslator;
import com.huawei.it.ex.one.interfaces.chat.ChatTurnStreamTranslator;
import com.huawei.it.ex.one.interfaces.chat.websocket.ChatWebSocketProtocolService;
import com.huawei.it.ex.one.interfaces.chat.websocket.LocalWebSocketConnectionRegistry;
import com.huawei.it.ex.one.interfaces.workbench.WorkbenchInternalTaskController;
import com.huawei.it.ex.one.interfaces.workbench.WorkbenchReactiveInternalTaskController;
import com.huawei.it.ex.one.interfaces.workbench.WorkbenchTaskController;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.Advised;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.util.Arrays;
import java.util.List;

class WorkbenchWiringTest {
    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    @EnableConfigurationProperties({WorkbenchProperties.class, DomainAgentProperties.class, ChatStreamProperties.class})
    @ComponentScan(basePackageClasses = {WorkbenchTaskCreation.class, WorkbenchTaskController.class},
            excludeFilters = @ComponentScan.Filter(Configuration.class))
    @ComponentScan(basePackageClasses = LocalWebSocketConnectionRegistry.class, useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.REGEX, pattern = ".*\\.WorkbenchTaskTopicSubscriptions"))
    @Import({WorkbenchIdentityTrust.class, WorkbenchTaskTopicHints.class, DomainAgentResponseNormalizer.class,
            WorkbenchOutputDisplayAdapter.class, DomainAgentChatRequestMapper.class, ChatWebSocketProtocolService.class})
    static class Wiring { }

    private static void peripherals(ConfigurableApplicationContext ctx) {
        var beans = ctx.getBeanFactory();
        beans.registerSingleton("objectMapper", new ObjectMapper());
        for (Class<?> type : List.of(WorkbenchMapper.class, WorkbenchConversationMapper.class, WorkbenchQueryMapper.class,
                WorkbenchOutputMapper.class, AuthContextProvider.class, PlatformTransactionManager.class, ChatSessionFacade.class,
                SessionRepository.class, LocalWebSocketConnectionRegistry.class, PermissionChecker.class, ChatStreamApplicationService.class,
                ChatEventTranslator.class, ChatTurnStreamTranslator.class, UserNotificationBus.class)) {
            beans.registerSingleton(type.getSimpleName(), mock(type));
        }
    }

    private final WebApplicationContextRunner mvc = new WebApplicationContextRunner().withUserConfiguration(Wiring.class)
            .withInitializer(WorkbenchWiringTest::peripherals);
    private final ReactiveWebApplicationContextRunner reactive = new ReactiveWebApplicationContextRunner()
            .withUserConfiguration(Wiring.class).withInitializer(WorkbenchWiringTest::peripherals);

    @Test
    void enabledWritesAreTransactionalAndMachineTenantNeedsNoEnterpriseAdapter() {
        mvc.withPropertyValues("financeex.workbench.enabled=true").run(ctx -> {
            assertThat(ctx).hasNotFailed().hasSingleBean(WorkbenchInternalTaskController.class)
                    .hasSingleBean(WorkbenchTaskController.class).hasBean("workbenchTaskTopicSubscriptions")
                    .doesNotHaveBean(WorkbenchAuthorizationPort.class).doesNotHaveBean(WorkbenchReactiveInternalTaskController.class);
            assertWrite(ctx.getBean(WorkbenchTaskCreation.class), "create");
            assertWrite(ctx.getBean(WorkbenchTaskStateChanges.class), "sync");
            assertWrite(ctx.getBean(WorkbenchTaskOutputs.class), "append");
            assertWrite(ctx.getBean(WorkbenchTaskChatBinding.class), "admit");
            var access = ctx.getBean(WorkbenchTaskAccess.class);
            assertThat(access.authenticate(List.of("tenant")).tenant()).isEqualTo("tenant");
            assertThatThrownBy(() -> access.authenticate(List.of())).isInstanceOf(WorkbenchTaskFault.class)
                    .hasMessage("INVALID_TENANT_HEADER");
            assertThatThrownBy(() -> ctx.getBean(WorkbenchIdentityTrust.class).requireUser()).hasMessage("VERIFIED_USER_IDENTITY_REQUIRED");
            verifyNoInteractions(ctx.getBean(WorkbenchMapper.class), ctx.getBean(WorkbenchOutputMapper.class));
        });
    }

    @Test
    void disabledRemovesWorkbenchEndpointsButLeavesOrdinaryChatAndWebSocketUsable() {
        mvc.withPropertyValues("financeex.workbench.enabled=false").run(ctx -> {
            assertThat(ctx).hasNotFailed().doesNotHaveBean(WorkbenchTaskController.class).doesNotHaveBean(WorkbenchInternalTaskController.class)
                    .doesNotHaveBean("workbenchTaskTopicSubscriptions").doesNotHaveBean(WorkbenchTaskChatBinding.class)
                    .hasSingleBean(DomainAgentChatRequestMapper.class);
            var user = new UserContext("t", "u", "u");
            assertThat(ctx.getBean(ChatWebSocketProtocolService.class).open("connection", user)).isEqualTo(user);
            assertThat(ctx.getBean(DomainAgentResponseNormalizer.class).normalize("run", "session", "{\"content\":\"hello\"}"))
                    .anyMatch(event -> "message.delta".equals(event.type()));
        });
    }

    @Test
    void reactiveEntryFollowsFeatureFlagAndUsesTenantHeaderWithoutEnterpriseAdapter() {
        reactive.withPropertyValues("financeex.workbench.enabled=true").run(ctx -> {
            assertThat(ctx).hasNotFailed().hasSingleBean(WorkbenchReactiveInternalTaskController.class)
                    .doesNotHaveBean(WorkbenchInternalTaskController.class);
            assertThat(ctx).doesNotHaveBean(WorkbenchAuthorizationPort.class);
            assertThat(ctx.getBean(WorkbenchTaskAccess.class).authenticate(List.of("reactive")).tenant()).isEqualTo("reactive");
        });
        reactive.run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(WorkbenchTaskController.class)
                .doesNotHaveBean(WorkbenchReactiveInternalTaskController.class).doesNotHaveBean("workbenchTaskTopicSubscriptions"));
    }

    private static void assertWrite(Object proxy, String name) {
        assertThat(proxy).isInstanceOf(Advised.class);
        Advised advised = (Advised) proxy;
        Class<?> type = advised.getTargetSource().getTargetClass();
        var method = Arrays.stream(type.getMethods()).filter(m -> m.getName().equals(name)).findFirst().orElseThrow();
        assertThat(Arrays.stream(advised.getAdvisors()).map(a -> a.getAdvice())).anyMatch(advice -> {
            if (!(advice instanceof TransactionInterceptor tx)) return false;
            var attr = tx.getTransactionAttributeSource().getTransactionAttribute(method, type);
            return attr != null && !attr.isReadOnly();
        });
    }
}
