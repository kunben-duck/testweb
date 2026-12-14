/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatAdapter;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatAdmission;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Claim;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Result;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarDelegationPort;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarInvocation;
import com.huawei.it.ex.one.application.service.chat.ChatRunAdmissionCommitService;
import com.huawei.it.ex.one.application.service.chat.SessionApplicationService;
import com.huawei.it.ex.one.application.service.chat.WorkbenchCalendarChatLauncher;
import com.huawei.it.ex.one.application.service.security.PermissionChecker;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatRunStartResult;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.infrastructure.persistence.CalendarChatMapper;

import reactor.core.publisher.Mono;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class CalendarChatAdmissionDatabaseTest {
    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions {}

    @Test
    @EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
    void losingAdmissionRollsBackAllChatWritesAndCrashAfterCommitCannotOpenAnotherRun() throws Exception {
        try (var db = new WorkbenchMonthlyClosePostgresFixture(); var app = new AnnotationConfigApplicationContext();
                var workers = Executors.newFixedThreadPool(2)) {
            var jdbc = new JdbcTemplate(db.dataSource);
            seed(jdbc);
            var factory = new SqlSessionFactoryBean();
            factory.setDataSource(db.dataSource);
            factory.setMapperLocations(new ClassPathResource("mapper/persistence/CalendarChatMapper.opengauss.xml"));
            var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(CalendarChatMapper.class);
            var claim = claim(1, Instant.now().plusSeconds(120));
            assertThat(mapper.eligibility(claim(0, claim.firstSendDeadline()))).isEqualTo("STALE_CLAIM");
            assertThat(mapper.eligibility(claim(1, Instant.now().minusSeconds(5)))).isEqualTo("MISSED");

            var permissions = new PermissionChecker();
            var sessions = mock(SessionApplicationService.class);
            var admission = mock(ChatRunAdmissionCommitService.class);
            var chat = mock(WorkbenchCalendarChatLauncher.class);
            var bothInserted = new CountDownLatch(2);
            stubChatWrites(jdbc, sessions, admission, bothInserted);
            var exchanged = new AtomicInteger();
            WorkbenchCalendarDelegationPort broker = c -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                exchanged.incrementAndGet();
                return new WorkbenchCalendarDelegationPort.Grant(new UserContext("t", "u", "user"), "app", "skill",
                        WorkbenchCalendarDelegationPort.PURPOSE, true, true, true, Instant.now().plusSeconds(90), "token");
            };
            TestPropertyValues.of("financeex.workbench.enabled=true", "financeex.workbench.calendar.enabled=true",
                    "financeex.memory.short-term.storage.database-required=true").applyTo(app);
            var beans = app.getBeanFactory();
            beans.registerSingleton("transactionManager", new DataSourceTransactionManager(db.dataSource));
            for (var bean : List.of(mapper, broker, permissions, sessions, admission, chat)) {
                beans.registerSingleton("test_" + System.identityHashCode(bean), bean);
            }
            app.register(Transactions.class, WorkbenchCalendarChatAdmission.class, WorkbenchCalendarChatAdapter.class);
            app.refresh();
            var committed = app.getBean(WorkbenchCalendarChatAdmission.class);
            var id = new AtomicInteger();
            when(chat.startRun(any())).thenAnswer(args -> Mono.fromCallable(() -> {
                WorkbenchCalendarInvocation invocation = args.getArgument(0);
                String run = "r" + id.incrementAndGet();
                var started = committed.admit(invocation, run);
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                return new ChatRunStartResult(run, started.session().id(), 1, Instant.now(), "topic", run);
            }));
            var adapter = app.getBean(WorkbenchCalendarChatPort.class);
            var first = workers.submit(() -> adapter.dispatch(claim));
            var second = workers.submit(() -> adapter.dispatch(claim));
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(Result.ADMITTED, Result.ALREADY_ADMITTED);
            assertThat(adapter.dispatch(claim)).isEqualTo(Result.ALREADY_ADMITTED);
            assertThat(exchanged).hasValue(2);
            for (var table : List.of("fin_ex_chat_session_t", "fin_ex_chat_run_t", "test_user_message")) {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class)).isOne();
            }
            assertThat(jdbc.queryForObject("""
                    SELECT q.content FROM fin_ex_wb_activity_t a JOIN fin_ex_chat_run_t r
                    ON a.session_id=r.session_id AND a.run_id=r.id
                    JOIN test_user_message q ON q.id=r.user_message_id AND q.session_id=a.session_id
                    """, String.class)).isEqualTo(claim.taskDetail());
        }
    }

    private static void stubChatWrites(JdbcTemplate jdbc, SessionApplicationService sessions,
                                       ChatRunAdmissionCommitService admission, CountDownLatch both) {
        var ids = new AtomicInteger();
        when(sessions.loadOrCreate(any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            var row = mock(ChatSession.class);
            String sid = "s" + ids.incrementAndGet();
            when(row.id()).thenReturn(sid);
            jdbc.update("insert into fin_ex_chat_session_t values (?,'t','u','ACTIVE')", sid);
            return row;
        });
        when(admission.commitDirectDomainAgent(any(), any(), any(), any(), any())).thenAnswer(call -> {
            ChatCommand command = call.getArgument(1);
            String run = call.getArgument(3);
            jdbc.update("insert into test_user_message values (?,?,?)", run, command.sessionId(), command.message());
            jdbc.update("insert into fin_ex_chat_run_t values (?,'t','u',?,'RUNNING',now(),1,?)",
                    run, command.sessionId(), run);
            both.countDown();
            assertThat(both.await(5, TimeUnit.SECONDS)).isTrue();
            return null;
        });
    }

    private static Claim claim(long version, Instant deadline) {
        return new Claim("t", "app", "a", "trg", "u", "ref", "skill", "  original task\n", "w", version, deadline);
    }

    private static void seed(JdbcTemplate jdbc) {
        jdbc.execute("create table test_user_message(id varchar primary key, session_id varchar, content text)");
        jdbc.execute("insert into fin_ex_wb_calendar_t values ('c','t','app','name','u',now(),now())");
        jdbc.update("""
                insert into fin_ex_wb_activity_t
                (activity_id,calendar_id,tenant_id,app_id,name,start_time,end_time,participant_json,created_by,
                 agent_id,task_detail,trigger_at,arranger_id,delegation_ref,dispatch_status,trigger_id,dispatch_skill_id,
                 dispatch_owner_id,dispatch_task_detail,lease_owner,lease_version,lease_until,creation_date,last_update_date)
                values ('a','c','t','app','activity',now(),now(),'[]','agent','agent',?,now(),'u','ref',
                 'DISPATCHING','trg','skill','u',?,'w',1,now()+interval '5 minutes',now(),now())
                """, "  original task\n", "  original task\n");
    }
}
