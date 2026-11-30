/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchQueryMapper;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Disposable PostgreSQL compatibility check. All setup/data are rolled back. */
@EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
class WorkbenchQueryDatabaseTest {
    @Test
    void executesScopedKeysetQueriesWithTypedExtensionsAndNullSortValues() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture()) {
            verifyQueries(pg);
        }
    }

    private void verifyQueries(WorkbenchMonthlyClosePostgresFixture pg) throws Exception {
        var cfg = new Configuration(new Environment("query-test", new JdbcTransactionFactory(), pg.dataSource));
        String xml = "mapper/persistence/WorkbenchQueryMapper.opengauss.xml";
        try (var input = getClass().getClassLoader().getResourceAsStream(xml)) {
            new XMLMapperBuilder(input, cfg, xml, cfg.getSqlFragments()).parse();
        }
        var factory = new SqlSessionFactoryBuilder().build(cfg);
        try (var session = factory.openSession(false); var setup = session.getConnection().createStatement()) {
            try {
                setup.execute("""
                        INSERT INTO fin_ex_wb_task_schema_t VALUES
                        ('t','a','1','{"rank":{"type":"number","sort":true},"code":{"type":"text","search":true,"filter":true}}',
                         'catalog:a',now(),now()), ('t','b','1','{}','catalog:b',now(),now()), ('other','a','1','{}','catalog:a',now(),now())
                        """);
                setup.execute("""
                        INSERT INTO fin_ex_wb_task_t
                        (task_id,tenant_id,owner_id,owner_name,creator_type,creator_id,creator_name,create_request_id,
                         channel,locale,app_id,app_name,title,status,responsible_agent_id,responsible_agent_name,
                         agent_execution_status,executing_agents_json,schema_version,creation_date,last_update_date)
                        SELECT id,tenant,owner,'Owner','PRODUCT',app,'Product',id,'AGENT','zh',app,'SameAppName',id,st,
                               'internal-agent','Agent','IDLE','[]','1',now(),now() FROM (VALUES
                         ('t1','t','me','a','RUNNING'),('t2','t','x','a','RUNNING'),('t3','t','me','a','RUNNING'),
                         ('secret','t','x','a','RUNNING'),('other-tenant','other','me','a','RUNNING'),
                         ('other-app','t','me','b','RUNNING'),('pending','t','me','a','PENDING')) v(id,tenant,owner,app,st)
                        """);
                setup.execute("INSERT INTO fin_ex_wb_task_member_t VALUES ('t2','t','me','Member',now(),now())");
                setup.execute("UPDATE fin_ex_wb_task_t SET last_feed_seq = 2 WHERE task_id = 't2'");
                setup.execute("""
                        INSERT INTO fin_ex_wb_task_event_t
                        (task_id,task_version,feed_seq,source_event_id,payload_hash,changes_json,ack_json,creation_date,last_update_date)
                        VALUES ('t2',1,1,'create:r','hash','[]','{}',now(),now())
                        """);
                setup.execute("""
                        INSERT INTO fin_ex_wb_task_audit_t
                        (audit_id,task_id,actor_type,actor_id,object_type,object_id,action,source_id,outcome,
                         detail_json,creation_date,last_update_date)
                        VALUES ('01','t2','AGENT','internal-agent','TASK','t2','CREATE','r1','APPLIED','{}',now(),now()),
                               ('02','t2','USER','me','SESSION','mine','OPEN','r2','APPLIED','{}',now(),now()),
                               ('03','t2','USER','x','SESSION','private','OPEN','r3','APPLIED','{}',now(),now())
                        """);
                setup.execute("""
                        INSERT INTO fin_ex_wb_task_ext_value_t
                        (tenant_id,app_id,schema_version,task_id,field_key,text_value,number_value,creation_date,last_update_date)
                        VALUES ('t','a','1','t1','rank',NULL,10,now(),now()), ('t','a','1','t2','rank',NULL,2,now(),now()),
                               ('t','a','1','t1','code','literal%_match',NULL,now(),now()),
                               ('t','a','1','t2','code','literalXXmatch',NULL,now(),now())
                        """);
                var jdbc = session.getMapper(WorkbenchQueryMapper.class);
                var json = new WorkbenchTaskJson(new ObjectMapper());
                var properties = new WorkbenchProperties();
                properties.setSigningKey("s".repeat(32));
                var queries = new WorkbenchTaskQueries(jdbc, mock(WorkbenchPublicOutputReader.class),
                        json, new WorkbenchQueryCursor(json, properties));
                var me = new UserContext("t", "me", "Me");
                queries.checkStart(me, "t2", null, 0);
                assertThatThrownBy(() -> queries.checkStart(me, "t2", null, 1)).hasMessage("TASK_REFRESH_REQUIRED");
                var filters = new HashMap<>(Map.of("status", "RUNNING", "appId", "a", "sort", "rank"));
                List<String> all = new ArrayList<>();
                ObjectNode page;
                do {
                    page = queries.list(me, filters, 1);
                    page.path("items").forEach(item -> all.add(item.path("taskId").textValue()));
                    filters.put("cursor", page.path("nextCursor").textValue());
                } while (!page.path("nextCursor").isNull());
                assertThat(all).containsExactly("t2", "t1", "t3");
                assertThat(queries.list(me, Map.of("relation", "PARTICIPANT"), 50).path("items")).hasSize(1);
                assertThat(queries.list(me, Map.of("appId", "a", "search.code", "%_"), 50).at("/items/0/taskId").textValue())
                        .isEqualTo("t1");
                assertThat(queries.detail(me, "t2", null).toString()).doesNotContain("internal-agent");
                var logs = queries.logs(me, "t2", null, 1);
                assertThat(logs.at("/items/0/objectId").textValue()).isEqualTo("mine");
                var tail = queries.logs(me, "t2", logs.path("nextCursor").textValue(), 1);
                assertThat(tail.at("/items/0/actorName").textValue()).isEqualTo("Agent");
                assertThat(tail.path("nextCursor").isNull()).isTrue();
                assertThat(logs.toString() + tail).doesNotContain("private", "internal-agent", "detail_json");
                assertThatThrownBy(() -> queries.detail(me, "secret", null)).hasMessage("TASK_RESOURCE_NOT_FOUND");
                assertThatThrownBy(() -> queries.detail(me, "other-tenant", null)).hasMessage("TASK_RESOURCE_NOT_FOUND");
            } finally {
                session.rollback(true);
            }
        }
    }
}
