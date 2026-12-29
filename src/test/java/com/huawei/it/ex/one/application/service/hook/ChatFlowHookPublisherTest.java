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
import com.huawei.it.ex.one.application.integration.hook.RunFinishedHookEvent;
import com.huawei.it.ex.one.application.integration.hook.RunStartedHookEvent;
import com.huawei.it.ex.one.application.service.observation.ObservationTestFixture;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

class ChatFlowHookPublisherTest {
    private final ApplicationContextRunner spring = new ApplicationContextRunner()
            .withUserConfiguration(ChatFlowHookConfiguration.class);

    @Test
    void disabledOrNoBeansDoesNotReadRunOrRegisterCallbacks() {
        var input = mock(ChatRun.class);
        var listener = mock(ChatFlowHook.class);
        spring.withBean(ChatFlowHook.class, () -> listener).run(context -> {
            var publisher = context.getBean(ChatFlowHookPublisher.class);
            assertThat(publisher).isSameAs(ChatFlowHookPublisher.NOOP);
            publisher.runStarted(input);
        });
        spring.withPropertyValues("financeex.chat-flow-hook.enabled=true").run(context -> {
            var publisher = context.getBean(ChatFlowHookPublisher.class);
            publisher.runStarted(input);
            assertThat(ReflectionTestUtils.getField(publisher, "workers")).isEqualTo(List.of());
            assertThat(ReflectionTestUtils.getField(publisher, "reporter")).isNull();
        });
        verifyNoInteractions(input, listener);
    }

    @Test
    void springDiscoversHandlersAndPublishesOnlyCommittedMatchingFacts() {
        var starts = new LinkedBlockingQueue<RunStartedHookEvent>();
        var ends = new LinkedBlockingQueue<RunFinishedHookEvent>();
        var listener = new ChatFlowHook() {
            @Override public void onRunStarted(RunStartedHookEvent event) { starts.add(event); }
            @Override public void onRunFinished(RunFinishedHookEvent event) { ends.add(event); }
        };
        spring.withPropertyValues("financeex.chat-flow-hook.enabled=true")
                .withBean(ChatFlowHook.class, () -> listener).run(context -> {
                    var publisher = context.getBean(ChatFlowHookPublisher.class);
                    var tx = new TransactionTemplate(new ObservationTestFixture.LocalTransactions());
                    tx.executeWithoutResult(status -> {
                        publisher.runStarted(run("rollback"));
                        publisher.runFinished(run("rollback").failed(7), ChatRunStatus.FAILED, 7, null);
                        status.setRollbackOnly();
                    });
                    publisher.runFinished(run("lost").failed(8), ChatRunStatus.COMPLETED, 8, null);
                    publisher.runFinished(run("lost").failed(8), ChatRunStatus.FAILED, 7, null);
                    tx.executeWithoutResult(status -> {
                        publisher.runStarted(run("winner"));
                        publisher.runFinished(run("winner").completed(9), ChatRunStatus.COMPLETED, 9, null);
                        assertThat(starts).isEmpty();
                        assertThat(ends).isEmpty();
                    });
                    var end = ends.poll(3, TimeUnit.SECONDS);
                    assertThat(end.context().runId()).isEqualTo("winner");
                    assertThat(end.context().turnTraceId()).isNull();
                    assertThat(starts).singleElement().satisfies(event ->
                            assertThat(event.context().runId()).isEqualTo("winner"));
                });
    }

    @Test
    void blockedAndFailingHandlersDoNotBlockCallerOrOtherHandlersWhenOneQueueIsFull() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var slowCalls = new LinkedBlockingQueue<String>();
        var fastCalls = new LinkedBlockingQueue<String>();
        var slow = new ChatFlowHook() {
            @Override public void onRunStarted(RunStartedHookEvent event) {
                slowCalls.add(event.context().runId());
                if ("1".equals(event.context().runId())) {
                    entered.countDown();
                    awaitRelease(release);
                    throw new IllegalStateException("isolated failure");
                }
            }
        };
        var fast = new ChatFlowHook() {
            @Override public void onRunStarted(RunStartedHookEvent event) {
                fastCalls.add(event.context().runId());
            }
        };
        try (var publisher = new DefaultChatFlowHookPublisher(List.of(slow, fast), 1, Duration.ofSeconds(10))) {
            publisher.runStarted(run("1"));
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(fastCalls.poll(3, TimeUnit.SECONDS)).isEqualTo("1");
            publisher.runStarted(run("2"));
            assertThat(fastCalls.poll(3, TimeUnit.SECONDS)).isEqualTo("2");
            publisher.runStarted(run("3"));
            assertThat(fastCalls.poll(3, TimeUnit.SECONDS)).isEqualTo("3");
            assertThat(slowCalls).containsExactly("1");
            release.countDown();
            assertThat(slowCalls.poll()).isEqualTo("1");
            assertThat(slowCalls.poll(3, TimeUnit.SECONDS)).isEqualTo("2");
            publisher.runStarted(run("4"));
            assertThat(slowCalls.poll(3, TimeUnit.SECONDS)).isEqualTo("4");
        } finally {
            release.countDown();
        }
    }

    @Test
    void expiredWorkIsSkippedAndWorkerAcceptsNewEvents() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var observed = new LinkedBlockingQueue<String>();
        var clock = new AtomicLong();
        var listener = new ChatFlowHook() {
            @Override public void onRunStarted(RunStartedHookEvent event) { }
        };
        try (var worker = new HookWorker(listener, 1, 4, TimeUnit.MILLISECONDS.toNanos(500),
                getClass().getClassLoader(), clock::get)) {
            worker.offer(RunStartedHookEvent.class, hook -> {
                entered.countDown();
                awaitRelease(release);
            });
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            worker.offer(RunStartedHookEvent.class, hook -> observed.add("stale"));
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(500));
            release.countDown();
            worker.offer(RunStartedHookEvent.class, hook -> observed.add("fresh"));
            assertThat(observed.poll(3, TimeUnit.SECONDS)).isEqualTo("fresh");
        } finally {
            release.countDown();
        }
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            release.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private ChatRun run(String id) {
        Instant now = Instant.now();
        return new ChatRun(id, "tenant", "user", "session", ChatRunStatus.RUNNING, "DOMAIN_AGENT",
                "skill", "domain-agent", null, null, null, null, now, null,
                Map.of("traceId", "untrusted"), now, now);
    }
}
