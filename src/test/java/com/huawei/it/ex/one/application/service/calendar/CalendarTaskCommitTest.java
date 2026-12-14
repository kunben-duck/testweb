/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import static org.assertj.core.api.Assertions.assertThat;

import com.huawei.it.ex.one.application.port.calendar.CalendarTaskLinkStore;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

class CalendarTaskCommitTest {
    @EnableTransactionManagement
    static class Transactions { }

    @Test
    void repairOnlyObservesCommittedTaskCreationsAndDoesNotHoldTheAdmissionThread() throws Exception {
        try (var app = new AnnotationConfigApplicationContext()) {
            TestPropertyValues.of("financeex.workbench.enabled=true", "financeex.workbench.calendar.enabled=true")
                    .applyTo(app);
            var received = new LinkedBlockingQueue<String>();
            app.registerBean(CalendarTaskLinkStore.class, () -> id -> {
                received.add(id);
                return 1;
            });
            app.register(Transactions.class, TestTransactions.class, CalendarTaskReconciliation.class);
            app.refresh();
            var tx = new TransactionTemplate(app.getBean(TestTransactions.class));
            tx.executeWithoutResult(status -> {
                app.publishEvent(new CalendarTaskLinks.Created("rolled-back"));
                status.setRollbackOnly();
            });
            tx.executeWithoutResult(status -> {
                app.publishEvent(new CalendarTaskLinks.Created("committed"));
                assertThat(received).isEmpty();
            });
            assertThat(received.poll(5, TimeUnit.SECONDS)).isEqualTo("committed");
            assertThat(received).isEmpty();
        }
    }

    static class TestTransactions extends AbstractPlatformTransactionManager {
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object tx, TransactionDefinition definition) { }
        @Override protected void doCommit(DefaultTransactionStatus status) { }
        @Override protected void doRollback(DefaultTransactionStatus status) { }
    }
}
