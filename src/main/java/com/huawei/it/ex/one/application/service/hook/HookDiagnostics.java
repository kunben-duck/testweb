/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.hook;

import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;

import java.util.Locale;
import java.util.ServiceConfigurationError;
import java.util.StringJoiner;
import java.util.concurrent.atomic.AtomicLongArray;

/** 每个发布器和处理器各有一组固定计数。只有共享诊断线程负责格式化和输出。 */
final class HookDiagnostics {
    enum Reason {
        CAPTURE_FAILED, NO_SYNCHRONIZATION, QUEUE_REJECTED, QUEUE_EXPIRED, SUBMIT_FAILED,
        HANDLER_FAILED, LINKAGE_ERROR, SERVICE_CONFIGURATION_ERROR, CIRCUIT_OPEN, WORKER_UNCAUGHT
    }

    private static final AppLogger LOG = AppLoggerFactory.getLogger(HookDiagnostics.class);
    private final AtomicLongArray failures = new AtomicLongArray(Reason.values().length);
    private final String component;

    HookDiagnostics(String component) {
        this.component = component;
    }

    void dropped(Reason reason) {
        failures.incrementAndGet(reason.ordinal());
    }

    void report() {
        try {
            var summary = new StringJoiner(", ");
            for (Reason reason : Reason.values()) {
                long count = failures.getAndSet(reason.ordinal(), 0L);
                if (count != 0) {
                    summary.add(reason.name().toLowerCase(Locale.ROOT) + "=" + count);
                }
            }
            if (summary.length() > 0) {
                LOG.warn("Chat flow hook dropped: component={}, {}", component, summary.toString());
            }
        } catch (RuntimeException | LinkageError | ServiceConfigurationError ignored) {
            // A broken logging backend must not suppress subsequent reports.
        }
    }
}
