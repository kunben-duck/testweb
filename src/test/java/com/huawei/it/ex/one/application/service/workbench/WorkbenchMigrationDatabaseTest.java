/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import java.sql.SQLException;
import java.sql.Statement;

@EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
class WorkbenchMigrationDatabaseTest {
    @Test
    void currentMigrationChainBuildsTheSameSchemaAsTheStandaloneInstaller() throws Exception {
        var dir = Path.of("src/main/resources/db/workbench");
        try (var db = new WorkbenchMonthlyClosePostgresFixture(); var connection = db.dataSource.getConnection();
                var sql = connection.createStatement(); var scripts = Files.list(dir)) {
            var installed = schema(sql);
            assertThat(installed).isNotEmpty();
            sql.execute("CREATE SCHEMA upgraded");
            sql.execute("SET search_path TO upgraded");
            sql.execute("CREATE TABLE fin_ex_chat_session_t (LIKE public.fin_ex_chat_session_t INCLUDING ALL)");
            sql.execute("CREATE TABLE fin_ex_chat_run_t (LIKE public.fin_ex_chat_run_t INCLUDING ALL)");
            var upgrades = scripts.filter(path -> path.getFileName().toString().matches("incremental-.*\\.sql")).sorted().toList();
            for (Path upgrade : upgrades) {
                String ddl = WorkbenchMonthlyClosePostgresFixture.postgresMapper(Files.readString(upgrade));
                sql.execute(ddl.replace("NVARCHAR2(", "VARCHAR("));
            }
            assertThat(schema(sql)).as("upgrade chain %s", upgrades).containsExactlyElementsOf(installed);
        }
    }

    @Test
    void optionalSchemaUpgradePreservesExistingIndexedTasksAndAllowsUnregisteredAppsOnReapply() throws Exception {
        String upgrade = WorkbenchMonthlyClosePostgresFixture.resource("db/workbench/incremental-20261207-workbench-optional-schema.sql");
        try (var db = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(db.dataSource)) {
            var create = f.app.getBean(WorkbenchTaskCreation.class);
            f.jdbc.execute("ALTER TABLE fin_ex_wb_task_t ALTER COLUMN schema_version SET NOT NULL");
            String existingTask = create.create(f.request("01")).response().required("taskId").asText();
            f.jdbc.execute(upgrade);
            var newRequest = f.request("01").put("tenantId", "east").put("appId", "unregistered");
            newRequest.withObject("/creator").put("id", "unregistered");
            newRequest.remove("extensions");
            String newTask = create.create(newRequest).response().required("taskId").asText();
            f.jdbc.execute(upgrade);
            assertThat(f.jdbc.queryForObject("SELECT schema_version FROM fin_ex_wb_task_t WHERE task_id=?", String.class, newTask)).isNull();
            assertThat(f.jdbc.queryForMap("""
                    SELECT t.schema_version, e.text_value FROM fin_ex_wb_task_t t JOIN fin_ex_wb_task_ext_value_t e
                    ON e.task_id=t.task_id AND e.schema_version=t.schema_version WHERE t.task_id=?
                    """, existingTask)).containsEntry("schema_version", "1").containsEntry("text_value", "CNY");
        }
    }

    private static List<String> schema(Statement sql) throws SQLException {
        // Column order may differ after ALTER TABLE. Key/index column order and all column properties must agree.
        String catalog = """
                WITH tables AS (
                  SELECT oid,relname FROM pg_class
                  WHERE relnamespace=current_schema()::regnamespace AND relkind='r' AND relname != 'fin_ex_chat_session_t'
                )
                SELECT concat_ws('|', t.relname,'table',obj_description(t.oid,'pg_class')) AS definition FROM tables t
                UNION ALL
                SELECT concat_ws('|', t.relname,'column',a.attname,format_type(a.atttypid,a.atttypmod),a.attnotnull,
                                 pg_get_expr(d.adbin,d.adrelid),col_description(t.oid,a.attnum))
                FROM tables t JOIN pg_attribute a ON a.attrelid=t.oid
                LEFT JOIN pg_attrdef d ON d.adrelid=t.oid AND d.adnum=a.attnum
                WHERE a.attnum>0 AND NOT a.attisdropped
                UNION ALL
                SELECT concat_ws('|',t.relname,'constraint',c.conname,pg_get_constraintdef(c.oid))
                FROM tables t JOIN pg_constraint c ON c.conrelid=t.oid
                UNION ALL
                SELECT concat_ws('|',t.relname,'index',replace(pg_get_indexdef(i.indexrelid),current_schema() || '.',''))
                FROM tables t JOIN pg_index i ON i.indrelid=t.oid
                ORDER BY definition
                """;
        var definitions = new ArrayList<String>();
        try (var rows = sql.executeQuery(catalog)) {
            while (rows.next()) definitions.add(rows.getString(1));
        }
        return definitions;
    }
}
