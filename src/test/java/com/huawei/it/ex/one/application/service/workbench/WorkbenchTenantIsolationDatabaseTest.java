/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.huawei.it.ex.one.domain.auth.UserContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.List;

@EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
class WorkbenchTenantIsolationDatabaseTest {
    @Test
    void registeredAppDeterminesNonChatTenantAndSchemaVersionWhileQueriesUseUserContext() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            var create = f.app.getBean(WorkbenchTaskCreation.class);
            var queries = f.app.getBean(WorkbenchTaskQueries.class);
            register(f, "enterprise-east", "payroll", "1");
            register(f, "enterprise-east", "payroll", "2");
            var first = create.create(f.request("01"));
            String original = first.response().required("taskId").asText();

            for (String channel : List.of("AGENT", "EXTERNAL", "SCHEDULED")) {
                var request = f.request("01").put("appId", "payroll").put("channel", channel);
                request.withObject("/creator").put("id", "payroll");
                if (!"AGENT".equals(channel)) request.put("requestId", "payroll-" + channel);
                var second = create.create(request);
                String task = second.response().required("taskId").asText();
                assertThat(second.created()).isTrue();
                assertThat(task).isNotEqualTo(original);
                assertThat(f.jdbc.queryForMap("SELECT tenant_id, schema_version FROM fin_ex_wb_task_t WHERE task_id=?", task))
                        .containsEntry("tenant_id", "enterprise-east").containsEntry("schema_version", "2");
                var replay = create.create(request);
                assertThat(replay.created()).isFalse();
                assertThat(replay.response()).isEqualTo(second.response());

                var owner = new UserContext("enterprise-east", WorkbenchMonthlyCloseFixture.LIN.ownerUserId(), "Lin");
                assertThat(queries.detail(owner, task, null).required("taskId").asText()).isEqualTo(task);
                assertThatThrownBy(() -> queries.detail(WorkbenchMonthlyCloseFixture.LIN, task, null))
                        .hasMessage("TASK_RESOURCE_NOT_FOUND");
                assertThatThrownBy(() -> queries.detail(owner, original, null)).hasMessage("TASK_RESOURCE_NOT_FOUND");
            }
        }
    }

    @Test
    void ambiguousOrMissingRegistrationRejectsCreationWhileExistingTasksContinueById() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            var create = f.app.getBean(WorkbenchTaskCreation.class);
            var ingress = f.app.getBean(WorkbenchTaskIngress.class);
            String task = create.create(f.request("01")).response().required("taskId").asText();
            var missing = f.request("01").put("appId", "unregistered");
            missing.withObject("/creator").put("id", "unregistered");
            assertThatThrownBy(() -> create.create(missing)).isInstanceOfSatisfying(WorkbenchTaskFault.class, e -> {
                assertThat(e.status()).isEqualTo(400);
                assertThat(e.getMessage()).isEqualTo("INVALID_SCHEMA_REQUIRED");
            });
            register(f, "enterprise-east", "finance", "1");
            assertThatThrownBy(() -> create.create(f.request("01"))).isInstanceOfSatisfying(WorkbenchTaskFault.class, e -> {
                assertThat(e.status()).isEqualTo(409);
                assertThat(e.getMessage()).isEqualTo("APP_TENANT_AMBIGUOUS");
            });
            assertThat(f.jdbc.queryForObject("SELECT count(*) FROM fin_ex_wb_task_t", Integer.class)).isOne();

            for (String batch : List.of("02", "03", "04")) {
                var request = f.request(batch);
                assertThatThrownBy(() -> ingress.sync(task, request.deepCopy().put("agentId", "unassigned")))
                        .hasMessage("TASK_ACCESS_DENIED");
                var accepted = ingress.sync(task, request);
                assertThat(accepted).isEqualTo(f.expected(batch));
                assertThat(ingress.sync(task, request)).isEqualTo(accepted);
            }
        }
    }

    private static void register(WorkbenchMonthlyCloseFixture f, String tenant, String app, String version) {
        var schema = f.request("00");
        f.jdbc.update("INSERT INTO fin_ex_wb_task_schema_t VALUES (?,?,?,?,?,now(),now())", tenant, app, version,
                schema.required("definition").toString(), schema.required("semanticDocRef").asText());
    }
}
