/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Claim;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Result;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarProperties;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarScheduler;
import com.huawei.it.ex.one.infrastructure.persistence.ScheduledActivityMapper;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises the scheduler's actual mapper/transactions using the disposable workbench database. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
class ScheduledActivityDatabaseTest {
    private WorkbenchMonthlyClosePostgresFixture pg;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager transactions;
    private ScheduledActivityMapper mapper;
    private final WorkbenchProperties workbench = new WorkbenchProperties();
    private final WorkbenchCalendarProperties config = new WorkbenchCalendarProperties();

    @BeforeAll
    void openDatabase() throws Exception {
        pg = new WorkbenchMonthlyClosePostgresFixture();
        jdbc = new JdbcTemplate(pg.dataSource);
        transactions = new DataSourceTransactionManager(pg.dataSource);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(pg.dataSource);
        factory.setMapperLocations(new ClassPathResource("mapper/persistence/ScheduledActivityMapper.opengauss.xml"));
        mapper = new SqlSessionTemplate(factory.getObject()).getMapper(ScheduledActivityMapper.class);
        jdbc.update("INSERT INTO fin_ex_wb_calendar_t VALUES ('cal','t','app','calendar','user',now(),now())");
        workbench.setEnabled(true);
        config.setEnabled(true);
    }

    @AfterAll
    void closeDatabase() throws Exception {
        if (pg != null) pg.close();
    }

    @BeforeEach
    void resetRows() {
        jdbc.update("DELETE FROM fin_ex_wb_activity_t");
        workbench.setAgentSkillMappings(Map.of("t", Map.of("business-agent", "mapped")));
        config.setBatchSize(32);
    }

    @Test
    void boundedBatchDispatchesDistinctTriggersAndTimeoutOnlyVerifiesExistingChat() {
        insert("a");
        insert("b");
        insert("future");
        jdbc.update("UPDATE fin_ex_wb_activity_t SET trigger_at=now()+interval '1 day' WHERE activity_id='future'");
        var claims = new CopyOnWriteArrayList<Claim>();
        WorkbenchCalendarChatPort chat = claim -> {
            claims.add(claim);
            admit(claim);
            return Result.ADMITTED;
        };
        config.setBatchSize(1);
        var candidates = mapper.scan(1);
        assertThat(candidates).hasSize(1);
        worker(chat).scan();
        await().until(() -> claims.size() == 1 && mapper.scan(32).size() == 1
                && jdbc.queryForObject("SELECT count(next_retry_at) FROM fin_ex_wb_activity_t", Integer.class) == 1);
        worker(chat).scan();
        await().until(() -> jdbc.queryForObject("SELECT count(next_retry_at) FROM fin_ex_wb_activity_t", Integer.class) == 2);
        assertThat(mapper.scan(32)).isEmpty();
        assertThat(claims).extracting(Claim::triggerId).doesNotHaveDuplicates().allMatch(s -> s.matches("trg_[a-f0-9]{32}"));
        assertThat(claims).extracting(Claim::dispatchSkillId).containsOnly("mapped");
        assertThat(claims).extracting(Claim::taskDetail).containsOnly("  exact query  ");
        assertThat(jdbc.queryForList("SELECT DISTINCT dispatch_owner_id FROM fin_ex_wb_activity_t WHERE trigger_id IS NOT NULL",
                String.class)).containsExactly("arranger");
        jdbc.update("UPDATE fin_ex_wb_activity_t SET next_retry_at=now()-interval '1 second' WHERE activity_id='a'");
        worker(chat).scan();
        awaitStatus("a", "VERIFYING");
        assertThat(claims).hasSize(2);
        assertThat(status("future")).isEqualTo("PENDING");
    }

    @Test
    void onlyOneOfTwoScannersObservingTheSameVersionCanStartChat() {
        insert("contested");
        var bothHaveCandidate = new CyclicBarrier(2);
        var lockAttempts = new AtomicInteger();
        var observedVersions = new CopyOnWriteArrayList<Long>();
        var store = mock(ScheduledActivityStore.class, delegatesTo(mapper));
        doAnswer(i -> {
            var batch = mapper.scan(32);
            observedVersions.add(batch.getFirst().version());
            bothHaveCandidate.await(5, TimeUnit.SECONDS);
            return batch;
        }).when(store).scan(32);
        doAnswer(i -> {
            var due = mapper.lockDue(i.getArgument(0));
            lockAttempts.incrementAndGet();
            return due;
        }).when(store).lockDue(any());
        var calls = new CopyOnWriteArrayList<Claim>();
        WorkbenchCalendarChatPort chat = c -> { calls.add(c); admit(c); return Result.ADMITTED; };
        for (int i = 0; i < 2; i++) new WorkbenchCalendarScheduler(workbench, config, store, chat, transactions).scan();
        await().until(() -> lockAttempts.get() == 2
                && jdbc.queryForObject("SELECT next_retry_at IS NOT NULL FROM fin_ex_wb_activity_t", Boolean.class));
        assertThat(observedVersions).containsExactly(1L, 1L);
        assertThat(calls).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT attempt_count FROM fin_ex_wb_activity_t", Integer.class)).isOne();
    }

    @Test
    void racingInstancesFenceStaleCompletionAndReuseFrozenSnapshotWithoutHoldingTransactions() throws Exception {
        insert("race");
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var oldClaim = new AtomicReference<Claim>();
        var hadTransaction = new AtomicBoolean(true);
        worker(c -> {
            hadTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            oldClaim.set(c);
            started.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test timed out");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return Result.CHAT_ACCESS_DENIED;
        }).scan();
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(hadTransaction.get()).isFalse();
            assertThat(mapper.scan(32)).isEmpty(); // Active lease excludes concurrent workers.
            jdbc.update("""
                    UPDATE fin_ex_wb_activity_t SET lease_until=now()-interval '1 second',
                    agent_id='changed', arranger_id='changed', task_detail='changed', creation_chat_skill_id='changed'
                    WHERE activity_id='race'
                    """);
            workbench.setAgentSkillMappings(Map.of("t", Map.of("business-agent", "new-mapping")));
            var replacement = new AtomicReference<Claim>();
            worker(c -> { replacement.set(c); admit(c); return Result.ADMITTED; }).scan();
            await().until(() -> jdbc.queryForObject(
                    "SELECT next_retry_at IS NOT NULL FROM fin_ex_wb_activity_t WHERE activity_id='race'", Boolean.class));
            Claim original = oldClaim.get();
            Claim next = replacement.get();
            assertThat(next.triggerId()).isEqualTo(original.triggerId());
            assertThat(next.leaseVersion()).isEqualTo(original.leaseVersion() + 1);
            assertThat(next.leaseOwner()).isNotEqualTo(original.leaseOwner());
            assertThat(next.arrangerUserId()).isEqualTo("arranger");
            assertThat(next.taskDetail()).isEqualTo("  exact query  ");
            assertThat(next.dispatchSkillId()).isEqualTo("mapped");
            assertThat(mapper.finish(new ScheduledActivityStore.Completion(original, "FAILED", "late", 0))).isZero();
            assertThat(status("race")).isEqualTo("DISPATCHING");
        } finally {
            release.countDown();
        }
    }

    @Test
    void taskLinkedBeforeChatFailureIsNeverOverwritten() {
        insert("linked");
        var claim = new AtomicReference<Claim>();
        worker(c -> {
            claim.set(c);
            jdbc.update("""
                    INSERT INTO fin_ex_wb_task_t
                    (task_id,tenant_id,owner_id,owner_name,creator_type,creator_id,creator_name,create_request_id,
                    channel,locale,app_id,app_name,title,status,responsible_agent_id,responsible_agent_name,
                    agent_execution_status,executing_agents_json,creation_date,last_update_date)
                    VALUES ('task','t','arranger','Owner','PRODUCT','app','Product',?,'EXTERNAL','zh','app','App',
                    'title','PENDING','business-agent','Agent','IDLE','[]',now(),now())
                    """, c.triggerId());
            jdbc.update("UPDATE fin_ex_wb_activity_t SET task_id='task', dispatch_status='TASK_CREATED' WHERE activity_id='linked'");
            throw new IllegalStateException("late transport failure");
        }).scan();
        awaitStatus("linked", "TASK_CREATED");
        assertThat(mapper.finish(new ScheduledActivityStore.Completion(claim.get(), "VERIFYING", "late", 0))).isZero();
        assertThat(mapper.scan(32)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT task_id FROM fin_ex_wb_activity_t", String.class)).isEqualTo("task");
    }

    @Test
    void expiredGraceAndAdmissionFailureOnlyStopWhenDefinitelyUnsent() {
        for (String id : List.of("missed", "denied", "uncertain", "partial")) insert(id);
        jdbc.update("UPDATE fin_ex_wb_activity_t SET trigger_at=now()-interval '1 day' WHERE activity_id IN ('missed','partial')");
        jdbc.update("UPDATE fin_ex_wb_activity_t SET run_id='orphaned' WHERE activity_id='partial'");
        var calls = new CopyOnWriteArrayList<String>();
        worker(c -> {
            calls.add(c.activityId());
            if ("denied".equals(c.activityId())) return Result.CHAT_ACCESS_DENIED;
            admit(c);
            return Result.HISTORY_REQUIRED; // Contradictory late report; durable evidence wins.
        }).scan();
        awaitStatus("missed", "MISSED");
        awaitStatus("partial", "VERIFYING");
        awaitStatus("denied", "FAILED");
        awaitStatus("uncertain", "VERIFYING");
        assertThat(jdbc.queryForObject("SELECT error_code FROM fin_ex_wb_activity_t WHERE activity_id='denied'",
                String.class)).isEqualTo("CHAT_ACCESS_DENIED");
        assertThat(jdbc.queryForObject("SELECT error_code FROM fin_ex_wb_activity_t WHERE activity_id='uncertain'",
                String.class)).isEqualTo("DISPATCH_UNCONFIRMED");
        assertThat(calls).containsExactlyInAnyOrder("denied", "uncertain");
        assertThat(mapper.scan(32)).isEmpty();
    }

    private WorkbenchCalendarScheduler worker(WorkbenchCalendarChatPort chat) {
        return new WorkbenchCalendarScheduler(workbench, config, mapper, chat, transactions);
    }

    private void insert(String id) {
        jdbc.update("""
                INSERT INTO fin_ex_wb_activity_t
                (activity_id,calendar_id,tenant_id,app_id,name,start_time,end_time,participant_json,activity_owner,
                created_by,agent_id,task_detail,trigger_at,arranger_id,task_owner_id,
                creation_chat_skill_id,creation_date,last_update_date)
                VALUES (?,'cal','t','app','name',now(),now(),'[]','manager','creator','business-agent','  exact query  ',
                now()-interval '2 seconds','arranger','arranger','actual-source',now(),now())
                """, id);
    }

    private void admit(Claim c) {
        jdbc.update("""
                UPDATE fin_ex_wb_activity_t SET session_id=?, run_id=?, version=version+1
                WHERE activity_id=? AND trigger_id=? AND lease_version=? AND lease_owner=?
                """, "session-" + c.activityId(), "run-" + c.activityId(), c.activityId(), c.triggerId(),
                c.leaseVersion(), c.leaseOwner());
    }

    private void awaitStatus(String id, String expected) {
        await().untilAsserted(() -> assertThat(status(id)).isEqualTo(expected));
    }

    private String status(String id) {
        return jdbc.queryForObject("SELECT dispatch_status FROM fin_ex_wb_activity_t WHERE activity_id=?", String.class, id);
    }
}
