/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;

import com.huawei.it.ex.one.application.integration.workbench.WorkbenchConversationRepository.*;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchConversationMapper;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchMapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Instant;
import java.util.List;

@EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
class WorkbenchConversationDatabaseTest {
    @Test
    void privateLinksControlsAndFirstReceiptUseRealOwnerAndRunRows() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture()) {
            var cfg = new Configuration(new Environment("chat", new JdbcTransactionFactory(), pg.dataSource));
            for (String mapper : List.of("WorkbenchConversationMapper", "WorkbenchMapper")) {
                String xml = "mapper/persistence/" + mapper + ".opengauss.xml";
                try (var stream = getClass().getClassLoader().getResourceAsStream(xml)) {
                    new XMLMapperBuilder(stream, cfg, xml, cfg.getSqlFragments()).parse();
                }
            }
            try (var sql = new SqlSessionFactoryBuilder().build(cfg).openSession(false);
                 var setup = sql.getConnection().createStatement()) {
                setup.execute("""
                        INSERT INTO fin_ex_wb_task_schema_t VALUES ('t','app','1','{}','doc',now(),now());
                        INSERT INTO fin_ex_wb_task_t
                          (task_id,tenant_id,owner_id,owner_name,creator_type,creator_id,creator_name,create_request_id,
                           channel,locale,app_id,app_name,title,status,responsible_agent_id,responsible_agent_name,
                           agent_execution_status,executing_agents_json,schema_version,creation_date,last_update_date)
                        VALUES ('T','t','u','Owner','USER','u','Owner','create','CHAT','zh','app','App','Task',
                                'PENDING','a','Agent','IDLE','[]','1',now(),now());
                        INSERT INTO fin_ex_wb_task_member_t VALUES ('T','t','m','Member',now(),now());
                        INSERT INTO fin_ex_chat_session_t VALUES ('S','t','u','ACTIVE'),('P','t','u','ACTIVE'),
                            ('M','t','m','ACTIVE'),('free','t','u','ACTIVE');
                        INSERT INTO fin_ex_wb_task_session_t VALUES ('S','T','t','u','SOURCE','create',now(),now());
                        INSERT INTO fin_ex_chat_run_t
                            (id,tenant_id,user_id,session_id,status,created_at,first_seq,user_message_id)
                        VALUES ('run','t','u','S','RUNNING',now() - interval '1 second',5,'msg'),
                            ('other-owner','t','m','S','RUNNING',now(),NULL,NULL),
                            ('other-tenant','other','u','S','RUNNING',now(),NULL,NULL),
                            ('personal','t','u','P','RUNNING',now(),NULL,NULL);
                        CREATE TABLE fin_ex_chat_event_t (run_id text,seq bigint,created_at timestamptz);
                        INSERT INTO fin_ex_chat_event_t VALUES ('run',5,'2026-11-30T01:00:00Z');
                        """);
                var db = sql.getMapper(WorkbenchConversationMapper.class);
                var when = Instant.parse("2026-11-30T01:00:00Z");
                assertThat(db.lockTask(new TaskKey("t","u","T"))).isEqualTo("T");
                assertThat(db.visibleTask(new TaskKey("t","m","T"))).isEqualTo(new Task("T","u","a","PENDING",1,1));
                assertThat(db.visibleTask(new TaskKey("t","outsider","T"))).isNull();
                assertThat(db.findLink(new SessionKey("t","u","free"))).isEqualTo(new Link("free",null,null));
                assertThat(db.findLink(new SessionKey("t","m","S"))).isNull();
                assertThat(db.sourceMatches(new ReferenceKey("S","run","T"))).isOne();
                db.insertPersonal(new NewLink("t","u","T","P","open",when));
                db.insertPersonal(new NewLink("t","m","T","M","open",when));
                var tasks = sql.getMapper(WorkbenchMapper.class);
                assertThat(tasks.activeSourceRun("T")).isEqualTo("run");
                setup.execute("""
                        UPDATE fin_ex_chat_run_t SET status='COMPLETED' WHERE id='run';
                        INSERT INTO fin_ex_chat_run_t (id,tenant_id,user_id,session_id,status,created_at)
                        VALUES ('next','t','u','S','RUNNING',now() + interval '1 minute');
                        """);
                sql.clearCache();
                assertThat(tasks.activeSourceRun("T")).isNull();
                assertThat(db.findOpen(new OpenKey("t","u","T","open"))).isEqualTo(new Link("P","T","PERSONAL"));
                assertThat(db.page(new PageKey("t","m","T",null,null,2)))
                        .containsExactly(new PageItem("M","T","PERSONAL",when));
                db.audit(new AuditWrite("audit","T","u","TASK","T","START","key","run","REQUESTED","{}",when));
                var prior = db.priorControl(new OpenKey("t","u","T","key"));
                assertThat(prior.runId()).isEqualTo("run");
                assertThat(db.runControl(new RunKey("t","u","S","run"))).isEqualTo(prior);
                assertThat(db.runControl(new RunKey("t","m","M","run"))).isNull();
                assertThat(db.firstEvent(new RunKey("t","u","S","run"))).isEqualTo(new Start(5,when,"msg"));
                try (var result = setup.executeQuery("select creation_date,last_update_date from fin_ex_wb_task_audit_t")) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getTimestamp(1).toInstant()).isEqualTo(when);
                    assertThat(result.getTimestamp(2).toInstant()).isEqualTo(when);
                }
                setup.execute("update fin_ex_chat_session_t set status='DELETED' where id='S'");
                assertThat(db.unlinkDeleted(new SessionKey("t","u","S"))).isOne();
                assertThat(db.sourceMatches(new ReferenceKey("S","run","T"))).isZero();
                assertThat(db.findLink(new SessionKey("t","u","S"))).isNull();
                sql.rollback(true);
            }
        }
    }
}
