/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore.Acquisition;
import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore.Candidate;
import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore.Completion;
import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore.Due;
import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore.Stop;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Claim;
import com.huawei.it.ex.one.infrastructure.persistence.CalendarChatMapper;
import com.huawei.it.ex.one.infrastructure.persistence.ScheduledActivityMapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Both production mapper XMLs run unmodified against the same disposable PostgreSQL database. */
@EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
class CalendarClaimAdmissionDatabaseTest {
    private static final String TRIGGER = "trg_00000000000000000000000000000001";
    private WorkbenchMonthlyClosePostgresFixture pg;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private ScheduledActivityMapper schedule;
    private CalendarChatMapper chat;

    @BeforeEach
    void open() throws Exception {
        pg = new WorkbenchMonthlyClosePostgresFixture();
        jdbc = new JdbcTemplate(pg.dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(pg.dataSource));
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(pg.dataSource);
        factory.setMapperLocations(new ClassPathResource("mapper/persistence/ScheduledActivityMapper.opengauss.xml"),
                new ClassPathResource("mapper/persistence/CalendarChatMapper.opengauss.xml"));
        var session = new SqlSessionTemplate(factory.getObject());
        schedule = session.getMapper(ScheduledActivityMapper.class);
        chat = session.getMapper(CalendarChatMapper.class);
        jdbc.update("INSERT INTO fin_ex_wb_calendar_t VALUES ('cal','t','app','Calendar','author',now(),now())");
        jdbc.update("""
                INSERT INTO fin_ex_wb_activity_t
                  (activity_id,calendar_id,tenant_id,app_id,name,start_time,end_time,participant_json,created_by,
                   agent_id,task_detail,trigger_at,arranger_id,delegation_ref,creation_date,last_update_date)
                VALUES ('act','cal','t','app','Reminder',now(),now(),'[]','registrar','agent',' exact query ',
                        now()-interval '1 second','arranger','grant-ref',now(),now())
                """);
    }

    @AfterEach
    void close() throws Exception {
        if (pg != null) pg.close();
    }

    @Test
    void waitingInstanceCannotAcquireTheSameVersionAfterWinnerCommits() throws Exception {
        try (var pool = Executors.newSingleThreadExecutor()) {
            Candidate first = candidate();
            Candidate second = candidate();
            assertThat(second).isEqualTo(first);
            var lost = tx.execute(status -> {
                Due due = schedule.lockDue(first);
                int holder = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                var waiting = pool.submit(() -> tx.execute(other -> {
                    assertThat(schedule.lockDue(second)).isNull();
                    return schedule.acquire(acquisition(second, due, "second", true));
                }));
                // Observe the actual row-lock wait before allowing the first transaction to commit.
                await().atMost(5, TimeUnit.SECONDS).until(() -> jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))
                        """, Boolean.class, holder));
                assertThat(schedule.acquire(acquisition(first, due, "first", true))).isOne();
                return waiting;
            });
            assertThat(lost.get(5, TimeUnit.SECONDS)).isZero();
            assertThat(state()).containsEntry("lease_owner", "first").containsEntry("lease_version", 1L)
                    .containsEntry("attempt_count", 1).containsEntry("version", 2L).containsEntry("trigger_id", TRIGGER);
            assertThat(schedule.scan(10)).isEmpty();
        }
    }

    @Test
    void abortedAdmissionRollsBackBothReferencesAndOnlyCurrentLeaseCanAttachOrFinish() {
        Claim old = acquire("first", true);
        var crash = new IllegalStateException("abort before commit");
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            assertThat(chat.eligibility(old)).isEqualTo("READY");
            writeChat("rolled-back");
            assertThat(chat.attach(old, "session-rolled-back", "run-rolled-back")).isOne();
            throw crash;
        })).isSameAs(crash);
        assertThat(state()).containsEntry("session_id", null).containsEntry("run_id", null).containsEntry("version", 2L);
        assertChatCount(0);

        expireLease();
        Claim current = acquire("replacement", false);
        assertThat(current.triggerId()).isEqualTo(old.triggerId());
        assertThat(current.leaseVersion()).isEqualTo(old.leaseVersion() + 1);
        assertThat(chat.eligibility(old)).isEqualTo("STALE_CLAIM");
        assertThat(chat.attach(old, "session-stale", "run-stale")).isZero();
        assertThat(schedule.finish(new Completion(old, "FAILED", "LATE", 0))).isZero();
        assertThat(state()).containsEntry("lease_owner", "replacement").containsEntry("dispatch_status", "DISPATCHING")
                .containsEntry("error_code", null).containsEntry("session_id", null).containsEntry("run_id", null);

        tx.executeWithoutResult(status -> {
            assertThat(chat.eligibility(current)).isEqualTo("READY");
            writeChat("committed");
            assertThat(chat.attach(current, "session-committed", "run-committed")).isOne();
        });
        assertThat(chat.eligibility(current)).isEqualTo("ALREADY_ADMITTED");
        assertThat(chat.attach(current, "session-duplicate", "run-duplicate")).isZero();
        assertThat(schedule.finish(new Completion(current, "DISPATCHING", null, 0))).isOne();
        assertCannotReacquire();
        assertThat(chat.eligibility(current)).isEqualTo("ALREADY_ADMITTED");
        assertThat(state()).containsEntry("session_id", "session-committed").containsEntry("run_id", "run-committed");
        assertChatCount(1);
    }

    @Test
    void evenAnIncompleteRunReferencePreventsAnotherAdmission() {
        Claim claim = acquire("first", true);
        jdbc.update("UPDATE fin_ex_wb_activity_t SET run_id='run-without-session' WHERE activity_id='act'");
        assertThat(chat.eligibility(claim)).isEqualTo("VERIFYING");
        assertThat(chat.attach(claim, "new-session", "new-run")).isZero();
        expireLease();
        assertCannotReacquire();
        assertThat(state()).containsEntry("session_id", null).containsEntry("run_id", "run-without-session");
    }

    private Candidate candidate() {
        var rows = schedule.scan(10);
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private Claim acquire(String owner, boolean first) {
        Candidate key = candidate();
        return tx.execute(status -> {
            Due row = schedule.lockDue(key);
            assertThat(row.possiblySent()).isFalse();
            var command = acquisition(key, row, owner, first);
            assertThat(schedule.acquire(command)).isOne();
            return new Claim(key.tenantId(), key.appId(), key.activityId(), command.triggerId(), row.arrangerId(),
                    row.delegationRef(), command.skill(), row.taskDetail(), owner, row.leaseVersion() + 1,
                    row.triggerAt().plusSeconds(300));
        });
    }

    private Acquisition acquisition(Candidate key, Due row, String owner, boolean first) {
        return new Acquisition(key, first, first ? TRIGGER : row.triggerId(), first ? "skill" : row.dispatchSkillId(),
                first ? "AGENT_MAPPING" : null, owner, row.dbNow().plusSeconds(120));
    }

    private void assertCannotReacquire() {
        Candidate key = candidate();
        tx.executeWithoutResult(status -> {
            Due row = schedule.lockDue(key);
            assertThat(row.possiblySent()).isTrue();
            assertThat(schedule.acquire(acquisition(key, row, "another", false))).isZero();
            assertThat(schedule.stop(new Stop(key, "VERIFYING", "TASK_RESULT_UNCONFIRMED"))).isOne();
        });
        assertThat(schedule.scan(10)).isEmpty();
    }

    private void expireLease() {
        jdbc.update("UPDATE fin_ex_wb_activity_t SET lease_until=now()-interval '1 second' WHERE activity_id='act'");
    }

    private void writeChat(String suffix) {
        jdbc.update("INSERT INTO fin_ex_chat_session_t (id,tenant_id,user_id,status) VALUES (?,'t','arranger','ACTIVE')",
                "session-" + suffix);
        jdbc.update("""
                INSERT INTO fin_ex_chat_run_t (id,tenant_id,user_id,session_id,status,created_at)
                VALUES (?,'t','arranger',?,'RUNNING',now())
                """, "run-" + suffix, "session-" + suffix);
    }

    private void assertChatCount(int expected) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fin_ex_chat_session_t", Integer.class)).isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fin_ex_chat_run_t", Integer.class)).isEqualTo(expected);
    }

    private Map<String, Object> state() {
        return jdbc.queryForMap("""
                SELECT lease_owner,lease_version,attempt_count,version,trigger_id,session_id,run_id,dispatch_status,error_code
                FROM fin_ex_wb_activity_t WHERE activity_id='act'
                """);
    }
}
