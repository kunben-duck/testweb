/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarRegistration;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarStore.CreationChat;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchCalendarMapper;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchQueryMapper;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.postgresql.core.Parser;

import java.io.StringReader;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import java.sql.SQLException;

class WorkbenchCalendarDatabaseContractTest {
    private static final String DB = "db/workbench/";
    private static final String UPGRADE = DB + "incremental-20261214-workbench-calendar.sql";
    private static final Pattern TABLE = Pattern.compile("\\bfin_ex_wb_(?:calendar(?:_reg)?|activity)_t\\b");
    private static final OffsetDateTime START = OffsetDateTime.parse("2026-12-21T09:00:00.123456+08:00");

    @Test
    void installerAndStandaloneUpgradeDefineExactlyTheSameCalendarObjects() throws Exception {
        var base = statements(WorkbenchMonthlyClosePostgresFixture.resource(DB + "init-workbench.sql"));
        var upgrade = statements(WorkbenchMonthlyClosePostgresFixture.resource(UPGRADE));
        assertThat(upgrade.getFirst()).isEqualTo("BEGIN");
        assertThat(upgrade.getLast()).isEqualTo("COMMIT");
        var objects = upgrade.subList(1, upgrade.size() - 1);
        assertThat(objects).containsExactlyElementsOf(base.stream().filter(s -> TABLE.matcher(s).find()).toList());
        assertThat(objects.stream().filter(s -> s.startsWith("CREATE TABLE"))).hasSize(3);
        assertThat(objects).anyMatch(s -> s.contains("PRIMARY KEY (tenant_id, app_id, request_id)"))
                .anyMatch(s -> s.contains("UNIQUE (trigger_id)") && s.contains("UNIQUE (task_id)"))
                .anyMatch(s -> s.endsWith("(tenant_id, calendar_id, start_time, activity_id)"))
                .anyMatch(s -> s.contains("(trigger_at, activity_id) WHERE task_id IS NULL AND run_id IS NOT NULL "
                        + "AND (error_code IS NULL OR error_code <> 'TASK_OWNERSHIP_CONFLICT')"));
        assertThat(objects).noneMatch(s -> s.contains("task_created ") || s.contains("activity_category_code")
                || s.contains("delegation_ref"));
    }

    private static List<String> statements(String ddl) throws SQLException {
        return Parser.parseJdbcSql(ddl, true, false, true, false, false).stream()
                .map(q -> q.nativeSql.replaceAll("(?m)^--.*$", "").strip().replaceAll("\\s+", " "))
                .filter(s -> !s.isBlank()).toList();
    }

    @Test
    @EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
    void registrationUsesOnlyTheMatchingCalendarRunForTheSkillAndSession() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var session = factory(pg).openSession(true);
                var sql = session.getConnection().createStatement()) {
            sql.execute("""
                    ALTER TABLE fin_ex_chat_run_t ADD COLUMN route_type VARCHAR(64),
                        ADD COLUMN agent_code VARCHAR(128), ADD COLUMN metadata_json TEXT;
                    INSERT INTO fin_ex_chat_run_t
                        (id,tenant_id,user_id,session_id,status,created_at,route_type,agent_code,metadata_json)
                    VALUES
                        ('old','t','u','s','COMPLETED',now(),'DOMAIN_AGENT','prior','{"calendarId":"cal"}'),
                        ('current','t','u','s','RUNNING',now(),'DOMAIN_AGENT','active','{"calendarId":"cal"}'),
                        ('other','t','u','s2','RUNNING',now(),'SYSTEM_RESPONSE','ignored','{"calendarId":"cal"}')
                    """);
            var mapper = session.getMapper(WorkbenchCalendarMapper.class);
            var source = new HashMap<String, Object>(Map.of("tenant", "t", "users", List.of("other", "u"),
                    "calendarId", "cal"));
            source.put("sessionId", "s");
            assertThat(mapper.creationChat(source)).isEqualTo(new CreationChat("active", "s", "u"));
            source.put("runId", "old");
            assertThat(mapper.creationChat(source)).isEqualTo(new CreationChat("prior", "s", "u"));
            source.remove("sessionId");
            assertThat(mapper.creationChat(source)).isEqualTo(new CreationChat("prior", "s", "u"));
            for (String key : List.of("tenant", "users", "calendarId", "sessionId", "runId")) {
                var mismatch = new HashMap<>(source);
                mismatch.put(key, key.equals("users") ? List.of("other") : "other");
                assertThat(mapper.creationChat(mismatch)).as(key).isNull();
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
    void registrationStoresEachArrangerAndReplaysTheSameBatchOnASharedCalendar() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var session = factory(pg).openSession(true)) {
            var mapper = session.getMapper(WorkbenchCalendarMapper.class);
            mapper.insertCalendar(card("t", "app", "card"));
            var json = new WorkbenchTaskJson(new ObjectMapper());
            var service = new WorkbenchCalendarRegistration(mapper, json, (recipient, notification) -> { });
            var body = json.object().put("requestId", "mixed");
            var activities = body.putArray("activities");
            for (String user : List.of("001", "002")) {
                activities.addObject().put("name", user).put("activityowner", user).put("createdBy", "registrar")
                        .put("startTime", START.toString()).put("endTime", START.plusHours(1).toString())
                        .put("triggerAt", START.toString()).put("agentId", "agent").put("taskDetail", "check")
                        .putArray("participant");
            }
            var first = service.register("card", body);
            assertThat(first.created()).isTrue();
            var replay = service.register("card", body);
            assertThat(replay.created()).isFalse();
            assertThat(replay.response()).isEqualTo(first.response());
            assertThat(scalar(session, """
                    SELECT count(*) FROM fin_ex_wb_activity_t
                    WHERE name = activity_owner AND activity_owner = arranger_id AND arranger_id = task_owner_id
                    """)).isEqualTo(2);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
    void remindersFilterEachActivityBeforePagingAndMatchWholeParticipantIdsOnly() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var session = factory(pg).openSession(true);
                var sql = session.getConnection().createStatement()) {
            var calendar = session.getMapper(WorkbenchCalendarMapper.class);
            calendar.insertCalendar(card("t", "app", "card"));
            calendar.insertActivities(batch("t", "app", "card", "a", "b", "c", "d", "e"));
            sql.execute("""
                    UPDATE fin_ex_wb_activity_t SET activity_owner = 'manager', task_owner_id = 'prospective',
                        arranger_id = CASE WHEN activity_id IN ('d','e') THEN '123' ELSE 'arranger' END,
                        participant_json = CASE activity_id
                            WHEN 'a' THEN '["1234"]'
                            WHEN 'b' THEN '["1234","123","123"]'
                            WHEN 'c' THEN '["0123"]'
                            WHEN 'd' THEN '[]'
                            WHEN 'e' THEN '["123"]'
                        END
                    """);
            assertThat(calendar.reminders(page("card", "creator", 10))).extracting(row -> row.get("activity_id"))
                    .containsExactly("a", "b", "c", "d", "e");
            assertThat(calendar.reminders(page("card", "arranger", 10))).extracting(row -> row.get("activity_id"))
                    .containsExactly("a", "b", "c");
            assertThat(calendar.reminders(page("card", "0123", 10))).extracting(row -> row.get("activity_id"))
                    .containsExactly("c");
            for (String viewer : List.of("registrar", "manager", "prospective", "stranger", "12%", "12_")) {
                assertThat(calendar.reminders(page("card", viewer, 10))).as(viewer).isEmpty();
            }
            var page = page("card", "123", 2);
            var first = calendar.reminders(page);
            assertThat(first).extracting(row -> row.get("activity_id")).containsExactly("b", "d");
            page.put("afterId", "d");
            page.put("afterTime", first.getLast().get("start_time"));
            assertThat(calendar.reminders(page)).extracting(row -> row.get("activity_id")).containsExactly("e");
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
    void visibleRemindersKeepLinkFactsButDoNotGrantTaskAccessOrViceVersa() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var session = factory(pg).openSession(true);
                var sql = session.getConnection().createStatement()) {
            var calendar = session.getMapper(WorkbenchCalendarMapper.class);
            var tasks = session.getMapper(WorkbenchQueryMapper.class);
            calendar.insertCalendar(card("t", "app", "card"));
            calendar.insertCalendar(card("t", "app2", "other"));
            calendar.insertCalendar(card("t2", "app", "private"));
            assertThat(calendar.listCalendars(Map.of("tenant", "t")))
                    .containsExactly(Map.of("calendar_id", "card", "calendar_name", "Shared"),
                            Map.of("calendar_id", "other", "calendar_name", "Shared"));
            assertThat(calendar.calendar(Map.of("tenant", "t", "calendarId", "private"))).isNull();
            assertThat(calendar.calendar(Map.of("tenant", "t", "calendarId", "other"))).containsEntry("app_id", "app2");
            assertThat(calendar.registrationCalendar(Map.of("calendarId", "private")))
                    .containsExactlyInAnyOrderEntriesOf(Map.of("tenant_id", "t2", "app_id", "app", "created_by", "creator"));
            assertThat(calendar.registrationCalendar(Map.of("calendarId", "missing"))).isNull();
            assertThat(calendar.reminders(page("other", "reader", 10))).isEmpty();
            assertThat(calendar.insertActivities(batch("t", "app", "card", "c", "a", "b", "d"))).isEqualTo(4);
            calendar.insertActivities(batch("t", "app2", "other", "other-act"));
            calendar.insertActivities(batch("t2", "app", "private", "private-act"));
            for (String viewer : List.of("creator", "arranger", "participant")) {
                assertThat(calendar.reminders(page("private", viewer, 10))).as(viewer).isEmpty();
            }
            assertThatThrownBy(() -> calendar.insertActivities(batch("t", "app2", "card", "bad-app")))
                    .hasRootCauseInstanceOf(SQLException.class);
            assertThatThrownBy(() -> calendar.insertActivities(batch("t2", "app", "card", "bad-tenant")))
                    .hasRootCauseInstanceOf(SQLException.class);
            sql.execute("""
                    INSERT INTO fin_ex_wb_task_t
                      (task_id,tenant_id,owner_id,owner_name,creator_type,creator_id,creator_name,create_request_id,
                       channel,locale,app_id,app_name,title,status,responsible_agent_id,responsible_agent_name,
                       agent_execution_status,executing_agents_json,creation_date,last_update_date)
                    SELECT id,'t',owner,'Owner','PRODUCT','app','App',id,'AGENT','zh','app','App',id,'PENDING',
                       'agent','Agent','IDLE','[]',now(),now() FROM (VALUES
                       ('task-b','reader'),('task-c','other-owner'),('task-d','other-owner')) v(id,owner);
                    INSERT INTO fin_ex_wb_task_member_t VALUES ('task-c','t','reader','Member',now(),now());
                    INSERT INTO fin_ex_wb_task_member_t VALUES ('task-c','t','member-only','Member',now(),now());
                    UPDATE fin_ex_wb_activity_t SET participant_json='["reader"]' WHERE calendar_id='card';
                    UPDATE fin_ex_wb_activity_t SET dispatch_status='TASK_CREATED',
                        trigger_id='trigger-' || activity_id, task_id='task-' || activity_id WHERE activity_id IN ('b','c','d');
                    """);
            var page = page("card", "reader", 2);
            var first = calendar.reminders(page);
            assertThat(first).extracting(row -> row.get("activity_id")).containsExactly("a", "b");
            assertReminder(first.get(0), false, null);
            assertReminder(first.get(1), true, "task-b");
            page.put("afterId", "b");
            page.put("afterTime", first.getLast().get("start_time"));
            var next = calendar.reminders(page);
            assertThat(next).extracting(row -> row.get("activity_id")).containsExactly("c", "d");
            assertReminder(next.getFirst(), true, "task-c");
            assertReminder(next.getLast(), true, null);
            for (String viewer : List.of("other-owner", "member-only")) {
                assertThat(tasks.task(Map.of("tenant", "t", "user", viewer, "taskId", "task-c"))).isNotNull();
                assertThat(calendar.reminders(page("card", viewer, 20))).as(viewer).isEmpty();
            }
            for (String viewer : List.of("reader", "creator", "arranger")) {
                var all = calendar.reminders(page("card", viewer, 20));
                assertThat(all).hasSize(4);
                for (var row : all.subList(1, all.size())) {
                    String task = "task-" + row.get("activity_id");
                    boolean visible = tasks.task(Map.of("tenant", "t", "user", viewer, "taskId", task)) != null;
                    assertReminder(row, true, visible ? task : null);
                }
            }
            sql.execute("DELETE FROM fin_ex_wb_task_member_t WHERE task_id='task-c'");
            sql.execute("UPDATE fin_ex_wb_task_t SET deleted_at=now() WHERE task_id='task-b'");
            session.clearCache();
            var revoked = calendar.reminders(page("card", "reader", 20));
            assertReminder(revoked.get(1), true, null);
            assertReminder(revoked.get(2), true, null);
            assertThatThrownBy(() -> sql.execute("UPDATE fin_ex_wb_activity_t SET trigger_id='trigger-c' WHERE activity_id='a'"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("wb_activity_uk_trigger");
            assertThatThrownBy(() -> sql.execute("""
                    UPDATE fin_ex_wb_activity_t SET trigger_id='trigger-a',task_id='task-c',dispatch_status='TASK_CREATED'
                    WHERE activity_id='a'
                    """)).isInstanceOf(SQLException.class).hasMessageContaining("wb_activity_uk_task");
        }
    }

    private static void assertReminder(Map<String, Object> row, boolean created, String visibleTask) {
        assertThat(row.keySet()).isSubsetOf("activity_id", "name", "start_time", "end_time", "trigger_at", "task_created", "task_id");
        assertThat(row).containsEntry("task_created", created).containsEntry("name", "Reminder");
        assertThat(row.get("task_id")).isEqualTo(visibleTask);
    }

    @Test
    @EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
    void concurrentRegistrationReplaysTheCommittedWinnerAndFailedBatchReleasesItsKey() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture()) {
            var factory = factory(pg);
            try (var winner = factory.openSession(false); var loser = factory.openSession(false);
                    var worker = Executors.newSingleThreadExecutor()) {
                var first = winner.getMapper(WorkbenchCalendarMapper.class);
                var second = loser.getMapper(WorkbenchCalendarMapper.class);
                first.insertCalendar(card("t", "app", "card"));
                first.insertCalendar(card("t", "app", "other"));
                first.insertCalendar(card("t", "app2", "app2-card"));
                first.insertCalendar(card("t2", "app", "t2-card"));
                winner.commit();
                var original = registration("t", "app", "card", "winner");
                var conflict = registration("t", "app", "other", "loser");
                assertThat(first.insertReceipt(original)).isOne();
                first.insertActivities(batch("t", "app", "card", "x", "y"));
                int blocked = scalar(loser, "SELECT pg_backend_pid()");
                int holder = scalar(winner, "SELECT pg_backend_pid()");
                var competing = worker.submit(() -> second.insertReceipt(conflict));
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (scalar(winner, "SELECT count(*) FROM unnest(pg_blocking_pids(" + blocked
                            + ")) p WHERE p=" + holder) == 0) {
                        if (System.nanoTime() >= deadline) throw new AssertionError("Second writer did not block on the key");
                        Thread.sleep(20);
                    }
                    winner.commit();
                } finally {
                    winner.rollback();
                }
                assertThat(competing.get(5, TimeUnit.SECONDS)).isZero();
                assertThat(second.receipt(conflict)).containsExactlyInAnyOrderEntriesOf(Map.of(
                        "calendar_id", "card", "payload_hash", "winner", "ack_json", "[\"x\",\"y\"]"));
                assertThat(second.insertReceipt(registration("t", "app2", "app2-card", "different-app"))).isOne();
                assertThat(second.insertReceipt(registration("t2", "app", "t2-card", "different-tenant"))).isOne();
                loser.commit();
                var retry = new HashMap<>(original);
                retry.put("requestId", "retry");
                assertThat(first.insertReceipt(retry)).isOne();
                assertThatThrownBy(() -> first.insertActivities(batch("t", "app", "card", "z", "x")))
                        .hasRootCauseInstanceOf(SQLException.class);
                winner.rollback();
                assertThat(second.receipt(retry)).isNull();
                assertThat(scalar(loser, "SELECT count(*) FROM fin_ex_wb_activity_t")).isEqualTo(2);
                assertThat(second.insertReceipt(retry)).isOne();
                second.insertActivities(batch("t", "app", "card", "z"));
                loser.commit();
                try (var sql = winner.getConnection().createStatement()) {
                    sql.execute("UPDATE fin_ex_wb_activity_t SET dispatch_status='MISSED' WHERE activity_id='x'");
                    sql.execute(WorkbenchMonthlyClosePostgresFixture.resource(UPGRADE).replace("NVARCHAR2(", "VARCHAR("));
                }
                assertThat(first.receipt(original)).containsEntry("ack_json", "[\"x\",\"y\"]");
                assertThat(scalar(winner, "SELECT count(*) FROM fin_ex_wb_activity_t")).isEqualTo(3);
            }
        }
    }

    private static int scalar(SqlSession session, String query) throws SQLException {
        try (var sql = session.getConnection().createStatement(); var result = sql.executeQuery(query)) {
            assertThat(result.next()).isTrue();
            return result.getInt(1);
        }
    }

    private static SqlSessionFactory factory(WorkbenchMonthlyClosePostgresFixture pg) throws Exception {
        var cfg = new Configuration(new Environment("calendar", new JdbcTransactionFactory(), pg.dataSource));
        for (String mapper : List.of("WorkbenchCalendarMapper", "WorkbenchQueryMapper")) {
            String path = "mapper/persistence/" + mapper + ".opengauss.xml";
            var xml = WorkbenchMonthlyClosePostgresFixture.postgresMapper(WorkbenchMonthlyClosePostgresFixture.resource(path));
            new XMLMapperBuilder(new StringReader(xml), cfg, path, cfg.getSqlFragments()).parse();
        }
        return new SqlSessionFactoryBuilder().build(cfg);
    }

    private static Map<String, Object> registration(String tenant, String app, String card, String hash) {
        return Map.of("tenant", tenant, "app", app, "calendarId", card, "requestId", "same-key",
                "payloadHash", hash, "ackJson", hash.equals("winner") ? "[\"x\",\"y\"]" : "[]");
    }

    private static Map<String, Object> card(String tenant, String app, String id) {
        return Map.of("tenant", tenant, "app", app, "calendarId", id, "user", "creator", "calendarname", "Shared");
    }

    private static Map<String, Object> page(String card, String viewer, int take) {
        return new HashMap<>(Map.of("tenant", "t", "calendarId", card, "user", viewer, "take", take));
    }

    private static Map<String, Object> batch(String tenant, String app, String card, String... ids) {
        var rows = List.of(ids).stream().map(id -> Map.ofEntries(
                Map.entry("activityId", id), Map.entry("name", "Reminder"), Map.entry("startTime", START),
                Map.entry("endTime", START.plusHours(1)), Map.entry("triggerAt", START.plusMinutes(30)),
                Map.entry("taskDetail", "private detail"), Map.entry("createdBy", "registrar"),
                Map.entry("agentId", "agent"), Map.entry("arrangerId", "arranger"), Map.entry("taskOwnerId", "arranger"),
                Map.entry("participantJson", "[\"participant\"]"))).toList();
        return Map.of("tenant", tenant, "app", app, "calendarId", card, "rows", rows);
    }
}
