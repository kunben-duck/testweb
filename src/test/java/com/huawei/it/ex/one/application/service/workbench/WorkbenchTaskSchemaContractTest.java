/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.postgresql.core.Parser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Types;

class WorkbenchTaskSchemaContractTest {
    private static final Path DB = Path.of("src/main/resources/db");
    private static final Path INIT = DB.resolve("init-20260718.sql");
    private static final Path WORKBENCH_DB = DB.resolve("workbench");
    private static final Path INSTALL = WORKBENCH_DB.resolve("init-workbench.sql");
    private static final Path DESIGN = Path.of("docs/architecture/workbench/workbench-task-redesign.md");
    private static final String WB = "fin_ex_wb_task";
    private static final Set<String> CALENDAR_TABLES =
            Set.of("fin_ex_wb_calendar_t", "fin_ex_wb_activity_t", "fin_ex_wb_calendar_reg_t");
    private static final Pattern TABLE = Pattern.compile("(?ims)^CREATE TABLE IF NOT EXISTS (\\w+)\\s*\\((.*?)\\n\\);");
    private static final Pattern COLUMN = Pattern.compile("(?m)^    ([a-z][a-z0-9_]*) ([^\\n,]+),?$");
    private static final Pattern DESIGN_ROW = Pattern.compile(
            "(?m)^\\| `(\\w+)` \\| ([A-Z0-9()]+)(?:（结构化 JSON）)? \\| (否|是) \\| (\\S+) \\|");
    private static final Pattern INSERT = Pattern.compile("insert into (\\w+)\\s*\\(([^)]+)\\)\\s*values\\s*\\(([^)]+)\\)(.*)");
    private static final Pattern WB_NAME = Pattern.compile("\\bfin_ex_(?:wb_|task_)\\w+");
    private static final Pattern LEGACY_COLUMN = Pattern.compile("\\b(?:owner_user_id|caller_id|create_hash|create_ack_json|"
            + "snapshot_json|scope_key|source_app_id|category_key|l[123]_(?:key|name)|part_json|action_type)\\b");

    @Test
    void shanghaiMinutesRoundTripAcrossUtcMidnightInTaskAndStepViews() {
        String start = "2026-11-30T00:00";
        String end = "2026-11-30T23:59";
        Instant first = WorkbenchTaskPlanTime.instant(TextNode.valueOf(start));
        Instant last = WorkbenchTaskPlanTime.instant(TextNode.valueOf(end));
        assertThat(first).isEqualTo(Instant.parse("2026-11-29T16:00:00Z"));
        assertThat(last).isEqualTo(Instant.parse("2026-11-30T15:59:00Z"));
        var json = new WorkbenchTaskJson(new ObjectMapper());
        var view = new WorkbenchQueryView(json, last.plusSeconds(30));
        Map<String, Object> row = Map.of("creation_date", first, "plan_start_at", java.sql.Timestamp.from(first),
                "plan_end_at", java.sql.Timestamp.from(last), "sort_order", 1);
        for (var item : List.of(view.detail(row), view.step(row))) {
            assertThat(item.path("plannedStart").textValue()).isEqualTo(start);
            assertThat(item.path("plannedEnd").textValue()).isEqualTo(end);
            assertThat(item.path("remainingSeconds").asLong()).isEqualTo(-30);
        }
        for (String invalid : List.of("2026-11-30", "2026-11-30T00", start + ":00", start + "+08:00", "2026-02-30T00:00")) {
            assertThatThrownBy(() -> WorkbenchTaskPlanTime.instant(TextNode.valueOf(invalid))).isInstanceOf(WorkbenchTaskFault.class);
        }
        assertThatThrownBy(() -> WorkbenchTaskPlanTime.instant(json.object().put("value", start).put("zone", "Asia/Shanghai")))
                .isInstanceOf(WorkbenchTaskFault.class);
    }

    @Test
    void onlyTheWorkbenchInstallerDefinesWorkbenchObjectsAndBothInstallersPutCommentsLast() throws Exception {
        String init = Files.readString(INIT);
        String install = Files.readString(INSTALL);
        List<String> standalone = statements(install);
        assertThat(standalone.getFirst()).isEqualTo("BEGIN");
        assertThat(standalone.getLast()).isEqualTo("COMMIT");
        var objects = standalone.subList(1, standalone.size() - 1);
        String wbObject = "(?:fin_ex_wb_task\\w*|" + String.join("|", CALENDAR_TABLES) + ")\\b";
        assertThat(objects).allMatch(s -> s.matches("(?s)(?:CREATE TABLE IF NOT EXISTS |"
                + "CREATE (?:UNIQUE )?INDEX IF NOT EXISTS \\w+ ON |COMMENT ON (?:TABLE|COLUMN) )" + wbObject + ".*"));
        var identifiers = Pattern.compile("\\b(?:CONSTRAINT|INDEX IF NOT EXISTS) (\\w+)").matcher(install)
                .results().map(m -> m.group(1)).toList();
        assertThat(identifiers).doesNotHaveDuplicates().allSatisfy(id ->
                assertThat(id).matches("[a-z][a-z0-9_]*").hasSizeLessThanOrEqualTo(30));
        var fresh = statements(init);
        assertThat(fresh).noneMatch(s -> WB_NAME.matcher(s).find());
        assertThat(fresh.stream().dropWhile(s -> !s.startsWith("COMMENT ON "))).allMatch(s -> s.startsWith("COMMENT ON "));
        assertThat(objects.stream().dropWhile(s -> !s.startsWith("COMMENT ON "))).allMatch(s -> s.startsWith("COMMENT ON "));
    }

    @Test
    void groupSummaryUpgradeOnlyAddsANullableColumnAndItsInstallComment() throws Exception {
        String column = "fin_ex_wb_task_group_t.summary";
        String comment = statements(Files.readString(INSTALL)).stream()
                .filter(sql -> sql.startsWith("COMMENT ON COLUMN " + column + " IS ")).findFirst().orElseThrow();
        var upgrade = WORKBENCH_DB.resolve("incremental-20261225-workbench-group-summary.sql");
        assertThat(statements(Files.readString(upgrade))).containsExactly("BEGIN",
                "ALTER TABLE fin_ex_wb_task_group_t ADD COLUMN IF NOT EXISTS summary TEXT", comment, "COMMIT");
    }

    @Test
    void stepExecutionDetailsUpgradeOnlyAddsTheNullableColumnAndItsInstallComment() throws Exception {
        String column = "fin_ex_wb_task_step_t.execution_details_json";
        String comment = statements(Files.readString(INSTALL)).stream()
                .filter(sql -> sql.startsWith("COMMENT ON COLUMN " + column + " IS ")).findFirst().orElseThrow();
        assertThat(statements(Files.readString(WORKBENCH_DB.resolve("incremental-20261203-workbench-step-execution-details.sql"))))
                .containsExactly("BEGIN", "ALTER TABLE fin_ex_wb_task_step_t ADD COLUMN execution_details_json TEXT",
                        comment, "COMMIT");
    }

    @Test
    void cardResultDataUpgradeOnlyAddsANullableColumnAndItsComment() throws Exception {
        String column = "fin_ex_wb_task_human_card_t.result_data_json";
        String comment = statements(Files.readString(INSTALL)).stream()
                .filter(sql -> sql.startsWith("COMMENT ON COLUMN " + column + " IS ")).findFirst().orElseThrow();
        var upgrade = WORKBENCH_DB.resolve("incremental-20261209-workbench-card-result-data.sql");
        assertThat(statements(Files.readString(upgrade))).containsExactly("BEGIN",
                "ALTER TABLE fin_ex_wb_task_human_card_t ADD COLUMN IF NOT EXISTS result_data_json TEXT", comment, "COMMIT");
    }

    @Test
    void stepResultUrlUpgradeOnlyAddsANullableColumn() throws Exception {
        String column = "fin_ex_wb_task_step_t.result_url";
        String comment = statements(Files.readString(INSTALL)).stream()
                .filter(sql -> sql.startsWith("COMMENT ON COLUMN " + column + " IS ")).findFirst().orElseThrow();
        assertThat(statements(Files.readString(WORKBENCH_DB.resolve("incremental-20261207-workbench-step-result-url.sql"))))
                .containsExactly("BEGIN", "ALTER TABLE fin_ex_wb_task_step_t ADD COLUMN IF NOT EXISTS result_url TEXT",
                        comment, "COMMIT");
    }

    @Test
    @EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
    void resultUrlUpgradePreservesExistingStepsAndCanBeReapplied() throws Exception {
        String upgrade = Files.readString(WORKBENCH_DB.resolve("incremental-20261207-workbench-step-result-url.sql"));
        try (var db = new WorkbenchMonthlyClosePostgresFixture();
                var connection = db.dataSource.getConnection(); var sql = connection.createStatement()) {
            sql.execute("CREATE TEMPORARY TABLE fin_ex_wb_task_step_t (step_id VARCHAR(128) PRIMARY KEY)");
            sql.execute("INSERT INTO fin_ex_wb_task_step_t VALUES ('old'),('linked')");
            sql.execute(upgrade);
            sql.execute("UPDATE fin_ex_wb_task_step_t SET result_url='https://example.org/report' WHERE step_id='linked'");
            sql.execute(upgrade);
            try (var rows = sql.executeQuery("SELECT step_id,result_url FROM fin_ex_wb_task_step_t ORDER BY step_id")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("linked");
                assertThat(rows.getString(2)).isEqualTo("https://example.org/report");
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("old");
                assertThat(rows.getString(2)).isNull();
                assertThat(rows.next()).isFalse();
            }
        }
    }

    @Test
    void groupAnswerUpgradeMatchesFreshInstall() throws Exception {
        String table = name("group_msg");
        var upgrade = statements(Files.readString(WORKBENCH_DB.resolve("incremental-20261225-workbench-group-message.sql")));
        var installed = statements(Files.readString(INSTALL)).stream().filter(sql -> sql.contains(table)).toList();
        assertThat(installed).hasSize(12);
        assertThat(upgrade.getFirst()).isEqualTo("BEGIN");
        assertThat(upgrade.getLast()).isEqualTo("COMMIT");
        assertThat(upgrade.subList(1, upgrade.size() - 1)).containsExactlyElementsOf(installed);
    }

    @Test
    void everyColumnMatchesThePhysicalDictionaryIncludingAuditNullabilityAndDefaults() throws IOException {
        var expected = dictionary();
        var tables = definitions(Files.readString(INSTALL));
        // The calendar contract covers its own physical dictionary and migration.
        assertThat(tables.keySet()).containsAll(CALENDAR_TABLES);
        tables.keySet().removeAll(CALENDAR_TABLES);
        assertThat(tables.keySet()).hasSize(15).containsExactlyInAnyOrderElementsOf(expected.keySet());
        assertThat(expected.get(WB + "_t")).hasSize(39);
        assertThat(expected.get(WB + "_group_t")).hasSize(8).containsEntry("summary", "TEXT");
        assertThat(expected.get(WB + "_step_t")).hasSize(22)
                .containsEntry("execution_details_json", "TEXT").containsEntry("result_url", "TEXT");
        assertThat(expected.get(WB + "_event_t")).hasSize(9);
        String sql = Files.readString(INSTALL);
        for (var table : tables.entrySet()) {
            String name = table.getKey();
            assertThat(name).matches("fin_ex_wb_task(?:_[a-z_]+)?_t").hasSizeLessThanOrEqualTo(30);
            var columns = new LinkedHashMap<String, String>();
            COLUMN.matcher(table.getValue()).results().forEach(m ->
                    assertThat(columns.put(m.group(1), m.group(2))).as(name + "." + m.group(1)).isNull());
            assertThat(columns).as(name).containsExactlyEntriesOf(expected.get(name));
            assertThat(columns).containsEntry("creation_date", "TIMESTAMPTZ NOT NULL")
                    .containsEntry("last_update_date", "TIMESTAMPTZ NOT NULL");
            assertThat(sql).contains("COMMENT ON TABLE " + name + " IS '");
            columns.keySet().forEach(col -> assertThat(sql).contains("COMMENT ON COLUMN " + name + "." + col + " IS '"));
        }
    }

    @Test
    void keysAndLookupIndexesKeepTheDocumentedColumnOrderAndScope() throws IOException {
        String sql = Files.readString(INSTALL);
        var t = definitions(sql);
        keys(t, "", "PRIMARY KEY (task_id)", "UNIQUE (tenant_id, app_id, create_request_id)");
        keys(t, "member", "PRIMARY KEY (task_id, user_id)", parent("task_id, tenant_id", ""));
        keys(t, "group", "PRIMARY KEY (task_id, group_id)", parent("task_id", ""));
        keys(t, "step", "PRIMARY KEY (task_id, step_id)", parent("task_id", ""), parent("task_id, group_id", "group"));
        keys(t, "session", "PRIMARY KEY (session_id)", "UNIQUE (task_id, user_id, open_request_id)",
                parent("task_id, tenant_id", ""), "FOREIGN KEY (session_id) REFERENCES fin_ex_chat_session_t (id)");
        keys(t, "event", "PRIMARY KEY (task_id, task_version)", "UNIQUE (task_id, source_event_id)",
                "UNIQUE (task_id, feed_seq)", parent("task_id", ""));
        keys(t, "card_msg", "PRIMARY KEY (task_id, step_id, wait_event_id, card_id, session_id)",
                "REFERENCES fin_ex_wb_task_human_card_t (task_id, step_id, wait_event_id, card_id)");
        keys(t, "group_msg", "PRIMARY KEY (task_id, group_id, session_id)", parent("task_id, group_id", "group"));
        keys(t, "operation", "PRIMARY KEY (task_id, operation_id)", parent("task_id", ""), parent("task_id, step_id", "step"));
        keys(t, "op_part", "PRIMARY KEY (task_id, operation_id, part_order)", parent("task_id, operation_id", "operation"));
        keys(t, "output_frame", "PRIMARY KEY (task_id, operation_id, first_frame_no)", parent("task_id, operation_id", "operation"));
        keys(t, "audit", "PRIMARY KEY (audit_id)", parent("task_id", ""));
        keys(t, "schema", "PRIMARY KEY (tenant_id, app_id, schema_version)");
        keys(t, "ext_value", "PRIMARY KEY (task_id, field_key)", parent("task_id, tenant_id, app_id, schema_version", ""),
                parent("tenant_id, app_id, schema_version", "schema"));
        var oneTypedValue = List.of("text_value", "number_value", "time_value", "bool_value").stream()
                .map(col -> "CASE WHEN " + col + " IS NULL THEN 0 ELSE 1 END").toList();
        assertThat(t.get(name("ext_value")).replaceAll("\\s+", " "))
                .contains("CHECK ((" + String.join(" + ", oneTypedValue) + ") = 1)");
        assertThat(sql).doesNotContain("ON DELETE CASCADE");
        indexes(sql, "", "tenant_id, owner_id, status, creation_date, task_id", "tenant_id, app_id, creation_date, task_id");
        indexes(sql, "member", "tenant_id, user_id, task_id");
        indexes(sql, "group", "task_id, sort_order, group_id");
        indexes(sql, "step", "task_id, group_id, sort_order, step_id", "task_id, status");
        indexes(sql, "session", "task_id, user_id, creation_date");
        indexes(sql, "operation", "task_id, step_id, started_at, operation_id");
        indexes(sql, "output_frame", "task_id, step_id, last_output_seq", "task_id, last_feed_seq", "expires_at");
        indexes(sql, "audit", "task_id, creation_date, audit_id");
        for (String type : List.of("text", "number", "time", "bool")) {
            indexes(sql, "ext_value", "tenant_id, app_id, field_key, " + type + "_value, task_id");
        }
        assertThat(sql.replaceAll("\\s+", " ")).containsPattern("CREATE UNIQUE INDEX IF NOT EXISTS \\w+ ON "
                + "fin_ex_wb_task_audit_t \\(task_id, actor_id, source_id\\) WHERE actor_type = 'USER' "
                + "AND object_type = 'TASK' AND outcome = 'REQUESTED';");
    }

    @Test
    void workbenchMapperStatementsWriteDocumentedColumnsAndBindServerAuditTimes() throws IOException {
        var dictionary = dictionary();
        var used = new LinkedHashSet<String>();
        var written = new LinkedHashMap<String, Set<String>>();
        var violations = new LinkedHashSet<String>();
        for (var entry : mapperSql().entrySet()) {
            for (String rendered : entry.getValue()) {
                String sql = rendered.toLowerCase(Locale.ROOT);
                WB_NAME.matcher(sql).results().map(MatchResult::group).forEach(used::add);
                LEGACY_COLUMN.matcher(sql).results().forEach(m -> violations.add(entry.getKey() + ": obsolete " + m.group()));
                if (sql.startsWith("insert into " + WB)) {
                    checkInsert(entry.getKey(), sql, dictionary, written, violations);
                } else if (sql.startsWith("update " + WB)) {
                    String table = sql.split(" ", 3)[1];
                    checkUpdate(entry.getKey(), sql.split(" set ", 2)[1].split(" where ", 2)[0],
                            written.computeIfAbsent(table, k -> new LinkedHashSet<>()), violations);
                }
                if (sql.startsWith("delete from " + name("output_frame"))) {
                    violations.add(entry.getKey() + ": expiry must clear events_json, not delete the receipt");
                }
            }
        }
        assertThat(used).containsExactlyInAnyOrderElementsOf(dictionary.keySet());
        var writable = new LinkedHashSet<>(dictionary.keySet());
        writable.remove(name("schema")); // Dictionary publication may be provisioned outside ChatService.
        for (String table : writable) {
            assertThat(written.get(table)).as("INSERT/UPDATE coverage for %s", table)
                    .containsExactlyInAnyOrderElementsOf(dictionary.get(table).keySet());
        }
        assertThat(violations).as("Workbench mapper/physical schema mismatches").isEmpty();
    }

    // Dedicated, disposable openGauss DB only. Never use the application's datasource or commit a fixture.
    @Test
    @EnabledIfEnvironmentVariable(named = "WORKBENCH_TEST_OPENGAUSS_URL", matches = ".+")
    void openGaussPlansRenderedMapperSqlAgainstAnActualFreshInstall() throws Exception {
        String schema = "wb_test_" + UUID.randomUUID().toString().replace("-", "");
        try (var db = DriverManager.getConnection(System.getenv("WORKBENCH_TEST_OPENGAUSS_URL"),
                System.getenv("WORKBENCH_TEST_OPENGAUSS_USER"), System.getenv("WORKBENCH_TEST_OPENGAUSS_PASSWORD"))) {
            db.setAutoCommit(false);
            try (var setup = db.createStatement()) {
                try (var rs = setup.executeQuery("SELECT version()")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(1)).containsIgnoringCase("openGauss");
                }
                setup.execute("CREATE SCHEMA " + schema);
                setup.execute("SET LOCAL search_path TO " + schema);
                var install = new ArrayList<>(statements(Files.readString(INIT)));
                var workbench = statements(Files.readString(INSTALL));
                // The test owns the transaction, so omit the standalone installer's BEGIN and COMMIT.
                install.addAll(workbench.subList(1, workbench.size() - 1));
                for (String ddl : install) {
                    assertThat(List.of("CREATE TABLE IF NOT EXISTS ", "CREATE SEQUENCE IF NOT EXISTS ",
                            "CREATE INDEX IF NOT EXISTS ", "CREATE UNIQUE INDEX IF NOT EXISTS ", "COMMENT ON "))
                            .as("Installation DDL only: %s", ddl).anyMatch(ddl::startsWith);
                    setup.execute(ddl);
                }
                for (var entry : mapperSql().entrySet()) {
                    for (String sql : entry.getValue()) {
                        // EXPLAIN without ANALYZE resolves tables, columns and operators but never runs the write.
                        try (var plan = db.prepareStatement("EXPLAIN " + sql)) {
                            int parameters = plan.getParameterMetaData().getParameterCount();
                            for (int i = 1; i <= parameters; i++) {
                                plan.setNull(i, Types.NULL);
                            }
                            plan.execute();
                        } catch (SQLException ex) {
                            throw new AssertionError(entry.getKey() + ": " + sql, ex);
                        }
                    }
                }
            } finally {
                db.rollback();
            }
        }
    }

    private static void checkInsert(String id, String sql, Map<String, Map<String, String>> dictionary,
                                    Map<String, Set<String>> written, Set<String> violations) {
        var m = INSERT.matcher(sql);
        if (!m.matches() || !dictionary.containsKey(m.group(1))) {
            violations.add(id + ": expected an explicit INSERT into a documented table");
            return;
        }
        var fields = written.computeIfAbsent(m.group(1), k -> new LinkedHashSet<>());
        var table = dictionary.get(m.group(1));
        var cols = Arrays.stream(m.group(2).split(",")).map(String::trim).toList();
        fields.addAll(cols);
        var values = Arrays.stream(m.group(3).split(",")).map(String::trim).toList();
        if (cols.size() != values.size() || new LinkedHashSet<>(cols).size() != cols.size()) {
            violations.add(id + ": columns and VALUES do not correspond one-to-one");
            return;
        }
        cols.stream().filter(col -> !table.containsKey(col)).forEach(col -> violations.add(id + ": unknown " + col));
        table.forEach((col, spec) -> {
            if (spec.endsWith("NOT NULL") && !cols.contains(col)) {
                violations.add(id + ": missing required " + col);
            }
        });
        for (String audit : List.of("creation_date", "last_update_date")) {
            if (cols.contains(audit) && !"?".equals(values.get(cols.indexOf(audit)))) {
                violations.add(id + ": bind a service-sampled " + audit);
            }
        }
        String conflict = m.group(4).trim();
        if (conflict.contains(" update ") && !conflict.endsWith("update nothing")) {
            checkUpdate(id, conflict.substring(conflict.indexOf(" update ") + 8), fields, violations);
        }
    }

    private static void checkUpdate(String id, String assignments, Set<String> fields, Set<String> violations) {
        Pattern.compile("(?:^|,)\\s*(\\w+)\\s*=").matcher(assignments).results().forEach(m -> fields.add(m.group(1)));
        if (Pattern.compile("\\bcreation_date\\s*=").matcher(assignments).find()
                || !Pattern.compile("\\blast_update_date\\s*=\\s*(?:\\?|excluded\\.last_update_date)(?:\\s|,|$)")
                        .matcher(assignments).find()) {
            violations.add(id + ": retain creation_date and bind last_update_date on effective updates");
        }
    }

    private static Map<String, Set<String>> mapperSql() throws IOException {
        var config = new Configuration();
        try (var files = Files.walk(Path.of("src/main/resources/mapper"))) {
            for (var file : files.filter(p -> p.getFileName().toString().matches("Workbench.*\\.opengauss\\.xml")).toList()) {
                if (file.getFileName().toString().equals("WorkbenchCalendarMapper.opengauss.xml")) continue;
                try (var stream = Files.newInputStream(file)) {
                    new XMLMapperBuilder(stream, config, file.toString(), config.getSqlFragments()).parse();
                }
            }
        }
        var sql = new LinkedHashMap<String, Set<String>>();
        for (String id : config.getMappedStatementNames().stream().filter(s -> s.contains(".")).sorted().toList()) {
            var queries = new LinkedHashSet<String>();
            for (var params : parameterSets()) {
                String statement = config.getMappedStatement(id).getBoundSql(params).getSql();
                queries.add(statement.strip().replaceAll("\\s+", " "));
            }
            sql.put(id, queries);
        }
        return sql;
    }

    private static List<Map<String, Object>> parameterSets() {
        Map<String, Object> base = Map.of("ids", List.of("id"), "operations", List.of("op"), "conditions", List.of(),
                "targets", List.of(Map.of("group_id", "g1", "session_id", "s1")));
        var sets = new ArrayList<>(List.of(base));
        var group = new HashMap<>(base);
        group.put("group_id", "g1");
        sets.add(group);
        for (String type : List.of("TEXT", "NUMBER", "TIME", "BOOLEAN")) {
            var p = new HashMap<>(base);
            for (String key : List.of("sortKey", "afterId", "afterValue", "app", "status", "schemaVersion",
                    "cursor", "stepId", "step_id", "schema_version")) {
                p.put(key, "value");
            }
            p.put("sortType", type);
            p.put("relation", type.equals("TEXT") ? "OWNER" : "PARTICIPANT");
            p.put("conditions", List.of(Map.of("key", "field", "type", type, "search", false, "value", "value")));
            for (String flag : List.of("desc", "finished", "exclusive")) {
                p.put(flag, true);
            }
            sets.add(p);
        }
        return sets;
    }

    private static List<String> statements(String sql) throws SQLException {
        var queries = Parser.parseJdbcSql(sql, true, false, true, false, false);
        return queries.stream().map(q -> q.nativeSql.replaceAll("(?m)^--.*$", "").strip())
                .filter(s -> !s.isEmpty()).toList();
    }

    private static String name(String suffix) {
        return WB + (suffix.isEmpty() ? "" : "_" + suffix) + "_t";
    }

    private static String parent(String columns, String suffix) {
        return "FOREIGN KEY (" + columns + ") REFERENCES " + name(suffix) + " (" + columns + ")";
    }

    private static void keys(Map<String, String> definitions, String suffix, String... constraints) {
        assertThat(definitions.get(name(suffix))).as(name(suffix)).contains(constraints);
    }

    private static void indexes(String sql, String suffix, String... columnLists) {
        for (String columns : columnLists) {
            assertThat(sql).containsPattern("CREATE INDEX IF NOT EXISTS \\w+ ON " + Pattern.quote(name(suffix) + " (" + columns + ");"));
        }
    }

    private static Map<String, String> definitions(String ddl) {
        var map = new LinkedHashMap<String, String>();
        TABLE.matcher(ddl).results().forEach(m -> assertThat(map.put(m.group(1), m.group(2))).as(m.group(1)).isNull());
        return map;
    }

    private static Map<String, Map<String, String>> dictionary() throws IOException {
        var map = new LinkedHashMap<String, Map<String, String>>();
        Map<String, String> columns = null;
        for (String line : Files.readAllLines(DESIGN)) {
            if (line.startsWith("## 6.")) {
                break;
            }
            if (line.startsWith("### 5.")) {
                columns = new LinkedHashMap<>();
                assertThat(map.put(line.split(" ")[2], columns)).isNull();
            }
            var m = DESIGN_ROW.matcher(line);
            if (columns != null && m.find()) {
                String spec = m.group(2) + ("否".equals(m.group(3)) ? " NOT NULL" : "");
                spec += switch (m.group(4)) {
                    case "必供", "NULL" -> "";
                    case "[]", "{}" -> " DEFAULT '" + m.group(4) + "'";
                    default -> " DEFAULT " + m.group(4);
                };
                assertThat(columns.put(m.group(1), spec)).as(m.group(1)).isNull();
            }
        }
        return map;
    }
}
