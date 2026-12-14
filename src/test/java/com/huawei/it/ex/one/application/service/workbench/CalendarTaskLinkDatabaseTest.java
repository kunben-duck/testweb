/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;

import com.huawei.it.ex.one.application.service.calendar.CalendarTaskLinks;
import com.huawei.it.ex.one.infrastructure.persistence.CalendarTaskLinkMapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.StringReader;

@EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
class CalendarTaskLinkDatabaseTest {
    private static final String VALID = "trg_0123456789abcdef0123456789abcdef";
    private static final String WRONG = "trg_fedcba9876543210fedcba9876543210";

    @Test
    void originalOwnerAndAgentDecideLinkEvenAfterHandoffAndWrongOwnershipNeverLeaksTaskId() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var workbench = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            workbench.jdbc.update("INSERT INTO fin_ex_wb_calendar_t VALUES ('cal','demo','finance','Tax','u-lin',now(),now())");
            activity(workbench.jdbc, "valid", VALID, "u-lin");
            activity(workbench.jdbc, "wrong", WRONG, "other-owner");
            workbench.app.getBean(WorkbenchTaskLedger.class).setCreationAudit(new CalendarTaskLinks(event -> { }));
            var creation = workbench.app.getBean(WorkbenchTaskCreation.class);
            var first = creation.create(workbench.request("01").put("channel", "EXTERNAL").put("requestId", VALID));
            String taskId = first.response().required("taskId").asText();
            creation.create(workbench.request("01").put("channel", "SCHEDULED").put("requestId", WRONG));
            workbench.jdbc.update("UPDATE fin_ex_wb_task_t SET owner_id='handoff', responsible_agent_id='next' WHERE task_id=?", taskId);
            var cfg = new Configuration(new Environment("calendar", new JdbcTransactionFactory(), pg.dataSource));
            var path = "mapper/persistence/CalendarTaskLinkMapper.opengauss.xml";
            new XMLMapperBuilder(new StringReader(WorkbenchMonthlyClosePostgresFixture.resource(path)), cfg,
                    path, cfg.getSqlFragments()).parse();
            try (var sql = new SqlSessionFactoryBuilder().build(cfg).openSession(true)) {
                var links = sql.getMapper(CalendarTaskLinkMapper.class);
                assertThat(links.reconcile(taskId)).isOne();
                assertThat(links.reconcile(taskId)).isZero();
                assertThat(links.reconcile(null)).isOne();
                assertThat(links.reconcile(null)).isZero();
            }
            assertThat(workbench.jdbc.queryForObject("SELECT task_id FROM fin_ex_wb_activity_t WHERE activity_id='valid'",
                    String.class)).isEqualTo(taskId);
            assertThat(workbench.jdbc.queryForMap("SELECT dispatch_status,task_id,error_code FROM fin_ex_wb_activity_t WHERE activity_id='wrong'"))
                    .containsEntry("dispatch_status", "FAILED").containsEntry("task_id", null)
                    .containsEntry("error_code", "TASK_OWNERSHIP_CONFLICT");
        }
    }

    private static void activity(JdbcTemplate db, String id, String trigger, String owner) {
        db.update("""
                INSERT INTO fin_ex_wb_activity_t (activity_id, calendar_id, tenant_id, app_id, name, start_time,
                    end_time, participant_json, created_by, agent_id, task_detail, trigger_at, dispatch_status,
                    trigger_id, dispatch_owner_id, dispatch_agent_id, session_id, run_id, creation_date, last_update_date)
                VALUES (?, 'cal','demo','finance','Tax',now(),now(),'[]','agent','close-lead','Query',now(),
                    'VERIFYING', ?, ?, 'close-lead', ?, ?, now(),now())
                """, id, trigger, owner, "session_" + id, "run_" + id);
    }
}
