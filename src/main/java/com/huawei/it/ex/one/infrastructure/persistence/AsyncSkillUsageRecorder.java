/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import com.huawei.it.ex.one.application.config.SkillUsageProperties;
import com.huawei.it.ex.one.application.integration.agent.SkillUsageRecorder;
import com.huawei.it.ex.one.application.integration.id.IdGenerateContext;
import com.huawei.it.ex.one.application.integration.id.IdGenerator;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** 独立有界写入，拒绝时只计数，不在 HTTP 或 WebSocket 线程执行 SQL 或打印日志。 */
@Component
@EnableConfigurationProperties(SkillUsageProperties.class)
public final class AsyncSkillUsageRecorder implements SkillUsageRecorder, AutoCloseable {
    private static final AppLogger LOG = AppLoggerFactory.getLogger(AsyncSkillUsageRecorder.class);
    private static final int QUEUE_CAPACITY = 256;
    private static final long WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(60);

    private final UserSkillUsageMapper mapper;
    private final IdGenerator ids;
    private final TransactionTemplate transaction;
    private final long queueWaitNanos;
    private final LongSupplier nanoTime;
    private final ThreadPoolExecutor executor;
    private final AtomicLong rejected = new AtomicLong();
    private long expired;
    private long failed;
    private long lastWarning;

    @Autowired
    public AsyncSkillUsageRecorder(UserSkillUsageMapper mapper, IdGenerator ids,
                                   PlatformTransactionManager manager, SkillUsageProperties properties) {
        this(mapper, ids, manager, properties, System::nanoTime);
    }

    AsyncSkillUsageRecorder(UserSkillUsageMapper mapper, IdGenerator ids, PlatformTransactionManager manager,
                            SkillUsageProperties properties, LongSupplier nanoTime) {
        this.mapper = mapper;
        this.ids = ids;
        this.nanoTime = nanoTime;
        this.queueWaitNanos = properties.getQueueWaitTimeout().toNanos();
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Duration timeout = properties.getTransactionTimeout();
        transaction.setTimeout(Math.toIntExact(timeout.getSeconds() + (timeout.getNano() == 0 ? 0 : 1)));
        this.executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                task -> {
                    Thread worker = Thread.ofPlatform().daemon(true).name("finex-skill-usage")
                            .inheritInheritableThreadLocals(false).unstarted(task);
                    worker.setContextClassLoader(AsyncSkillUsageRecorder.class.getClassLoader());
                    worker.setUncaughtExceptionHandler((thread, error) -> rejected.incrementAndGet());
                    return worker;
                }, (task, pool) -> rejected.incrementAndGet());
    }

    @Override
    public void record(String tenantId, String userId, Long globalUserId, TargetType targetType, String skillId) {
        try {
            if (invalid(tenantId, 64) || invalid(userId, 64) || targetType == null || invalid(skillId, 128)) {
                rejected.incrementAndGet();
                return;
            }
            LocalDateTime usedAt = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
            long submittedAt = nanoTime.getAsLong();
            executor.execute(() -> {
                try {
                    if (nanoTime.getAsLong() - submittedAt >= queueWaitNanos) {
                        expired++;
                        return;
                    }
                    String id = ids.newId("usage", IdGenerateContext.of(tenantId, userId));
                    var row = new UserSkillUsageRow(id, tenantId, userId, globalUserId, targetType, skillId, usedAt);
                    transaction.executeWithoutResult(status -> mapper.upsert(row));
                } catch (RuntimeException ignored) {
                    failed++;
                } finally {
                    reportDrops();
                }
            });
        } catch (RuntimeException ignored) {
            rejected.incrementAndGet();
        }
    }

    private boolean invalid(String value, int limit) {
        return value == null || value.isBlank() || value.codePointCount(0, value.length()) > limit;
    }

    // Only the single writer drains the counters. Never include identity, SQL or exception text.
    private void reportDrops() {
        if (expired == 0 && failed == 0 && rejected.get() == 0) {
            return;
        }
        long now = System.nanoTime();
        if (lastWarning != 0 && now - lastWarning < WARN_INTERVAL_NANOS) {
            return;
        }
        lastWarning = now;
        LOG.warn("Recent skill usage dropped: rejected={}, queueExpired={}, writeFailures={}",
                rejected.getAndSet(0), expired, failed);
        expired = 0;
        failed = 0;
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
