/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.SkillUsageProperties;
import com.huawei.it.ex.one.application.integration.agent.SkillUsageRecorder.TargetType;
import com.huawei.it.ex.one.infrastructure.id.UuidIdGenerator;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

class AsyncSkillUsageRecorderTest {
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final SkillUsageProperties properties = new SkillUsageProperties();

    @BeforeEach
    void setUp() {
        when(manager.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
    }

    @Test
    void snapshotUsesUtcDispatchTimeAndDoesNotDependOnCallerContextOrDatabaseSuccess() throws Exception {
        var rows = new LinkedBlockingQueue<UserSkillUsageRow>();
        var attempts = new AtomicInteger();
        var inherited = new InheritableThreadLocal<String>();
        var leaked = new AtomicReference<String>();
        var blocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        UserSkillUsageMapper mapper = row -> {
            if (attempts.incrementAndGet() == 1) {
                blocked.countDown();
                await(release);
                throw new IllegalStateException("storage unavailable");
            }
            leaked.set(inherited.get());
            rows.add(row);
        };
        inherited.set("caller");
        try (var recorder = new AsyncSkillUsageRecorder(mapper, new UuidIdGenerator(), manager, properties)) {
            recorder.record("tenant", "100", 100L, TargetType.DOMAIN_AGENT, "a");
            assertThat(blocked.await(2, TimeUnit.SECONDS)).isTrue();
            var before = LocalDateTime.now(ZoneOffset.UTC).minusNanos(1000);
            recorder.record("tenant", "owner", null, TargetType.DOMAIN_EXPERT, "role");
            var after = LocalDateTime.now(ZoneOffset.UTC);
            assertThat(rows).isEmpty();
            release.countDown();
            var saved = rows.poll(2, TimeUnit.SECONDS);
            assertThat(saved).isNotNull();
            assertThat(saved.usedAt()).isBetween(before, after);
            assertThat(saved.id()).startsWith("usage_").hasSizeLessThanOrEqualTo(64);
            assertThat(saved.tenantId()).isEqualTo("tenant");
            assertThat(saved.userId()).isEqualTo("owner");
            assertThat(saved.globalUserId()).isNull();
            assertThat(saved.targetType()).isEqualTo(TargetType.DOMAIN_EXPERT);
            assertThat(saved.skillId()).isEqualTo("role");
            assertThat(leaked.get()).isNull();
            assertThat(attempts).hasValue(2);
        } finally {
            release.countDown();
            inherited.remove();
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {5000, 250})
    void queueExpirySkipsIdAndTransactionButKeepsNewerUsage(long waitMillis) throws Exception {
        properties.setQueueWaitTimeout(Duration.ofMillis(waitMillis));
        var now = new AtomicLong();
        var ids = new AtomicInteger();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var rows = new LinkedBlockingQueue<UserSkillUsageRow>();
        UserSkillUsageMapper mapper = row -> {
            if ("running".equals(row.skillId())) {
                started.countDown();
                await(release);
            }
            rows.add(row);
        };
        try (var recorder = new AsyncSkillUsageRecorder(mapper,
                (type, context) -> "usage_" + ids.incrementAndGet(), manager, properties, now::get)) {
            recorder.record("t", "42", 42L, TargetType.DOMAIN_AGENT, "running");
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            recorder.record("t", "42", 42L, TargetType.DOMAIN_AGENT, "over-limit");
            now.incrementAndGet();
            recorder.record("t", "42", 42L, TargetType.DOMAIN_AGENT, "at-limit");
            now.incrementAndGet();
            recorder.record("t", "42", 42L, TargetType.DOMAIN_EXPERT, "under-limit");
            now.set(TimeUnit.MILLISECONDS.toNanos(waitMillis) + 1);
            recorder.record("t", "42", 42L, TargetType.DOMAIN_AGENT, "fresh");
            release.countDown();

            assertThat(rows.poll(2, TimeUnit.SECONDS).skillId()).isEqualTo("running");
            assertThat(rows.poll(2, TimeUnit.SECONDS).skillId()).isEqualTo("under-limit");
            assertThat(rows.poll(2, TimeUnit.SECONDS).skillId()).isEqualTo("fresh");
            assertThat(ids).hasValue(3);
            assertThat(rows).isEmpty();
            verify(manager, times(3)).getTransaction(argThat(definition ->
                    definition.getPropagationBehavior() == TransactionDefinition.PROPAGATION_REQUIRES_NEW
                            && definition.getTimeout() == 2));
        } finally {
            release.countDown();
        }
    }

    @Test
    void overloadNeverRunsOnCallerAndDoesNotRetryOrTruncateInvalidTargets() throws Exception {
        var caller = Thread.currentThread();
        var onCaller = new AtomicBoolean();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var rows = new LinkedBlockingQueue<UserSkillUsageRow>();
        UserSkillUsageMapper mapper = row -> {
            if (Thread.currentThread() == caller) {
                onCaller.set(true);
                return;
            }
            started.countDown();
            await(release);
            rows.add(row);
        };
        var recorder = new AsyncSkillUsageRecorder(mapper, new UuidIdGenerator(), manager, properties);
        try {
            recorder.record("t", "42", 42L, TargetType.DOMAIN_AGENT, "a");
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            recorder.record("t", "42", 42L, TargetType.DOMAIN_AGENT, "x".repeat(129));
            recorder.record("t", "42", 42L, TargetType.DOMAIN_AGENT, "  ");
            for (int i = 0; i < 300; i++) {
                recorder.record("t", "42", 42L, TargetType.DOMAIN_AGENT, "skill-" + i);
            }
            assertThat(rows).isEmpty();
            assertThat(onCaller).isFalse();
            release.countDown();
            assertThat(rows.poll(2, TimeUnit.SECONDS).skillId()).isEqualTo("a");
            for (int i = 0; i < 256; i++) {
                var row = rows.poll(2, TimeUnit.SECONDS);
                assertThat(row.skillId()).isEqualTo("skill-" + i);
                assertThat(row.globalUserId()).isEqualTo(42L);
            }
            recorder.record("t", "42", 42L, TargetType.DOMAIN_AGENT, "resumed");
            assertThat(rows.poll(2, TimeUnit.SECONDS).skillId()).isEqualTo("resumed");
        } finally {
            release.countDown();
            recorder.close();
        }
        recorder.record("t", "42", 42L, TargetType.DOMAIN_AGENT, "closed");
        assertThat(rows).isEmpty();
        assertThat(onCaller).isFalse();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Release timed out");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
