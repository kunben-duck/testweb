/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputWriter;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;

import jakarta.annotation.PreDestroy;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@ConditionalOnProperty(prefix = "financeex.workbench", name = "enabled", havingValue = "true")
public class WorkbenchTaskReplayCleanup {
    private static final AppLogger LOG = AppLoggerFactory.getLogger(WorkbenchTaskReplayCleanup.class);
    private final WorkbenchOutputWriter db;
    private final AtomicBoolean active = new AtomicBoolean();
    private volatile Disposable subscription;
    public WorkbenchTaskReplayCleanup(WorkbenchOutputWriter db) { this.db = db; }

    @Scheduled(fixedDelayString = "${financeex.workbench.dispatch-interval:3000}")
    void prune() {
        if (!active.compareAndSet(false, true)) return;
        subscription = Mono.fromCallable(() -> db.prune(Instant.now())).subscribeOn(Schedulers.boundedElastic())
                .doFinally(signal -> active.set(false))
                .subscribe(ignored -> { }, ex -> LOG.warn("Workbench replay cleanup unavailable: {}", ex.getClass().getSimpleName()));
    }
    @PreDestroy
    void close() {
        Disposable work = subscription;
        if (work != null) work.dispose();
    }
}
