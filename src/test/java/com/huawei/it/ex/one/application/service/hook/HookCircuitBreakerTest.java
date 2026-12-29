/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.hook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.huawei.it.ex.one.application.integration.hook.ChatFlowHook;
import com.huawei.it.ex.one.application.integration.hook.RunFinishedHookEvent;
import com.huawei.it.ex.one.application.integration.hook.RunStartedHookEvent;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.target.SingletonTargetSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

class HookCircuitBreakerTest {
    private final AtomicLong clock = new AtomicLong();
    private final List<Thread> attempts = new CopyOnWriteArrayList<>();
    private final AtomicInteger healthy = new AtomicInteger();
    private volatile boolean broken = true;

    @Test
    void missingServiceProviderTripsCircuitWithoutReplacingWorker(@TempDir Path root) throws Exception {
        var services = Files.createDirectories(root.resolve("META-INF/services"));
        Files.writeString(services.resolve(ChatFlowHook.class.getName()), "example.MissingHookProvider");
        try (var loader = new URLClassLoader(new URL[]{root.toUri().toURL()}, getClass().getClassLoader())) {
            assertThatThrownBy(() -> ServiceLoader.load(ChatFlowHook.class, loader).findFirst())
                    .isInstanceOf(ServiceConfigurationError.class).hasMessageContaining("example.MissingHookProvider");
            var faulty = new ChatFlowHook() {
                @Override public void onRunFinished(RunFinishedHookEvent event) {
                    attempts.add(Thread.currentThread());
                    if (broken) {
                        ServiceLoader.load(ChatFlowHook.class, loader).findFirst();
                    }
                }
            };
            try (var publisher = publisher(faulty)) {
                submitPairs(publisher, 32);
                assertThat(attempts).hasSize(3);
                broken = false;
                clock.addAndGet(TimeUnit.SECONDS.toNanos(60));
                submitPairs(publisher, 2);
                assertThat(attempts).hasSize(5).allMatch(thread -> thread == attempts.getFirst());
            }
        }
    }

    @Test
    void onlyOpaqueProxyIsolatesFailuresAndProbesByCallbackType() {
        var listener = new ChatFlowHook() {
            @Override public void onRunStarted(RunStartedHookEvent event) {
                healthy.incrementAndGet();
            }

            @Override public void onRunFinished(RunFinishedHookEvent event) {
                attempts.add(Thread.currentThread());
                if (broken) {
                    throw new ServiceConfigurationError("missing provider");
                }
            }
        };
        var source = new SingletonTargetSource(listener) {
            @Override public Class<?> getTargetClass() { return ChatFlowHook.class; }
        };
        var proxy = (ChatFlowHook) new ProxyFactory(ChatFlowHook.class, source).getProxy();
        try (var publisher = publisher(proxy)) {
            submitPairs(publisher, 32);
            assertThat(attempts).hasSize(3);
            assertThat(healthy).hasValue(32);
            clock.addAndGet(TimeUnit.SECONDS.toNanos(60));
            submitPairs(publisher, 2);
            assertThat(attempts).hasSize(4);
            assertThat(healthy).hasValue(34);
            broken = false;
            clock.addAndGet(TimeUnit.SECONDS.toNanos(60));
            submitPairs(publisher, 2);
            assertThat(attempts).hasSize(6).allMatch(thread -> thread == attempts.getFirst());
            assertThat(healthy).hasValue(36);
        }
    }

    @Test
    void knownTargetSharesOneCircuitAcrossCallbacksAndLoadingErrors() {
        var faulty = new ChatFlowHook() {
            @Override public void onRunStarted(RunStartedHookEvent event) {
                attempts.add(Thread.currentThread());
                throw new NoClassDefFoundError("missing class");
            }

            @Override public void onRunFinished(RunFinishedHookEvent event) {
                attempts.add(Thread.currentThread());
                throw new ServiceConfigurationError("missing provider");
            }
        };
        try (var publisher = publisher((ChatFlowHook) new ProxyFactory(faulty).getProxy())) {
            submitPairs(publisher, 32);
            assertThat(attempts).hasSize(3).allMatch(thread -> thread == attempts.getFirst());
        }
    }

    @Test
    void threeFailuresOpenOnlyOneWorkerAndOnlyAnImplementedCallbackCanProbe() {
        var faulty = new ChatFlowHook() {
            @Override public void onRunFinished(RunFinishedHookEvent event) {
                attempts.add(Thread.currentThread());
                if (broken) {
                    throw new NoSuchMethodError("incompatible SDK");
                }
            }
        };
        var other = new ChatFlowHook() {
            @Override public void onRunFinished(RunFinishedHookEvent event) { healthy.incrementAndGet(); }
        };
        var proxy = (ChatFlowHook) new ProxyFactory(faulty).getProxy();
        try (var publisher = publisher(proxy, other)) {
            submitPairs(publisher, 32);
            assertThat(healthy).hasValue(32);
            assertThat(attempts).hasSize(3);
            clock.addAndGet(TimeUnit.SECONDS.toNanos(60) - 1);
            submitPairs(publisher, 1);
            assertThat(attempts).hasSize(3);
            clock.incrementAndGet();
            submitPairs(publisher, 2);
            assertThat(attempts).hasSize(4);
            broken = false;
            submitPairs(publisher, 1);
            assertThat(attempts).hasSize(4);
            clock.addAndGet(TimeUnit.SECONDS.toNanos(60));
            submitPairs(publisher, 2);
            assertThat(attempts).hasSize(6).allMatch(thread -> thread == attempts.getFirst());
            assertThat(healthy).hasValue(38);
        }
    }

    @Test
    void ordinaryFailureOrSuccessInterruptsTheConsecutiveLinkageErrorCount() {
        var faulty = new ChatFlowHook() {
            @Override public void onRunStarted(RunStartedHookEvent event) {
                attempts.add(Thread.currentThread());
                switch (attempts.size()) {
                    case 3 -> throw new IllegalStateException("ordinary failure");
                    case 6 -> { }
                    default -> throw new NoClassDefFoundError("missing SDK");
                }
            }
        };
        try (var publisher = publisher(faulty)) {
            submitPairs(publisher, 32);
            assertThat(attempts).hasSize(9).allMatch(thread -> thread == attempts.getFirst());
        }
    }

    private DefaultChatFlowHookPublisher publisher(ChatFlowHook... handlers) {
        var publisher = new DefaultChatFlowHookPublisher(() -> List.of(handlers), 128,
                Duration.ofMinutes(5), getClass().getClassLoader(), clock::get, Duration.ofMinutes(1));
        publisher.afterSingletonsInstantiated();
        publisher.afterSingletonsInstantiated();
        return publisher;
    }

    private void submitPairs(DefaultChatFlowHookPublisher publisher, int count) {
        for (int i = 0; i < count; i++) {
            var run = ChatFlowHookRegistrationTest.run();
            publisher.runStarted(run);
            publisher.runFinished(run.completed(2), ChatRunStatus.COMPLETED, 2, null);
        }
        // Advance the fake clock only after both queues, including any pre-trip backlog, have drained.
        var workers = (List<?>) ReflectionTestUtils.getField(publisher, "workers");
        for (var worker : workers) {
            var pool = (ThreadPoolExecutor) ReflectionTestUtils.getField(worker, "executor");
            await().pollInterval(Duration.ofMillis(5)).atMost(Duration.ofSeconds(3))
                    .until(() -> pool.getCompletedTaskCount() == pool.getTaskCount());
        }
    }
}
