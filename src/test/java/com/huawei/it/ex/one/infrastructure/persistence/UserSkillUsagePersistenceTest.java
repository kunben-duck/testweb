/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.SkillUsageProperties;
import com.huawei.it.ex.one.application.integration.agent.SkillUsageRecorder.TargetType;
import com.huawei.it.ex.one.infrastructure.id.UuidIdGenerator;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mybatis.spring.MyBatisExceptionTranslator;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.support.SQLErrorCodeSQLExceptionTranslator;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;

import javax.sql.DataSource;

class UserSkillUsagePersistenceTest {
    private static final String TABLE = "fin_ex_user_skill_usage_t";
    private static final LocalDateTime START = LocalDateTime.parse("2026-12-12T09:00:00.123456");
    private Connection db;
    private MappedStatement upsert;

    @BeforeEach
    void setUp() throws Exception {
        String schema = Files.readString(Path.of("src/main/resources/db/init-20260718.sql"));
        String ddl = Files.readString(Path.of("src/main/resources/db/incremental-20261212-user-skill-usage.sql"));
        String definition = ddl.substring(ddl.indexOf("CREATE TABLE"), ddl.indexOf("COMMENT ON TABLE")).trim();
        assertThat(schema).contains(definition, ddl.substring(ddl.indexOf("COMMENT ON TABLE")).trim());
        assertThat(definition).contains("UNIQUE (tenant_id, user_id, target_type, skill_id)",
                "(tenant_id, user_id, last_update_date DESC)").doesNotContain("UNIQUE (user_id, skill_id)");
        var config = new Configuration();
        String path = "mapper/persistence/UserSkillUsageMapper.opengauss.xml";
        try (var input = UserSkillUsageMapper.class.getClassLoader().getResourceAsStream(path)) {
            new XMLMapperBuilder(input, config, path, config.getSqlFragments()).parse();
        }
        upsert = config.getMappedStatement(UserSkillUsageMapper.class.getName() + ".upsert");
        db = DriverManager.getConnection("jdbc:h2:mem:;MODE=MySQL");
        try (var sql = db.createStatement()) {
            sql.execute(definition.replace("pg_systimestamp()", "CURRENT_TIMESTAMP"));
        }
    }

    @AfterEach
    void close() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"2000, 2", "3200, 4"})
    void timedOutUpsertRollsBackBeforeNextUsageWithoutRetry(long timeoutMillis, int seconds) throws Exception {
        var source = mock(DataSource.class);
        var first = mock(Connection.class);
        var next = mock(Connection.class);
        var blocked = mock(PreparedStatement.class);
        var resumed = mock(PreparedStatement.class);
        when(source.getConnection()).thenReturn(first, next);
        when(first.getAutoCommit()).thenReturn(true);
        when(next.getAutoCommit()).thenReturn(true);
        when(first.prepareStatement(anyString())).thenReturn(blocked);
        when(next.prepareStatement(anyString())).thenReturn(resumed);
        when(blocked.execute()).thenThrow(new SQLTimeoutException());
        when(resumed.getUpdateCount()).thenReturn(1);

        var config = upsert.getConfiguration();
        config.setEnvironment(new Environment("usage", new SpringManagedTransactionFactory(), source));
        // Supply the dialect so exception translation doesn't borrow a connection for metadata.
        var translator = new MyBatisExceptionTranslator(() -> new SQLErrorCodeSQLExceptionTranslator("PostgreSQL"), true);
        var session = new SqlSessionTemplate(new SqlSessionFactoryBuilder().build(config),
                config.getDefaultExecutorType(), translator);
        var mapper = session.getMapper(UserSkillUsageMapper.class);
        var properties = new SkillUsageProperties();
        properties.setTransactionTimeout(Duration.ofMillis(timeoutMillis));
        try (var recorder = new AsyncSkillUsageRecorder(mapper, new UuidIdGenerator(),
                new DataSourceTransactionManager(source), properties)) {
            recorder.record("tenant", "42", 42L, TargetType.DOMAIN_AGENT, "first");
            recorder.record("tenant", "42", 42L, TargetType.DOMAIN_EXPERT, "next");
            verify(next, timeout(3000)).close();
        }

        assertThat(upsert.getTimeout()).isNull();
        var order = inOrder(source, first, blocked, next, resumed);
        order.verify(blocked).setQueryTimeout(seconds);
        order.verify(blocked).setString(5, "first");
        order.verify(blocked).execute();
        order.verify(blocked).close();
        order.verify(first).rollback();
        order.verify(first).close();
        order.verify(source).getConnection();
        order.verify(resumed).setQueryTimeout(seconds);
        order.verify(resumed).setString(5, "next");
        order.verify(resumed).execute();
        order.verify(resumed).close();
        order.verify(next).commit();
        order.verify(next).close();
        verify(source, times(2)).getConnection();
    }

    @Test
    void upsertIsolatesOwnersAndTypesWithoutOverwritingIdentityNameOrNewerAudit() throws Exception {
        save(domain("original", 101L, 0));
        try (var sql = db.createStatement()) {
            sql.executeUpdate("UPDATE " + TABLE + " SET skill_name='managed externally'");
            save(domain("later", 202L, 3));
            save(domain("late-arrival", 303L, 1));
            save(domain("same-time", null, 3));
            save(new UserSkillUsageRow("tenant", "t2", "u", null, TargetType.DOMAIN_AGENT, "a", START));
            save(new UserSkillUsageRow("owner", "t", "u2", null, TargetType.DOMAIN_AGENT, "a", START));
            save(new UserSkillUsageRow("expert", "t", "u", 101L, TargetType.DOMAIN_EXPERT, "a", START));
            save(new UserSkillUsageRow("other", "t", "u", 101L, TargetType.DOMAIN_AGENT, "b", START));
            save(new UserSkillUsageRow("original", "t3", "u", 999L, TargetType.DOMAIN_AGENT, "a", START.plusHours(1)));
            try (var row = sql.executeQuery("SELECT COUNT(*) FROM " + TABLE)) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isEqualTo(5);
            }
            try (var row = sql.executeQuery("SELECT * FROM " + TABLE + " WHERE id='original'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString("target_type")).isEqualTo("DOMAIN_AGENT");
                assertThat(row.getString("tenant_id")).isEqualTo("t");
                assertThat(row.getString("skill_name")).isEqualTo("managed externally");
                assertThat(row.getLong("created_by")).isEqualTo(101L);
                assertThat(row.getLong("last_updated_by")).isEqualTo(202L);
                assertThat(row.getObject("creation_date", LocalDateTime.class)).isEqualTo(START);
                assertThat(row.getObject("last_update_date", LocalDateTime.class)).isEqualTo(START.plusMinutes(3));
            }
        }
    }

    @Test
    void onlyNewUseRestoresDeletedRowAndUnknownActorBindsNull() throws Exception {
        save(domain("original", null, 0));
        try (var sql = db.prepareStatement("UPDATE " + TABLE
                + " SET delete_flag='1', last_update_date=?, last_updated_by=100")) {
            sql.setObject(1, START.plusMinutes(2));
            sql.executeUpdate();
        }
        save(domain("late", 1L, 1));
        save(domain("tie", 2L, 2));
        assertOriginal("1", 100L, START.plusMinutes(2));
        save(domain("fresh", 3L, 3));
        assertOriginal("0", 3L, START.plusMinutes(3));
        save(domain("newer", null, 4));
        assertOriginal("0", null, START.plusMinutes(4));
    }

    @Test
    void missingTimestampCanBeInitializedButCannotProveUseIsNewerThanDeletion() throws Exception {
        save(domain("original", null, 0));
        try (var sql = db.createStatement()) {
            sql.executeUpdate("UPDATE " + TABLE + " SET last_update_date=NULL");
            save(domain("fresh", 20L, 1));
            assertOriginal("0", 20L, START.plusMinutes(1));
            sql.executeUpdate("UPDATE " + TABLE + " SET delete_flag='1', last_update_date=NULL");
            save(domain("unknown-order", 30L, 2));
            assertOriginal("1", 20L, null);
        }
    }

    private void assertOriginal(String flag, Long actor, LocalDateTime time) throws SQLException {
        try (var sql = db.createStatement(); var row = sql.executeQuery("SELECT * FROM " + TABLE)) {
            assertThat(row.next()).isTrue();
            assertThat(row.getString("id")).isEqualTo("original");
            assertThat(row.getString("skill_name")).isNull();
            assertThat(row.getObject("created_by")).isNull();
            assertThat(row.getObject("creation_date", LocalDateTime.class)).isEqualTo(START);
            assertThat(row.getString("delete_flag")).isEqualTo(flag);
            assertThat(row.getObject("last_updated_by")).isEqualTo(actor);
            assertThat(row.getObject("last_update_date", LocalDateTime.class)).isEqualTo(time);
            assertThat(row.next()).isFalse();
        }
    }

    private UserSkillUsageRow domain(String id, Long actor, int minute) {
        return new UserSkillUsageRow(id, "t", "u", actor, TargetType.DOMAIN_AGENT, "a", START.plusMinutes(minute));
    }

    private void save(UserSkillUsageRow usage) throws SQLException {
        // H2 MERGE substitutes only the dialect's conflict syntax; keep MyBatis bindings and SET clauses intact.
        var bound = upsert.getBoundSql(usage);
        assertThat(bound.getSql()).doesNotContain("skill_name", "SELECT");
        String[] parts = bound.getSql().split("ON DUPLICATE KEY UPDATE");
        String columns = parts[0].substring(parts[0].indexOf('(') + 1, parts[0].indexOf(')')).trim();
        String values = parts[0].substring(parts[0].indexOf("VALUES")).trim();
        String keys = String.join(" AND ", List.of("tenant_id", "user_id", "target_type", "skill_id")
                .stream().map(key -> TABLE + "." + key + "=EXCLUDED." + key).toList());
        String merge = "MERGE INTO " + TABLE + " USING (" + values + ") EXCLUDED (" + columns + ") "
                + "ON (" + TABLE + ".id=EXCLUDED.id OR (" + keys + ")) WHEN MATCHED THEN UPDATE SET " + parts[1]
                + " WHEN NOT MATCHED THEN INSERT (" + columns + ") VALUES (EXCLUDED."
                + columns.replaceAll(",\\s*", ", EXCLUDED.") + ")";
        try (var statement = db.prepareStatement(merge)) {
            upsert.getConfiguration().newParameterHandler(upsert, usage, bound).setParameters(statement);
            statement.executeUpdate();
        }
    }
}
