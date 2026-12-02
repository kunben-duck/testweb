/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.PayloadApplicationEvent;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

@EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
class WorkbenchTenantIsolationDatabaseTest {
    @Test
    void identicalRequestsInTwoTenantsCannotReadOrChangeEachOthersTask() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            var dictionary = f.request("00");
            f.jdbc.update("INSERT INTO fin_ex_wb_task_schema_t VALUES (?,?,?,?,?,now(),now())",
                    "other", dictionary.path("appId").textValue(), dictionary.path("schemaVersion").textValue(),
                    dictionary.required("definition").toString(), dictionary.path("semanticDocRef").textValue());
            var access = f.app.getBean(WorkbenchTaskAccess.class);
            var a = access.authenticate(List.of("demo"));
            var b = access.authenticate(List.of("other"));
            var create = f.app.getBean(WorkbenchTaskCreation.class);
            var ingress = f.app.getBean(WorkbenchTaskIngress.class);
            var wakes = new AtomicInteger();
            f.app.addApplicationListener(event -> {
                if (event instanceof PayloadApplicationEvent<?> payload
                        && payload.getPayload() instanceof WorkbenchTaskSignals.Wake) wakes.incrementAndGet();
            });
            var first = create.create(a, f.request("01"));
            var second = create.create(b, f.request("01"));
            assertThat(first.created()).isTrue();
            assertThat(second.created()).isTrue();
            String task = first.response().required("taskId").textValue();
            assertThat(second.response().required("taskId").textValue()).isNotEqualTo(task);
            assertThat(create.create(a, f.request("01")).response()).isEqualTo(first.response());
            assertThat(create.create(b, f.request("01")).response()).isEqualTo(second.response());

            for (String batch : List.of("02", "03", "04")) {
                assertCrossTenantRejected(f, ingress, b, task, batch, wakes);
                int before = wakes.get();
                var accepted = ingress.sync(a, task, f.request(batch));
                assertThat(accepted).isEqualTo(f.expected(batch));
                assertThat(wakes.get()).isGreaterThan(before);
                assertCrossTenantRejected(f, ingress, b, task, batch, wakes);
                assertThat(ingress.sync(a, task, f.request(batch))).isEqualTo(accepted);
            }
        }
    }

    private static void assertCrossTenantRejected(WorkbenchMonthlyCloseFixture f, WorkbenchTaskIngress ingress,
            WorkbenchTaskAccess.Caller other, String task, String batch, AtomicInteger wakes) {
        int signals = wakes.get();
        var before = snapshot(f, task);
        assertThatThrownBy(() -> ingress.sync(other, task, f.request(batch)))
                .isInstanceOfSatisfying(WorkbenchTaskFault.class, fault -> {
                    assertThat(fault.status()).isEqualTo(404);
                    assertThat(fault.publicResponse()).isEqualTo(Map.of("code", "TASK_RESOURCE_NOT_FOUND"));
                });
        assertThat(snapshot(f, task)).isEqualTo(before);
        assertThat(wakes.get()).isEqualTo(signals);
    }

    private static Map<String, Object> snapshot(WorkbenchMonthlyCloseFixture f, String task) {
        return f.jdbc.queryForMap("""
                SELECT t.status, t.task_version, t.last_feed_seq, t.last_task_output_seq,
                    (SELECT count(*) FROM fin_ex_wb_task_event_t WHERE task_id=t.task_id) AS events,
                    (SELECT count(*) FROM fin_ex_wb_task_output_frame_t WHERE task_id=t.task_id) AS batches,
                    (SELECT count(*) FROM fin_ex_wb_task_audit_t WHERE task_id=t.task_id) AS audits
                FROM fin_ex_wb_task_t t WHERE t.task_id=?
                """, task);
    }
}
