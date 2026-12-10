/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.integration.conversation.ChatRunRepository;
import com.huawei.it.ex.one.application.service.observation.AgentObservationRecorder;
import com.huawei.it.ex.one.application.service.observation.ObservationTestFixture;
import com.huawei.it.ex.one.domain.observation.TurnTraceSnapshot;

import reactor.core.publisher.SignalType;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.StringJoiner;
import java.util.regex.Pattern;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

class ObservationPersistenceTest {
    static Configuration mapperConfiguration() throws Exception {
        Configuration config = new Configuration();
        String path = "mapper/persistence/ObservationMapper.opengauss.xml";
        try (var input = ObservationMapper.class.getClassLoader().getResourceAsStream(path)) {
            new XMLMapperBuilder(input, config, path, config.getSqlFragments()).parse();
        }
        return config;
    }

    @Test
    void bothUpsertsBindEveryFieldAndKeepIndependentMonotonicMergeGuards() throws Exception {
        Configuration config = mapperConfiguration();
        try (var f = new ObservationTestFixture()) {
            f.start("run-a");
            ObservationTestFixture.await(() -> f.traces.size() == 2);
            var call = f.recorder.begin(f.turns.context("run-a"),
                    new AgentObservationRecorder.Target("RELAY", "DOMAIN_EXPERT", "QUERY", "finance", "relay-real"));
            call.finish(SignalType.ON_COMPLETE);
            ObservationTestFixture.await(() -> f.calls.size() == 2);
            var trace = config.getMappedStatement(ObservationMapper.class.getName() + ".saveTrace")
                    .getBoundSql(f.traces.getLast());
            assertThat(trace.getParameterMappings()).extracting(ParameterMapping::getProperty)
                    .hasSize(23).containsSubsequence("rootUserMessageId", "assistantMessageId", "sourceRunId");
            assertAuditColumnBindings(trace);
            String sql = trace.getSql().replaceAll("\\s+", " ");
            assertThat(sql).contains("root_user_message_id, assistant_message_id, source_run_id",
                    "THEN EXCLUDED.assistant_message_id ELSE fin_ex_turn_trace_t.assistant_message_id END");
            assertThat(sql).contains("EXCLUDED.current_run_ordinal > fin_ex_turn_trace_t.current_run_ordinal",
                    "EXCLUDED.current_run_id = fin_ex_turn_trace_t.current_run_id",
                    "EXCLUDED.state_version > fin_ex_turn_trace_t.state_version",
                    "is_refusal = fin_ex_turn_trace_t.is_refusal OR EXCLUDED.is_refusal",
                    "EXCLUDED.first_business_frame_at < fin_ex_turn_trace_t.first_business_frame_at",
                    "last_update_date = CASE WHEN EXCLUDED.last_update_date > fin_ex_turn_trace_t.last_update_date "
                            + "THEN EXCLUDED.last_update_date ELSE fin_ex_turn_trace_t.last_update_date END");
            var observation = config.getMappedStatement(ObservationMapper.class.getName() + ".saveObservation")
                    .getBoundSql(f.calls.getLast());
            assertThat(observation.getParameterMappings()).hasSize(28);
            assertAuditColumnBindings(observation);
            assertThat(observation.getSql().replaceAll("\\s+", " ")).contains(
                    "fin_ex_agent_observation_t.status = 'STARTED' AND EXCLUDED.status = 'FINISHED'",
                    "THEN EXCLUDED.last_update_date ELSE fin_ex_agent_observation_t.last_update_date END")
                    .doesNotContain("error_code", "error_message", "error_type");
            for (var parameter : observation.getParameterMappings()) {
                assertThat(config.newMetaObject(f.calls.getLast()).hasGetter(parameter.getProperty())).isTrue();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"COMPLETED, true", "COMPLETED, false", "CANCELLED, true", "CANCELLED, false"})
    void retryTerminalWinsRegardlessOfSnapshotDeliveryOrder(String retryStatus, boolean failureFirst) throws Exception {
        var statement = mapperConfiguration().getMappedStatement(ObservationMapper.class.getName() + ".saveTrace");
        try (var db = DriverManager.getConnection("jdbc:h2:mem:;MODE=MySQL");
                var sql = db.createStatement()) {
            String ddl = Files.readString(Path.of("src/main/resources/db/incremental-20261018-turn-observation.sql"));
            sql.execute(tableDefinition(ddl, "fin_ex_turn_trace_t").replace("TIMESTAMPTZ", "TIMESTAMP WITH TIME ZONE"));
            var failed = snapshot("attempt-1", 2, 3, "FAILED", null);
            String answerId = "COMPLETED".equals(retryStatus) ? "final-answer" : null;
            var retry = snapshot("attempt-2", 2, 3, retryStatus, answerId);
            save(db, statement, snapshot("root", 1, 2, "WAITING_USER", null));
            save(db, statement, snapshot("attempt-1", 2, 1, "RUNNING", null));
            save(db, statement, snapshot("no-saved-answer", 2, 3, "COMPLETED", null));
            if (failureFirst) {
                save(db, statement, failed);
            }
            save(db, statement, snapshot("attempt-2", 2, 1, "RUNNING", null));
            try (var row = sql.executeQuery("SELECT current_run_id, status FROM fin_ex_turn_trace_t")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString("current_run_id")).isEqualTo("attempt-1");
                assertThat(row.getString("status")).isEqualTo(failureFirst ? "FAILED" : "RUNNING");
            }
            save(db, statement, retry);
            if (!failureFirst) {
                save(db, statement, failed);
            }
            save(db, statement, snapshot("root", 1, 2, "WAITING_USER", null));
            save(db, statement, snapshot("attempt-1", 2, 1, "RUNNING", null));
            if (answerId != null) {
                save(db, statement, snapshot("another-completion", 2, 3, "COMPLETED", "wrong-answer"));
                save(db, statement, snapshot("late-cancellation", 2, 3, "CANCELLED", null));
            }
            save(db, statement, snapshot("older-run", 1, 3, "COMPLETED", "older-answer"));
            try (var row = sql.executeQuery("SELECT * FROM fin_ex_turn_trace_t")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString("status")).isEqualTo(retryStatus);
                assertThat(row.getString("assistant_message_id")).isEqualTo(answerId);
                assertThat(row.getString("current_run_id")).isEqualTo("attempt-2");
                assertThat(row.getLong("current_run_ordinal")).isEqualTo(2);
                assertThat(row.getInt("state_version")).isEqualTo(3);
                assertThat(row.getString("error_code")).isNull();
                assertThat(row.getTimestamp("finished_at").toInstant()).isEqualTo(retry.finishedAt());
                assertThat(row.getLong("duration_ms")).isEqualTo(retry.durationMs());
                assertThat(row.next()).isFalse();
            }
        }
    }

    private static TurnTraceSnapshot snapshot(String runId, long ordinal, int version, String status, String assistantId) {
        long millis = "attempt-2".equals(runId) ? 4000 : 2000;
        Instant start = Instant.parse("2026-12-06T10:00:00Z");
        return new TurnTraceSnapshot("turn", "tenant", "owner", "session", "root", "question", assistantId,
                null, null, runId, "NEXT", ordinal, version, status, false, start, null, null,
                version == 3 ? start.plusMillis(millis) : null, version == 3 ? millis : null,
                "FAILED".equals(status) ? "SUBMISSION_FAILED" : null, start, start.plusMillis(millis));
    }

    static void save(Connection db, MappedStatement statement, Object snapshot) throws SQLException {
        var bound = statement.getBoundSql(snapshot);
        // Adapt the upsert to H2 using the actual DDL primary key and every original SET expression.
        String[] upsert = bound.getSql().split("ON DUPLICATE KEY UPDATE");
        String table = upsert[0].substring(0, upsert[0].indexOf('(')).trim().split("\\s+")[2];
        var match = new StringJoiner(" AND ");
        try (var keys = db.getMetaData().getPrimaryKeys(null, db.getSchema(), table.toUpperCase(Locale.ROOT))) {
            while (keys.next()) {
                String key = keys.getString("COLUMN_NAME");
                match.add(table + "." + key + " = EXCLUDED." + key);
            }
        }
        String columns = upsert[0].substring(upsert[0].indexOf('(') + 1, upsert[0].indexOf(')')).trim();
        String values = upsert[0].substring(upsert[0].indexOf("VALUES")).trim();
        String sql = "MERGE INTO " + table + " USING (" + values + ") EXCLUDED (" + columns + ") "
                + "ON " + match + " WHEN MATCHED THEN UPDATE SET " + upsert[1]
                + " WHEN NOT MATCHED THEN INSERT (" + columns + ") VALUES (EXCLUDED."
                + columns.replaceAll(",\\s*", ", EXCLUDED.") + ")";
        try (var insert = db.prepareStatement(sql)) {
            statement.getConfiguration().newParameterHandler(statement, snapshot, bound).setParameters(insert);
            insert.executeUpdate();
        }
    }

    @Test
    void bothSchemasKeepMatchingAuditColumnsAndTableNamesWithinThirtyCharacters() throws Exception {
        String init = Files.readString(Path.of("src/main/resources/db/init-20260718.sql"));
        String incremental = Files.readString(Path.of("src/main/resources/db/incremental-20261018-turn-observation.sql"));
        for (String table : List.of("fin_ex_turn_trace_t", "fin_ex_agent_observation_t")) {
            assertThat(table.length()).isLessThanOrEqualTo(30);
            assertThat(tableDefinition(init, table)).isEqualTo(tableDefinition(incremental, table))
                    .contains("creation_date TIMESTAMPTZ NOT NULL", "last_update_date TIMESTAMPTZ NOT NULL",
                            "started_at TIMESTAMPTZ NOT NULL", "first_business_frame_at TIMESTAMPTZ",
                            "finished_at TIMESTAMPTZ")
                    .doesNotContain("created_at", "updated_at");
            for (String schema : List.of(init, incremental)) {
                assertThat(schema).contains("COMMENT ON COLUMN " + table + ".creation_date IS",
                                "COMMENT ON COLUMN " + table + ".last_update_date IS")
                        .doesNotContain("COMMENT ON COLUMN " + table + ".created_at IS",
                                "COMMENT ON COLUMN " + table + ".updated_at IS");
            }
        }
        assertThat(init.lastIndexOf("CREATE TABLE ")).isLessThan(init.indexOf("COMMENT ON "));
        assertThat(init.lastIndexOf("CREATE INDEX ")).isLessThan(init.indexOf("COMMENT ON "));
        assertThat(init.lastIndexOf("CREATE SEQUENCE ")).isLessThan(init.indexOf("COMMENT ON "));
    }

    @Test
    void finalAnswerUpgradeAddsOnlyTheNullableTraceColumn() throws Exception {
        String schema = Files.readString(Path.of("src/main/resources/db/init-20260718.sql"));
        String column = "assistant_message_id NVARCHAR2(64)";
        assertThat(tableDefinition(schema, "fin_ex_turn_trace_t")).contains(column + ",\n");
        assertThat(tableDefinition(schema, "fin_ex_agent_observation_t")).doesNotContain("assistant_message_id");
        String comment = schema.lines().filter(line ->
                line.startsWith("COMMENT ON COLUMN fin_ex_turn_trace_t.assistant_message_id IS ")).findFirst().orElseThrow();
        var upgrade = Files.readAllLines(Path.of("src/main/resources/db/incremental-20261206-turn-trace-assistant-message-id.sql"));
        assertThat(upgrade.stream().filter(line -> !line.isBlank() && !line.startsWith("--")))
                .containsExactly("BEGIN;", "ALTER TABLE fin_ex_turn_trace_t ADD COLUMN " + column + ";", comment, "COMMIT;");
    }

    @Test
    void deployedSchemaUpgradeOnlyRenamesAuditColumnsAndConvertsDeclaredStringsInOneTransaction() throws Exception {
        String schema = Files.readString(Path.of("src/main/resources/db/init-20260718.sql"));
        String migration = Files.readString(Path.of(
                "src/main/resources/db/incremental-20261027-observation-column-standardization.sql"));
        List<String> tables = List.of("fin_ex_turn_trace_t", "fin_ex_agent_observation_t");
        List<String> expected = new ArrayList<>();
        expected.add("START TRANSACTION;");
        for (String table : tables) {
            expected.add("ALTER TABLE " + table + " RENAME COLUMN created_at TO creation_date;");
            expected.add("ALTER TABLE " + table + " RENAME COLUMN updated_at TO last_update_date;");
        }
        Pattern stringColumn = Pattern.compile("(?m)^\\s+(\\w+) (NVARCHAR2\\(\\d+\\))");
        for (int i = 0; i < tables.size(); i++) {
            String table = tables.get(i);
            List<String> alterations = stringColumn.matcher(tableDefinition(schema, table)).results()
                    .filter(match -> !match.group(1).equals("assistant_message_id")) // Added after the 20261027 upgrade.
                    .map(match -> "ALTER COLUMN " + match.group(1) + " TYPE " + match.group(2))
                    .toList();
            assertThat(alterations).hasSize(i == 0 ? 12 : 18);
            expected.add("ALTER TABLE " + table + " " + String.join(", ", alterations) + ";");
        }
        for (String table : tables) {
            List<String> comments = schema.lines().filter(line ->
                    line.startsWith("COMMENT ON COLUMN " + table + ".creation_date IS ")
                            || line.startsWith("COMMENT ON COLUMN " + table + ".last_update_date IS ")).toList();
            assertThat(comments).hasSize(2);
            expected.addAll(comments);
        }
        expected.add("COMMIT;");
        String statements = migration.lines().filter(line -> !line.stripLeading().startsWith("--"))
                .collect(java.util.stream.Collectors.joining(" ")).replaceAll("\\s+", " ").trim();
        assertThat(statements).isEqualTo(String.join(" ", expected));
    }

    private static void assertAuditColumnBindings(BoundSql statement) {
        String sql = statement.getSql().replaceAll("\\s+", " ");
        assertThat(sql).contains(", creation_date, last_update_date ) VALUES (")
                .doesNotContain("created_at", "updated_at");
        assertThat(sql.substring(sql.indexOf("ON DUPLICATE KEY UPDATE"))).doesNotContain("creation_date");
        assertThat(statement.getParameterMappings()).extracting(ParameterMapping::getProperty)
                .endsWith("createdAt", "updatedAt");
    }

    static String tableDefinition(String schema, String table) {
        int start = schema.indexOf("CREATE TABLE IF NOT EXISTS " + table + " (");
        assertThat(start).isGreaterThanOrEqualTo(0);
        int end = schema.indexOf(");", start);
        assertThat(end).isGreaterThan(start);
        return schema.substring(start, end + 2);
    }

    @Test
    void derivedTraceResolvesOnlyTrustedSourceAndOrdinaryTraceAddsNoSourceRead() {
        try (var f = new ObservationTestFixture()) {
            var original = f.start("run-original");
            ObservationTestFixture.await(() -> f.traces.size() == 2);
            var mapper = mock(ObservationMapper.class);
            var runs = mock(ChatRunRepository.class);
            var repository = new MyBatisObservationRepository(mapper, runs);
            repository.saveTrace(f.traces.getLast());
            verifyNoInteractions(runs);
            f.start("run-new");
            f.turns.source("run-new", original.id(), null, "CANDIDATE_SWITCH");
            f.turns.committed(f.turns.decorate(f.run("run-new", "user-1", java.util.Map.of()).completed(3)),
                    null, "msg-new-answer");
            ObservationTestFixture.await(() -> f.traces.size() == 5);
            var derived = f.traces.getLast();
            when(runs.findById(original.id())).thenReturn(Optional.of(original));
            repository.saveTrace(derived);
            var withSource = derived.withSourceTrace(f.turns.context(original.id()).traceId());
            assertThat(withSource.assistantMessageId()).isEqualTo("msg-new-answer");
            verify(mapper).saveTrace(withSource);
            var foreign = mock(com.huawei.it.ex.one.domain.chat.ChatRun.class);
            when(foreign.tenantId()).thenReturn("other-tenant");
            when(runs.findById(original.id())).thenReturn(Optional.of(foreign));
            repository.saveTrace(derived);
            verify(mapper).saveTrace(derived);
        }
    }
}
