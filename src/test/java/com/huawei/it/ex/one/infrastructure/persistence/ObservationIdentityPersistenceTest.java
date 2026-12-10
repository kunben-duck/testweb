/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.huawei.it.ex.one.domain.observation.AgentObservationSnapshot;

import org.apache.ibatis.mapping.MappedStatement;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

class ObservationIdentityPersistenceTest {
    private static final String TABLE = "fin_ex_agent_observation_t";
    private static final String SPAN = "1122334455667788";
    private static final Instant START = Instant.parse("2026-12-11T00:00:00Z");
    private static final Call FIRST = new Call("trace-a", "tenant", "user", "session", "run");
    private Connection db;
    private JdbcTemplate jdbc;
    private MappedStatement mapper;

    private record Call(String trace, String tenant, String user, String session, String run) { }

    @BeforeEach
    void setup() throws Exception {
        mapper = ObservationPersistenceTest.mapperConfiguration().getMappedStatement(ObservationMapper.class.getName()
                + ".saveObservation");
        db = DriverManager.getConnection("jdbc:h2:mem:;MODE=MySQL");
        jdbc = new JdbcTemplate(new SingleConnectionDataSource(db, true));
        String schema = Files.readString(Path.of("src/main/resources/db/incremental-20261018-turn-observation.sql"));
        jdbc.execute(ObservationPersistenceTest.tableDefinition(schema, TABLE)
                .replace("TIMESTAMPTZ", "TIMESTAMP WITH TIME ZONE"));
    }

    @AfterEach
    void close() throws SQLException { db.close(); }

    @ParameterizedTest
    @ValueSource(strings = {"tenant", "other-tenant"})
    void interleavedCallsWithSameSpanInDifferentTracesBothSurvive(String tenant) throws Exception {
        var second = new Call("trace-b", tenant, "user-b", "session-b", "run-b");
        write(FIRST, SPAN, null, 0);
        write(second, SPAN, null, 0);
        write(second, SPAN, "REJECTED", 7);
        write(FIRST, SPAN, "COMPLETED", 8);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + TABLE, Integer.class)).isEqualTo(2);
        assertThat(row(FIRST.trace(), SPAN)).containsEntry("outcome", "COMPLETED").containsEntry("duration_ms", 8L)
                .containsEntry("run_id", FIRST.run());
        assertThat(row(second.trace(), SPAN)).containsEntry("outcome", "REJECTED").containsEntry("duration_ms", 7L)
                .containsEntry("run_id", second.run()).containsEntry("tenant_id", tenant);
    }

    @ParameterizedTest
    @ValueSource(strings = {SPAN, "obs_0123456789abcdef0123456789abcdef"})
    void finishCanInsertAndLaterSnapshotsCannotChangeIt(String observationId) throws Exception {
        write(FIRST, observationId, "COMPLETED", 10);
        var finished = row(FIRST.trace(), observationId);
        assertThat(finished).containsEntry("status", "FINISHED").containsEntry("duration_ms", 10L);
        write(FIRST, observationId, null, 0);
        write(FIRST, observationId, "REJECTED", 99);
        assertThat(row(FIRST.trace(), observationId)).isEqualTo(finished);
    }

    @Test
    void conflictingFinishCannotChangeAnyColumnOfTheOriginalStart() throws Exception {
        write(FIRST, SPAN, null, 0);
        var started = row(FIRST.trace(), SPAN);
        for (var other : new Call[]{
            new Call("trace-a", "other", "user", "session", "run"), new Call("trace-a", "tenant", "other", "session", "run"),
            new Call("trace-a", "tenant", "user", "other", "run"), new Call("trace-a", "tenant", "user", "session", "other")
        }) {
            write(other, SPAN, "REJECTED", 99);
            assertThat(row(FIRST.trace(), SPAN)).isEqualTo(started);
        }
        write(FIRST, SPAN, "COMPLETED", 10);
        assertThat(row(FIRST.trace(), SPAN)).containsEntry("outcome", "COMPLETED");
    }

    private Map<String, Object> row(String trace, String span) {
        return jdbc.queryForMap("SELECT * FROM " + TABLE + " WHERE trace_id = ? AND observation_id = ?", trace, span);
    }

    @Test
    void deployedSingleKeyUpgradePreservesRowsAndAllowsSameSpanInAnotherTrace() throws Exception {
        assertJointKey();
        jdbc.execute("ALTER TABLE " + TABLE + " DROP CONSTRAINT pk_fin_ex_obs_trace_span");
        jdbc.execute("ALTER TABLE " + TABLE + " ADD CONSTRAINT " + TABLE + "_pkey PRIMARY KEY (observation_id)");
        write(FIRST, SPAN, "COMPLETED", 8);
        var original = row(FIRST.trace(), SPAN);
        var lines = Files.readAllLines(Path.of("src/main/resources/db/incremental-20261211-observation-trace-span-key.sql"))
                .stream().filter(s -> !s.isBlank() && !s.startsWith("--")).toList();
        assertThat(lines).hasSize(7).startsWith("START TRANSACTION;", "LOCK TABLE " + TABLE + " IN ACCESS EXCLUSIVE MODE NOWAIT;")
                .endsWith("COMMIT;");
        // Exercise the actual schema changes and comments. H2 cannot model openGauss DDL locks or rollback.
        lines.subList(2, lines.size() - 1).forEach(jdbc::execute);
        assertJointKey();
        var second = new Call("trace-b", "tenant", "user", "session", "run-b");
        write(second, SPAN, "REJECTED", 9);
        assertThat(row(FIRST.trace(), SPAN)).isEqualTo(original);
        assertThat(row(second.trace(), SPAN)).containsEntry("outcome", "REJECTED");
    }

    private void assertJointKey() throws SQLException {
        var columns = new TreeMap<Integer, String>();
        try (var keys = db.getMetaData().getPrimaryKeys(null, db.getSchema(), TABLE.toUpperCase(Locale.ROOT))) {
            while (keys.next()) { columns.put(keys.getInt("KEY_SEQ"), keys.getString("COLUMN_NAME")); }
        }
        assertThat(columns.values()).containsExactly("TRACE_ID", "OBSERVATION_ID");
    }

    private void write(Call call, String span, String outcome, long millis) throws SQLException {
        boolean finished = outcome != null;
        var snapshot = new AgentObservationSnapshot(span, call.trace(), call.tenant(), call.user(), call.session(),
                call.run(), "message", null, null, 1, "DOMAIN_AGENT", null, "QUERY", "skill", null,
                finished ? "FINISHED" : "STARTED", outcome, START, null, null, finished ? START.plusMillis(millis) : null,
                finished ? millis : null, null, null, "REJECTED".equals(outcome) ? "summary" : null, null,
                START, START.plusMillis(millis));
        ObservationPersistenceTest.save(db, mapper, snapshot);
    }
}
