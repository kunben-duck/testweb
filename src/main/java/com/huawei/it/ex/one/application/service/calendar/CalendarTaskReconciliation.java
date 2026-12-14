/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import com.huawei.it.ex.one.application.port.calendar.CalendarTaskLinkStore;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;

import reactor.core.scheduler.Schedulers;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.concurrent.atomic.AtomicBoolean;

@Component
@ConditionalOnProperty(prefix = "financeex.workbench", name = {"enabled", "calendar.enabled"}, havingValue = "true")
public class CalendarTaskReconciliation {
    private static final AppLogger LOG = AppLoggerFactory.getLogger(CalendarTaskReconciliation.class);
    private final CalendarTaskLinkStore links;
    private final AtomicBoolean running = new AtomicBoolean();

    public CalendarTaskReconciliation(CalendarTaskLinkStore links) {
        this.links = links;
    }

    @TransactionalEventListener
    public void afterCreation(CalendarTaskLinks.Created event) {
        schedule(event.taskId());
    }

    @Scheduled(fixedDelayString = "${financeex.workbench.calendar.reconcile-interval:30000}")
    public void schedule() {
        schedule(null);
    }

    private void schedule(String createdTaskId) {
        if (!running.compareAndSet(false, true)) return;
        try {
            // Do not borrow another DB connection while the creating transaction is releasing its own.
            Schedulers.boundedElastic().schedule(() -> repair(createdTaskId));
        } catch (RuntimeException ex) {
            running.set(false);
            LOG.warn("Calendar task reconciliation not scheduled: {}", ex.getClass().getSimpleName());
        }
    }

    private void repair(String createdTaskId) {
        try {
            links.reconcile(createdTaskId);
        } catch (RuntimeException ex) {
            LOG.warn("Calendar task reconciliation deferred: {}", ex.getClass().getSimpleName());
        } finally {
            running.set(false);
        }
    }
}
