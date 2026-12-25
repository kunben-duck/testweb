/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.List;

@EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
class WorkbenchTenantIsolationDatabaseTest {
    @Test
    void legacyRequestsUseUniqueAppRegistrationAndReplayWithAnExplicitTenant() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            var create = f.app.getBean(WorkbenchTaskCreation.class);
            var queries = f.app.getBean(WorkbenchTaskQueries.class);
            register(f, "enterprise-east", "payroll", "1");
            register(f, "enterprise-east", "payroll", "2");
            var first = create.create(f.request("01"));
            String original = first.response().required("taskId").asText();

            for (String channel : List.of("AGENT", "EXTERNAL", "SCHEDULED")) {
                var request = f.request("01").put("appId", "payroll").put("channel", channel);
                request.remove("tenantId");
                request.withObject("/creator").put("id", "payroll");
                if (!"AGENT".equals(channel)) request.put("requestId", "payroll-" + channel);
                var second = create.create(request);
                String task = second.response().required("taskId").asText();
                assertThat(second.created()).isTrue();
                assertThat(task).isNotEqualTo(original);
                assertThat(f.jdbc.queryForMap("SELECT tenant_id, schema_version FROM fin_ex_wb_task_t WHERE task_id=?", task))
                        .containsEntry("tenant_id", "enterprise-east").containsEntry("schema_version", "2");
                var expectedHash = f.app.getBean(WorkbenchTaskJson.class).hash(request);
                assertThat(f.jdbc.queryForObject("SELECT payload_hash FROM fin_ex_wb_task_event_t WHERE task_id=? AND task_version=1",
                        String.class, task)).isEqualTo(expectedHash);
                var replay = create.create(request.deepCopy().put("tenantId", "enterprise-east"));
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
            missing.remove("tenantId");
            missing.withObject("/creator").put("id", "unregistered");
            assertThatThrownBy(() -> create.create(missing)).isInstanceOfSatisfying(WorkbenchTaskFault.class, e -> {
                assertThat(e.status()).isEqualTo(400);
                assertThat(e.getMessage()).isEqualTo("INVALID_TENANT_ID");
            });
            var legacy = f.request("01");
            legacy.remove("tenantId");
            assertThat(create.create(legacy).created()).isFalse();
            register(f, "enterprise-east", "finance", "1");
            assertThatThrownBy(() -> create.create(legacy)).isInstanceOfSatisfying(WorkbenchTaskFault.class, e -> {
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

    @Test
    void explicitTenantsCreateUnregisteredTasksForTheSameAppAndProcessCallbacksByTaskId() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            var create = f.app.getBean(WorkbenchTaskCreation.class);
            var queries = f.app.getBean(WorkbenchTaskQueries.class);
            var ingress = f.app.getBean(WorkbenchTaskIngress.class);
            var east = unregisteredRequest(f, "east");
            var west = east.deepCopy().put("tenantId", "west");
            west.putObject("extensions");
            var eastAck = create.create(east);
            var westAck = create.create(west);
            String eastId = eastAck.response().required("taskId").asText();
            String westId = westAck.response().required("taskId").asText();
            assertThat(eastAck.created()).isTrue();
            assertThat(westAck.created()).isTrue();
            assertThat(westId).isNotEqualTo(eastId);
            assertThat(create.create(east).response()).isEqualTo(eastAck.response());
            assertThat(create.create(west).response()).isEqualTo(westAck.response());
            assertThat(f.jdbc.queryForObject("SELECT count(*) FROM fin_ex_wb_task_t WHERE app_id='unregistered' AND schema_version IS NULL",
                    Integer.class)).isEqualTo(2);
            assertThat(f.jdbc.queryForObject("SELECT count(*) FROM fin_ex_wb_task_schema_t WHERE app_id='unregistered'", Integer.class)).isZero();
            var eastOwner = new UserContext("east", "u-lin", "Lin");
            var westOwner = new UserContext("west", "u-lin", "Lin");
            for (String batch : List.of("02", "03", "04")) {
                assertThat(ingress.sync(eastId, f.request(batch))).isEqualTo(f.expected(batch));
            }
            assertThat(queries.detail(eastOwner, eastId, null).required("status").asText()).isEqualTo("RUNNING");
            assertThat(queries.detail(westOwner, westId, null).required("status").asText()).isEqualTo("PENDING");
            assertThatThrownBy(() -> queries.detail(westOwner, eastId, null)).hasMessage("TASK_RESOURCE_NOT_FOUND");
            assertThatThrownBy(() -> ingress.sync(westId, f.request("02").put("tenantId", "east")))
                    .isInstanceOfSatisfying(WorkbenchTaskFault.class, e -> assertThat(e.status()).isEqualTo(400));
        }
    }

    @Test
    void relaxedChatStoresUnindexedExtensionsUntilTheTenantPublishesItsOwnDictionary() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            var create = f.app.getBean(WorkbenchTaskCreation.class);
            var ingress = f.app.getBean(WorkbenchTaskIngress.class);
            var queries = f.app.getBean(WorkbenchTaskQueries.class);
            var owner = new UserContext("east", "u-lin", "Lin");
            register(f, "west", "unregistered", "9");
            f.jdbc.update("INSERT INTO fin_ex_chat_session_t VALUES ('session_vat','east','u-lin','ACTIVE')");
            var request = unregisteredRequest(f, "east").put("channel", "CHAT").put("sessionId", "session_vat");
            request.remove(List.of("owner", "creator"));
            var original = request.putObject("extensions").put("company_code", "0021")
                    .put("tax_period", "2027-03").put("tax_scenario", "VAT");
            assertThatThrownBy(() -> create.create(request)).hasMessage("INVALID_SCHEMA_REQUIRED");

            f.app.getBean(WorkbenchProperties.class).setRelaxedWorkflowValidation(true);
            var ack = create.create(request);
            String task = ack.response().required("taskId").asText();
            assertThat(create.create(request).created()).isFalse();
            assertThat(queries.detail(owner, task, null).required("extensions")).isEqualTo(original);
            var update = f.request("03").put("eventId", "change-period");
            var data = update.putArray("changes").addObject().put("type", "task.updated").putObject("data");
            var fields = data.putObject("extensions").put("tax_period", "2027-04");
            assertThat(ingress.sync(task, update).required("taskVersion").asText()).isEqualTo("2");
            assertThat(queries.detail(owner, task, null).required("extensions")).isEqualTo(fields);
            assertThat(f.jdbc.queryForObject("SELECT schema_version FROM fin_ex_wb_task_t WHERE task_id=?", String.class, task)).isNull();
            assertThat(f.jdbc.queryForObject("SELECT count(*) FROM fin_ex_wb_task_ext_value_t WHERE task_id=?", Integer.class, task)).isZero();

            register(f, "east", "unregistered", "1");
            update.put("eventId", "bind-dictionary").put("expectedTaskVersion", "2");
            assertThatThrownBy(() -> ingress.sync(task, update)).hasMessage("INVALID_UNREGISTERED_FIELD");
            fields.removeAll().put("currency", 123);
            assertThatThrownBy(() -> ingress.sync(task, update)).hasMessage("INVALID_extensionText");
            fields.put("currency", "CNY");
            assertThat(ingress.sync(task, update).required("taskVersion").asText()).isEqualTo("3");
            assertThat(f.jdbc.queryForMap("SELECT schema_version, text_value FROM fin_ex_wb_task_ext_value_t WHERE task_id=?", task))
                    .containsEntry("schema_version", "1").containsEntry("text_value", "CNY");
        }
    }

    @Test
    void nonemptyExtensionsBindTheFirstRegisteredSchemaAtomicallyAndKeepThatVersion() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            var create = f.app.getBean(WorkbenchTaskCreation.class);
            var ingress = f.app.getBean(WorkbenchTaskIngress.class);
            var request = unregisteredRequest(f, "east");
            var withFields = request.deepCopy();
            withFields.putObject("extensions").put("currency", "USD");
            assertThatThrownBy(() -> create.create(withFields)).hasMessage("INVALID_SCHEMA_REQUIRED");
            String task = create.create(request).response().required("taskId").asText();
            var update = f.request("03");
            update.put("eventId", "currency-set");
            var data = update.putArray("changes").addObject().put("type", "task.updated").putObject("data");
            var values = data.putObject("extensions");
            assertThat(ingress.sync(task, update).required("taskVersion").asText()).isEqualTo("2");

            update.put("expectedTaskVersion", "2").put("eventId", "first-indexed-value");
            values.put("currency", "USD");
            register(f, "west", "unregistered", "9");
            assertThatThrownBy(() -> ingress.sync(task, update)).hasMessage("INVALID_SCHEMA_REQUIRED");
            register(f, "east", "unregistered", "1");
            values.put("unknown", "USD");
            assertThatThrownBy(() -> ingress.sync(task, update)).hasMessage("INVALID_UNREGISTERED_FIELD");
            assertThat(f.jdbc.queryForObject("SELECT schema_version FROM fin_ex_wb_task_t WHERE task_id=?", String.class, task)).isNull();
            assertThat(f.jdbc.queryForObject("SELECT count(*) FROM fin_ex_wb_task_ext_value_t WHERE task_id=?", Integer.class, task)).isZero();
            values.remove("unknown");
            assertThat(ingress.sync(task, update).required("taskVersion").asText()).isEqualTo("3");
            register(f, "east", "unregistered", "2");
            update.put("expectedTaskVersion", "3").put("eventId", "replace-currency");
            values.put("currency", "EUR");
            var ack = ingress.sync(task, update);
            assertThat(ingress.sync(task, update)).isEqualTo(ack);
            assertThat(f.jdbc.queryForObject("SELECT schema_version FROM fin_ex_wb_task_t WHERE task_id=?", String.class, task)).isEqualTo("1");
            assertThat(f.jdbc.queryForMap("SELECT tenant_id, schema_version, text_value FROM fin_ex_wb_task_ext_value_t WHERE task_id=?", task))
                    .containsEntry("tenant_id", "east").containsEntry("schema_version", "1").containsEntry("text_value", "EUR");
        }
    }

    private static ObjectNode unregisteredRequest(WorkbenchMonthlyCloseFixture f, String tenant) {
        var request = f.request("01").put("tenantId", tenant).put("appId", "unregistered");
        request.withObject("/creator").put("id", "unregistered");
        request.remove("extensions");
        return request;
    }

    private static void register(WorkbenchMonthlyCloseFixture f, String tenant, String app, String version) {
        var schema = f.request("00");
        f.jdbc.update("INSERT INTO fin_ex_wb_task_schema_t VALUES (?,?,?,?,?,now(),now())", tenant, app, version,
                schema.required("definition").toString(), schema.required("semanticDocRef").asText());
    }
}
