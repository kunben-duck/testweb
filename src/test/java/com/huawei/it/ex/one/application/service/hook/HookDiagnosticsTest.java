/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.hook;

import static org.assertj.core.api.Assertions.assertThat;

import com.huawei.it.ex.one.application.integration.hook.BeforeIntentHookEvent;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHook;
import com.huawei.it.ex.one.application.integration.hook.RunFinishedHookEvent;
import com.huawei.it.ex.one.application.integration.hook.RunStartedHookEvent;
import com.huawei.it.ex.one.application.integration.intent.IntentAgentRouteRequest;
import com.huawei.it.ex.one.application.service.observation.ObservationTestFixture;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;
import com.huawei.it.ex.one.domain.chat.ChatSession;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

class HookDiagnosticsTest {
    private final Logger logger = (Logger) LoggerFactory.getLogger(HookDiagnostics.class);
    private final LinkedBlockingQueue<Warning> reports = new LinkedBlockingQueue<>();
    private final CountDownLatch logRelease = new CountDownLatch(1);
    private final AtomicReference<Error> failNext = new AtomicReference<>();
    private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
        @Override protected void append(ILoggingEvent event) {
            reports.add(new Warning(Thread.currentThread(), event.getFormattedMessage()));
            Error failure = failNext.getAndSet(null);
            if (failure != null) {
                throw failure;
            }
            waitFor(logRelease);
        }
    };

    @BeforeEach
    void capture() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logRelease.countDown();
        logger.detachAppender(appender);
        appender.stop();
    }

    @Test
    void blockedHandlersAndBlockedLogCannotDelayCommitOrIntentAndShareOneReporter() throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var publisher = start(List.of(blocking(entered, release), blocking(entered, release)));
        Thread reporter;
        try (publisher; var calls = Executors.newVirtualThreadPerTaskExecutor()) {
            var run = ChatFlowHookRegistrationTest.run();
            publisher.runStarted(run);
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            publisher.runStarted(run);
            var rejected = calls.submit(() -> publisher.runStarted(run));
            Warning first = nextReport();
            reporter = first.thread();
            assertThat(reporter.getName()).isEqualTo("chat-flow-hook-diagnostics");
            assertThat(reporter.getContextClassLoader()).isSameAs(getClass().getClassLoader());
            assertThat(first.text()).contains("queue_rejected=");
            rejected.get(2, TimeUnit.SECONDS);
            var tx = new TransactionTemplate(new ObservationTestFixture.LocalTransactions());
            calls.submit(() -> tx.executeWithoutResult(status -> publisher.runStarted(run)))
                    .get(2, TimeUnit.SECONDS);
            calls.submit(() -> publisher.beforeIntent(request())).get(2, TimeUnit.SECONDS);
            assertThat(logRelease.getCount()).isOne();
            logRelease.countDown();
            assertThat(nextReport().thread()).isSameAs(reporter);
            var next = nextReport();
            assertThat(next.thread()).isSameAs(reporter);
            assertThat(next.text()).contains("queue_rejected=2");
        } finally {
            release.countDown();
            logRelease.countDown();
        }
        reporter.join(3000);
        assertThat(reporter.isAlive()).isFalse();
    }

    @Test
    void countsConcurrentDropsByReasonAndDrainsOnlyOnce() throws Exception {
        logRelease.countDown();
        var diagnostics = new HookDiagnostics("counter");
        try (var threads = Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < 4; i++) {
                threads.execute(() -> {
                    for (int j = 0; j < 1000; j++) {
                        diagnostics.dropped(HookDiagnostics.Reason.QUEUE_REJECTED);
                    }
                });
            }
        }
        diagnostics.dropped(HookDiagnostics.Reason.CIRCUIT_OPEN);
        assertThat(reports).isEmpty();
        diagnostics.report();
        assertThat(nextReport().text()).contains("component=counter", "queue_rejected=4000", "circuit_open=1");
        diagnostics.report();
        assertThat(reports).isEmpty();
    }

    @Test
    void loggingFailureDoesNotCancelFuturePublisherReports() throws Exception {
        logRelease.countDown();
        failNext.set(new NoSuchMethodError("broken logging backend"));
        try (var publisher = start(List.of(new ChatFlowHook() { }))) {
            publisher.runStarted(null);
            var first = nextReport();
            assertThat(first.text()).contains("component=publisher", "capture_failed=1");
            publisher.runStarted(null);
            var second = nextReport();
            assertThat(second.thread()).isSameAs(first.thread());
            assertThat(second.text()).contains("capture_failed=1");
        }
    }

    @Test
    void failedPublisherWarningDoesNotSkipWorkerInSameReportCycle() throws Exception {
        logRelease.countDown();
        var drained = new CountDownLatch(1);
        var listener = new ChatFlowHook() {
            @Override public void onRunStarted(RunStartedHookEvent event) {
                throw new ServiceConfigurationError("missing hook provider");
            }

            @Override public void onRunFinished(RunFinishedHookEvent event) {
                drained.countDown();
            }
        };
        try (var publisher = new DefaultChatFlowHookPublisher(List.of(listener), 4, Duration.ofSeconds(5))) {
            var run = ChatFlowHookRegistrationTest.run();
            publisher.runStarted(null);
            publisher.runStarted(run);
            publisher.runFinished(run.completed(2), ChatRunStatus.COMPLETED, 2, null);
            assertThat(drained.await(3, TimeUnit.SECONDS)).isTrue();

            failNext.set(new ServiceConfigurationError("missing logging provider"));
            ReflectionTestUtils.invokeMethod(publisher, "report");
            assertThat(nextReport().text()).contains("component=publisher", "capture_failed=1");
            assertThat(nextReport().text()).contains("service_configuration_error=1");
        }
    }

    @Test
    void brokenLogProviderDoesNotCancelSubsequentWorkerReports() throws Exception {
        logRelease.countDown();
        failNext.set(new ServiceConfigurationError("missing logging provider"));
        var listener = new ChatFlowHook() {
            @Override public void onRunStarted(RunStartedHookEvent event) {
                throw new IllegalStateException("handler failed");
            }
        };
        try (var publisher = start(List.of(listener))) {
            publisher.runStarted(null);
            var first = nextReport();
            assertThat(first.text()).contains("component=publisher", "capture_failed=1");
            publisher.runStarted(ChatFlowHookRegistrationTest.run());
            var next = nextReport();
            assertThat(next.thread()).isSameAs(first.thread());
            assertThat(next.text()).contains("handler_failed=1");
        }
    }

    private DefaultChatFlowHookPublisher start(List<ChatFlowHook> hooks) {
        var publisher = new DefaultChatFlowHookPublisher(() -> hooks, 1, Duration.ofSeconds(30),
                getClass().getClassLoader(), System::nanoTime, Duration.ofMillis(50));
        publisher.afterSingletonsInstantiated();
        return publisher;
    }

    private IntentAgentRouteRequest request() {
        var session = new ChatSession("session", "tenant", "user", "title", "ACTIVE", "web",
                Instant.now(), Instant.now());
        return new IntentAgentRouteRequest(new UserContext("tenant", "user", "user"), session,
                null, null, "run", "first_turn");
    }

    private ChatFlowHook blocking(CountDownLatch entered, CountDownLatch release) {
        return new ChatFlowHook() {
            @Override public void onRunStarted(RunStartedHookEvent event) {
                entered.countDown();
                waitFor(release);
            }

            @Override public void onBeforeIntent(BeforeIntentHookEvent event) {
                throw new AssertionError("queue should be full");
            }
        };
    }

    private Warning nextReport() throws Exception {
        var warning = reports.poll(3, TimeUnit.SECONDS);
        assertThat(warning).isNotNull();
        return warning;
    }

    private static void waitFor(CountDownLatch release) {
        try {
            release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private record Warning(Thread thread, String text) { }
}
