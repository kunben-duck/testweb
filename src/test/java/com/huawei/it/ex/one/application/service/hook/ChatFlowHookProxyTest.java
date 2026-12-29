/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.hook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.huawei.it.ex.one.application.config.ChatFlowHookConfiguration;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeRequest;
import com.huawei.it.ex.one.application.integration.hook.BeforeIntentHookEvent;
import com.huawei.it.ex.one.application.integration.hook.BeforeSkillInvokeHookEvent;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHook;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHookPublisher;
import com.huawei.it.ex.one.application.integration.hook.IntentRecordedHookEvent;
import com.huawei.it.ex.one.application.integration.hook.RunAsyncWaitingHookEvent;
import com.huawei.it.ex.one.application.integration.hook.RunFinishedHookEvent;
import com.huawei.it.ex.one.application.integration.hook.RunStartedHookEvent;
import com.huawei.it.ex.one.application.integration.intent.IntentAgentRouteRequest;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.intent.IntentRecognitionRecord;

import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactoryBean;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Scope;
import org.springframework.context.annotation.ScopedProxyMode;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

class ChatFlowHookProxyTest {
    private final ApplicationContextRunner spring = new ApplicationContextRunner()
            .withUserConfiguration(ChatFlowHookConfiguration.class)
            .withPropertyValues("financeex.chat-flow-hook.enabled=true");

    @Test
    void publisherCreatedBeforeOnlyProxyFactoryBeanStillDiscoversIt() {
        var listener = new RecordingHook();
        spring.withBean("factoryHook", ProxyFactoryBean.class, () -> {
            var factory = new ProxyFactoryBean();
            factory.setInterfaces(ChatFlowHook.class);
            factory.setTarget(listener);
            return factory;
        }, definition -> definition.setDependsOn("chatFlowHookPublisher")).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(AopUtils.isAopProxy(context.getBean("factoryHook"))).isTrue();
            verifyCallbacks(context.getBean(ChatFlowHookPublisher.class), listener);
        });
    }

    @Test
    void scopedInterfaceProxyDispatchesWithoutEagerlyLoadingOrRegisteringItsTargetTwice() {
        spring.withUserConfiguration(ScopedConfiguration.class).run(context -> {
            assertThat(context).hasNotFailed();
            var proxy = context.getBean("scopedHook");
            assertThat(AopUtils.getTargetClass(proxy)).isEqualTo(ChatFlowHook.class);
            assertThat(context.getBeanFactory().containsSingleton("scopedTarget.scopedHook")).isFalse();
            var listener = context.getBean(ScopedConfiguration.class).listener;
            verifyCallbacks(context.getBean(ChatFlowHookPublisher.class), listener);
            assertThat(context.getBeanFactory().containsSingleton("scopedTarget.scopedHook")).isTrue();
        });
    }

    private static void verifyCallbacks(ChatFlowHookPublisher publisher, RecordingHook listener) throws Exception {
        var run = ChatFlowHookRegistrationTest.run();
        Instant now = Instant.now();
        var session = new ChatSession("session", "tenant", "user", "title", "ACTIVE", "web", now, now);
        publisher.runStarted(run);
        publisher.beforeIntent(new IntentAgentRouteRequest(new UserContext("tenant", "user", "user"), session,
                null, null, run.id(), "first_turn"));
        publisher.intentRecorded(mock(IntentRecognitionRecord.class));
        publisher.beforeSkillInvoke("relay", mock(AgentRuntimeRequest.class));
        publisher.runAsyncWaiting(run, now.plusSeconds(30));
        publisher.runFinished(run.completed(2), ChatRunStatus.COMPLETED, 2, null);
        assertThat(listener.calls.poll(3, TimeUnit.SECONDS)).isEqualTo("started");
        assertThat(listener.calls.poll(3, TimeUnit.SECONDS)).isEqualTo("before");
        assertThat(listener.calls.poll(3, TimeUnit.SECONDS)).isEqualTo("recorded");
        assertThat(listener.calls.poll(3, TimeUnit.SECONDS)).isEqualTo("skill");
        assertThat(listener.calls.poll(3, TimeUnit.SECONDS)).isEqualTo("waiting");
        assertThat(listener.calls.poll(3, TimeUnit.SECONDS)).isEqualTo("finished");
        assertThat((List<?>) ReflectionTestUtils.getField(publisher, "workers")).hasSize(1);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ScopedConfiguration {
        private final RecordingHook listener = new RecordingHook();

        @Bean
        @Lazy
        @Scope(proxyMode = ScopedProxyMode.INTERFACES)
        ChatFlowHook scopedHook() {
            return listener;
        }
    }

    private static final class RecordingHook implements ChatFlowHook {
        private final LinkedBlockingQueue<String> calls = new LinkedBlockingQueue<>();

        @Override public void onRunStarted(RunStartedHookEvent event) { calls.add("started"); }
        @Override public void onBeforeIntent(BeforeIntentHookEvent event) { calls.add("before"); }
        @Override public void onIntentRecorded(IntentRecordedHookEvent event) { calls.add("recorded"); }
        @Override public void onBeforeSkillInvoke(BeforeSkillInvokeHookEvent event) { calls.add("skill"); }
        @Override public void onRunAsyncWaiting(RunAsyncWaitingHookEvent event) { calls.add("waiting"); }
        @Override public void onRunFinished(RunFinishedHookEvent event) { calls.add("finished"); }
    }
}
