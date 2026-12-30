/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;

import java.util.ServiceConfigurationError;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Best effort only. A stalled adapter must neither occupy a chat thread nor stall the other channel. */
final class ProactiveDeliveryQueue implements AutoCloseable {
    private static final AppLogger LOG = AppLoggerFactory.getLogger(ProactiveDeliveryQueue.class);
    private final ThreadPoolExecutor worker;
    private final String name;
    private final AtomicLong drops = new AtomicLong();
    private long lastWarning;

    ProactiveDeliveryQueue(String name) {
        this.name = name;
        worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), task -> {
            Thread thread = Thread.ofPlatform().daemon(true).name(name)
                    .inheritInheritableThreadLocals(false).unstarted(task);
            thread.setContextClassLoader(ProactiveDeliveryQueue.class.getClassLoader());
            thread.setUncaughtExceptionHandler((ignored, failure) -> drops.incrementAndGet());
            return thread;
        }, (task, pool) -> drops.incrementAndGet());
    }

    void submit(Runnable delivery) {
        long submitted = System.nanoTime();
        try {
            worker.execute(() -> {
                try {
                    if (System.nanoTime() - submitted >= TimeUnit.SECONDS.toNanos(5)) {
                        drops.incrementAndGet();
                    } else {
                        delivery.run();
                    }
                } catch (RuntimeException | LinkageError | ServiceConfigurationError ignored) {
                    drops.incrementAndGet();
                } finally {
                    reportDrops();
                }
            });
        } catch (RuntimeException | LinkageError ignored) {
            drops.incrementAndGet();
        }
    }

    private void reportDrops() {
        long now = System.nanoTime();
        if (drops.get() > 0 && (lastWarning == 0 || now - lastWarning >= TimeUnit.MINUTES.toNanos(1))) {
            lastWarning = now;
            LOG.warn("Proactive delivery dropped: channel={}, count={}", name, drops.getAndSet(0));
        }
    }

    @Override
    public void close() {
        worker.shutdownNow();
    }
}
