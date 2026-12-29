/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.hook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.huawei.it.ex.one.application.config.ChatFlowHookConfiguration;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHook;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHookPublisher;
import com.huawei.it.ex.one.application.integration.hook.RunStartedHookEvent;
import com.huawei.it.ex.one.application.service.chat.ChatRunApplicationService;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Lazy;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

class ChatFlowHookRegistrationTest {
    private final ApplicationContextRunner spring = new ApplicationContextRunner()
            .withInitializer(ctx -> ((DefaultListableBeanFactory) ctx.getBeanFactory())
                    .setAllowCircularReferences(false))
            .withUserConfiguration(ChatFlowHookConfiguration.class);

    @Lazy
    static class DependentHook implements ChatFlowHook {
        private final ChatRunApplicationService runs;
        private final LinkedBlockingQueue<ChatRunApplicationService> calls = new LinkedBlockingQueue<>();

        DependentHook(ChatRunApplicationService runs) {
            this.runs = runs;
        }

        @Override public void onRunStarted(RunStartedHookEvent event) {
            calls.add(runs);
        }
    }

    @Test
    void listenerCanDependOnRunServiceAndIsResolvedBeforeFirstEvent() {
        spring.withPropertyValues("financeex.chat-flow-hook.enabled=true")
                .withBean(ChatRunApplicationService.class, () -> new ChatRunApplicationService(
                        null, null, null, null, null, null, null, null, null))
                .withBean("dependent", DependentHook.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBeanFactory().containsSingleton("dependent")).isTrue();
                    var publisher = context.getBean(ChatFlowHookPublisher.class);
                    publisher.runStarted(run());
                    assertThat(context.getBean(DependentHook.class).calls.poll(3, TimeUnit.SECONDS))
                            .isSameAs(context.getBean(ChatRunApplicationService.class));
                });
    }

    @Test
    void disabledDoesNotResolveLazyHooks() {
        spring.withBean(ChatFlowHook.class, () -> {
            throw new AssertionError("lazy hook instantiated");
        }, definition -> definition.setLazyInit(true)).run(context ->
                assertThat(context.getBean(ChatFlowHookPublisher.class)).isSameAs(ChatFlowHookPublisher.NOOP));
    }

    @Test
    void usesApplicationLoaderWithoutInheritingRequestStateAndStopsOnContextClose() throws Exception {
        var request = new InheritableThreadLocal<String>();
        var applicationLoader = new ClassLoader(getClass().getClassLoader()) { };
        var caller = Thread.currentThread();
        var callerLoader = caller.getContextClassLoader();
        var threads = new LinkedBlockingQueue<Thread>();
        var inherited = new AtomicReference<String>();
        var hook = new ChatFlowHook() {
            @Override public void onRunStarted(RunStartedHookEvent event) {
                inherited.set(request.get());
                threads.add(Thread.currentThread());
            }
        };
        spring.withClassLoader(applicationLoader).withPropertyValues("financeex.chat-flow-hook.enabled=true")
                .withBean(ChatFlowHook.class, () -> hook).run(context -> {
                    var publisher = context.getBean(ChatFlowHookPublisher.class);
                    try {
                        request.set("private");
                        caller.setContextClassLoader(new ClassLoader(applicationLoader) { });
                        publisher.runStarted(run());
                        var thread = threads.poll(3, TimeUnit.SECONDS);
                        assertThat(thread).isNotNull();
                        assertThat(thread.getContextClassLoader()).isSameAs(applicationLoader);
                        assertThat(inherited.get()).isNull();
                        threads.add(thread);
                    } finally {
                        request.remove();
                        caller.setContextClassLoader(callerLoader);
                    }
                });
        var worker = threads.remove();
        worker.join(3000);
        assertThat(worker.isAlive()).isFalse();
    }

    @Test
    void closeWhileResolvingHooksPreventsLateInstallation() throws Exception {
        var resolving = new CountDownLatch(1);
        var hooks = new CompletableFuture<List<ChatFlowHook>>();
        var publisher = new DefaultChatFlowHookPublisher(() -> {
            resolving.countDown();
            return hooks.join();
        }, 1, Duration.ofSeconds(1), getClass().getClassLoader());
        var input = mock(ChatRun.class);
        try (publisher; var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var init = executor.submit(publisher::afterSingletonsInstantiated);
            try {
                assertThat(resolving.await(3, TimeUnit.SECONDS)).isTrue();
                publisher.runStarted(input);
                executor.submit(publisher::close).get(3, TimeUnit.SECONDS);
            } finally {
                hooks.complete(List.of(new ChatFlowHook() { }));
            }
            init.get(3, TimeUnit.SECONDS);
            publisher.afterSingletonsInstantiated();
            publisher.runStarted(input);
            verifyNoInteractions(input);
        }
    }

    @Test
    void lateCommitAfterCloseCannotRecreateWorkers() {
        var hook = mock(ChatFlowHook.class);
        var publisher = new DefaultChatFlowHookPublisher(List.of(hook), 2, Duration.ofSeconds(1));
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            publisher.runStarted(run());
            var callbacks = TransactionSynchronizationManager.getSynchronizations();
            assertThat(callbacks).hasSize(1);
            publisher.close();
            publisher.close();
            callbacks.getFirst().afterCommit();
            publisher.runStarted(run());
            assertThat(TransactionSynchronizationManager.getSynchronizations()).hasSize(1);
            verifyNoInteractions(hook);
        } finally {
            TransactionSynchronizationManager.clear();
            publisher.close();
        }
    }

    static ChatRun run() {
        Instant now = Instant.now();
        return new ChatRun("run", "tenant", "user", "session", ChatRunStatus.RUNNING, "DOMAIN_AGENT",
                "skill", "domain-agent", null, null, null, null, now, null, Map.of(), now, now);
    }
}
