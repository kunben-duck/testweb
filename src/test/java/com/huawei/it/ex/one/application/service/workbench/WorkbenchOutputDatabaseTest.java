/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.CardBoundary;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchOutputMapper;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchQueryMapper;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.DomainAgentResponseNormalizer;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.WorkbenchOutputDisplayAdapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.StringReader;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;

@EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
class WorkbenchOutputDatabaseTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final WorkbenchTaskJson json = new WorkbenchTaskJson(mapper);
    private final UserContext owner = new UserContext("t", "owner", "owner");
    private final UserContext member = new UserContext("t", "member", "member");

    @Test
    void independentTransactionsLockOnlyTheirOwnStepAndKeepDurableRightsAfterExpiry() throws Exception {
        try (var fixture = new WorkbenchMonthlyClosePostgresFixture()) {
            var jdbc = new JdbcTemplate(fixture.dataSource);
            seed(jdbc);
            var factory = factory(fixture);
            lockCompatibility(factory);
            var first = body("op", "1");
            first.withArray("frames").addObject().put("content", "value");
            first.withArray("frames").addObject().put("type", "workbench.step_card").put("action", "UPSERT")
                    .put("cardId", "invoice").put("purpose", "SAAS").put("appId", "app")
                    .put("url", "https://app.example/bill?id=1").putArray("visibleUserIds").add("member");
            ObjectNode ack;
            try (var s = factory.openSession(false)) {
                ack = service(s).append("T", first);
                s.commit();
            }
            try (var s = factory.openSession(false)) {
                var outputs = service(s);
                var query = queries(s, outputs);
                assertThat(query.process(member, "T", "S", null, 10).toString()).contains("bill?id=1").doesNotContain("visibleUserIds");
                assertThat(query.process(owner, "T", "S", null, 10).toString()).doesNotContain("invoice", "https", "visibleUserIds");
                assertThat(outputs.parts(member, "T", "S2", List.of("op"))).isEmpty();
                assertThat(query.events(owner, "T", "S", 1, 1).at("/items/0/details/event")).isEqualTo(json.read(
                        "{\"kind\":\"STEP_OUTPUT\",\"outputSeq\":\"2\",\"refresh\":true}"));
                var remove = body("withdraw", "1");
                // The tombstone at 10 must win over the original at 2 even on an earlier operation page.
                for (int i = 0; i < 7; i++) remove.withArray("frames").addObject().put("content", "x");
                remove.withArray("frames").addObject().put("type", "workbench.step_card").put("cardId", "invoice")
                        .put("purpose", "SAAS").put("action", "REMOVE");
                outputs.append("T", remove);
                s.commit();
            }
            try (var s = factory.openSession(false)) {
                assertThat(s.getMapper(WorkbenchOutputMapper.class).prune(Instant.now().plusSeconds(200000))).isEqualTo(2);
                s.commit();
            }
            try (var s = factory.openSession(false)) {
                var outputs = service(s);
                assertThat(outputs.append("T", first)).isEqualTo(ack);
                var query = queries(s, outputs);
                var page = query.process(member, "T", "S", null, 1);
                assertThat(page.toString()).doesNotContain("bill?id=1", "invoice");
                String cursor = page.required("nextCursor").textValue();
                assertThat(cursor).isNotBlank();
                assertThat(query.process(member, "T", "S", cursor, 1).toString()).contains("REMOVE").doesNotContain("https");
                var db = s.getMapper(WorkbenchOutputMapper.class);
                assertThat(db.latestCard("T", "S2", "invoice")).isNull();
                assertThat(db.latestCard("T", "S", "unrelated")).isNull();
                assertThat(json.read(db.latestCard("T", "S", "invoice").payloadJson()).path("outputSeq").textValue()).isEqualTo("10");
                assertThatThrownBy(() -> query.events(member, "T", "S", 1, 1)).hasMessage("TASK_REFRESH_REQUIRED");
                s.rollback();
            }
            assertThat(jdbc.queryForObject("select last_feed_seq from fin_ex_wb_task_t where task_id='T'", Long.class)).isEqualTo(0L);
            assertThat(jdbc.queryForObject("select count(*) from fin_ex_wb_task_output_frame_t where ack_json is not null and events_json is null",
                    Long.class)).isEqualTo(2L);
        }
    }

    @Test
    void migrationRestoresHumanRoundsFromPartsAndPreservesReceiptsOnRerun() throws Exception {
        try (var fixture = new WorkbenchMonthlyClosePostgresFixture()) {
            var jdbc = new JdbcTemplate(fixture.dataSource);
            seed(jdbc);
            var factory = factory(fixture);
            var first = body("both-rounds", "1");
            var frames = first.withArray("frames");
            frames.add(human("round1", "First"));
            frames.add(human("round1", "Changed"));
            frames.addObject().put("type", "workbench.step_card").put("cardId", "check").put("purpose", "HUMAN")
                    .put("action", "REMOVE");
            frames.add(human("round2", "Second"));
            try (var session = factory.openSession(false)) {
                service(session).append("T", first);
                session.commit();
            }
            String records = "select * from fin_ex_wb_task_human_card_t order by first_output_seq";
            var online = jdbc.queryForList(records);
            assertThat(online).hasSize(2);
            assertThat(online.getFirst()).containsEntry("first_output_seq", 1L).containsEntry("last_output_seq", 3L)
                    .containsEntry("action", "REMOVE").containsEntry("title", "Changed").containsEntry("receipt_id", null);
            assertThat(online.getLast()).containsEntry("wait_event_id", "round2").containsEntry("last_output_seq", 4L);
            jdbc.execute("drop table fin_ex_wb_task_card_msg_t");
            jdbc.execute("drop table fin_ex_wb_task_human_card_t");
            jdbc.execute("update fin_ex_wb_task_output_frame_t set events_json=null");
            String upgrade = WorkbenchMonthlyClosePostgresFixture.postgresMapper(
                    WorkbenchMonthlyClosePostgresFixture.resource("db/workbench/incremental-20261207-workbench-human-cards.sql"))
                    .replace("NVARCHAR2(", "VARCHAR(");
            jdbc.execute(upgrade);
            String renderUrlUpgrade = WorkbenchMonthlyClosePostgresFixture.resource(
                    "db/workbench/incremental-20261208-workbench-human-card-url.sql");
            jdbc.execute(renderUrlUpgrade);
            String resultDataUpgrade = WorkbenchMonthlyClosePostgresFixture.resource(
                    "db/workbench/incremental-20261209-workbench-card-result-data.sql");
            jdbc.execute(resultDataUpgrade);
            String messageUpgrade = WorkbenchMonthlyClosePostgresFixture.resource(
                    "db/workbench/incremental-20261222-workbench-card-message.sql").replace("NVARCHAR2(", "VARCHAR(");
            jdbc.execute(messageUpgrade);
            assertThat(jdbc.queryForList("SELECT message_id FROM fin_ex_wb_task_card_msg_t")).isEmpty();
            var rebuilt = jdbc.queryForList(records);
            assertThat(rebuilt).hasSize(2);
            for (int i = 0; i < rebuilt.size(); i++) {
                var row = rebuilt.get(i);
                assertThat(row).containsEntry("receipt_id", null).containsEntry("card_url", null)
                        .containsEntry("result_data_json", null);
                assertThat(json.read((String)row.get("data_json"))).isEqualTo(json.read((String)online.get(i).get("data_json")));
                assertThat(json.parse((String)row.get("visible_users_json")))
                        .isEqualTo(json.parse((String)online.get(i).get("visible_users_json")));
                var unchanged = new HashMap<>(online.get(i));
                unchanged.remove("data_json");
                unchanged.remove("visible_users_json");
                assertThat(row).containsAllEntriesOf(unchanged);
            }
            jdbc.update("update fin_ex_wb_task_human_card_t set receipt_id='R', receipt_event_id='E', receipt_hash='hash', "
                    + "result_summary='approved', result_data_json=? where wait_event_id='round1'", "{\"approved\":true}");
            jdbc.update("update fin_ex_wb_task_human_card_t set card_url=? where wait_event_id='round2'",
                    "https://finance.example.invalid/cards/review");
            var withReceipt = jdbc.queryForList(records);
            jdbc.execute(upgrade);
            jdbc.execute(renderUrlUpgrade);
            jdbc.execute(resultDataUpgrade);
            jdbc.execute(messageUpgrade);
            assertThat(jdbc.queryForList(records)).isEqualTo(withReceipt);
            // A still-running old writer can revise the same card after a new instance records a receipt.
            // Backfill must honor narrower access while freezing the already handled display snapshot.
            jdbc.update("""
                    insert into fin_ex_wb_task_op_part_t
                    select task_id,operation_id,100,part_type,source_type,content_text,'Late',status,channel,display_hint,visible,
                           cast(cast(payload_json as jsonb) || '{"outputSeq":"20","title":"Late","visibleUserIds":["owner"]}'::jsonb as text),
                           now(),now() from fin_ex_wb_task_op_part_t
                    where task_id='T' and operation_id='both-rounds' and part_order=1
                    """);
            jdbc.execute(upgrade);
            var handled = jdbc.queryForList(records).getFirst();
            assertThat(handled).containsEntry("receipt_id", "R").containsEntry("title", "Changed")
                    .containsEntry("last_output_seq", 20L).containsEntry("visible_users_json", "[]");
        }
    }

    private ObjectNode human(String wait, String title) {
        var card = json.object().put("type", "workbench.step_card").put("cardId", "check").put("purpose", "HUMAN")
                .put("action", "UPSERT").put("appId", "app").put("title", title).put("waitEventId", wait)
                .put("cardType", "confirm");
        card.putArray("visibleUserIds").add("member");
        card.putObject("data").put("caseId", title);
        return card;
    }

    @Test
    void oneBoundaryRowResolvesMixedBatchesWaitExitReentryAndOnlyActualStepGrantChanges() throws Exception {
        try (var fixture = new WorkbenchMonthlyClosePostgresFixture()) {
            var jdbc = new JdbcTemplate(fixture.dataSource);
            seed(jdbc);
            var factory = factory(fixture);
            jdbc.update("""
                    insert into fin_ex_wb_task_event_t
                      (task_id,task_version,feed_seq,source_event_id,payload_hash,changes_json,ack_json,creation_date,last_update_date)
                    select 'T',v,v,'event-' || v,'hash','[{"type":"step.updated","objectId":"S2","executorsChanged":true}]',
                           '{}',now(),now() from generate_series(1,400) v
                    """);
            assertThat(boundary(factory)).isEqualTo(new CardBoundary(null, 0));
            String enter = """
                    {"type":"step.updated","objectId":"S","data":{"status":"WAITING_HUMAN","waitEventId":"%s"}}
                    """;
            String leave = """
                    {"type":"step.upsert","objectId":"S","data":{"status":"RUNNING"}}
                    """;
            event(jdbc, 401, "wait", enter.formatted("wait"));
            event(jdbc, 402, "note", """
                    {"type":"step.updated","objectId":"S","refresh":true},
                    {"type":"group.upsert","objectId":"S","executorsChanged":true},
                    {"type":"step.upsert","objectId":"S","executorsChanged":"true","data":{"status":"WAITING_HUMAN"}},
                    {"type":"step.updated","objectId":"S","data":{"status":"WAITING_HUMAN","waitEventId":"other"}}
                    """);
            assertThat(boundary(factory)).isEqualTo(new CardBoundary("wait", 0));
            event(jdbc, 403, "grant", """
                    {"type":"step.upsert","objectId":"S","executorsChanged":true,"data":{"title":"new title"}}
                    """);
            assertThat(boundary(factory)).isEqualTo(new CardBoundary("wait", 403));
            event(jdbc, 404, "closed", enter.formatted("closed") + "," + leave);
            assertThat(boundary(factory)).isEqualTo(new CardBoundary(null, 403));
            event(jdbc, 405, "again", leave + "," + enter.formatted("again"));
            event(jdbc, 406, "regrant", """
                    {"type":"step.updated","objectId":"S","executorsChanged":true,"data":{"status":"WAITING_HUMAN"}}
                    """);
            assertThat(boundary(factory)).isEqualTo(new CardBoundary("again", 406));
        }
    }

    private CardBoundary boundary(SqlSessionFactory factory) {
        try (var s = factory.openSession(false)) {
            return s.getMapper(WorkbenchOutputMapper.class).cardBoundary("T", "S");
        }
    }

    private void event(JdbcTemplate jdbc, int version, String id, String changes) {
        jdbc.update("""
                insert into fin_ex_wb_task_event_t
                  (task_id,task_version,feed_seq,source_event_id,payload_hash,changes_json,ack_json,creation_date,last_update_date)
                values ('T',?,?,?,'hash',?,'{}',now(),now())
                """, version, version, id, "[" + changes + "]");
    }

    private SqlSessionFactory factory(WorkbenchMonthlyClosePostgresFixture fixture) throws Exception {
        var cfg = new Configuration(new Environment("output", new JdbcTransactionFactory(), fixture.dataSource));
        for (String name : List.of("WorkbenchOutputMapper", "WorkbenchQueryMapper")) {
            String path = "mapper/persistence/" + name + ".opengauss.xml";
            String xml = WorkbenchMonthlyClosePostgresFixture.postgresMapper(WorkbenchMonthlyClosePostgresFixture.resource(path));
            new XMLMapperBuilder(new StringReader(xml), cfg, path, cfg.getSqlFragments()).parse();
        }
        return new SqlSessionFactoryBuilder().build(cfg);
    }

    private void lockCompatibility(SqlSessionFactory factory) throws Exception {
        try (var a = factory.openSession(false)) {
            var db = a.getMapper(WorkbenchOutputMapper.class);
            db.lockTask("T", false);
            db.lockStep("T", "S");
            for (String target : List.of("S2", "S", "TASK")) {
                try (var b = factory.openSession(false); var st = b.getConnection().createStatement()) {
                    st.execute("SET LOCAL lock_timeout TO '300ms'");
                    var other = b.getMapper(WorkbenchOutputMapper.class);
                    if ("TASK".equals(target)) {
                        assertThatThrownBy(() -> other.lockTask("T", true)).hasStackTraceContaining("lock timeout");
                    } else {
                        assertThat(other.lockTask("T", false)).isNotNull();
                        if ("S2".equals(target)) assertThat(other.lockStep("T", target)).isNotNull();
                        else assertThatThrownBy(() -> other.lockStep("T", target)).hasStackTraceContaining("lock timeout");
                    }
                    b.rollback(true);
                }
            }
            a.rollback(true);
        }
    }

    private WorkbenchTaskOutputs service(SqlSession session) {
        var db = session.getMapper(WorkbenchOutputMapper.class);
        var display = new WorkbenchOutputDisplayAdapter(mapper, json, new DomainAgentResponseNormalizer(mapper));
        return new WorkbenchTaskOutputs(db, db, display, json, new WorkbenchProperties(), mock(WorkbenchTaskSignals.class));
    }

    private WorkbenchTaskQueries queries(SqlSession session, WorkbenchTaskOutputs output) {
        var config = new WorkbenchProperties();
        config.setSigningKey("test-key".repeat(5));
        return new WorkbenchTaskQueries(session.getMapper(WorkbenchQueryMapper.class), output, json, new WorkbenchQueryCursor(json, config));
    }

    private ObjectNode body(String op, String first) {
        return json.object().put("kind", "OUTPUT_FRAMES").put("scope", "STEP").put("stepId", "S").put("agentId", "A")
                .put("assignmentVersion", "1").put("operationId", op).put("firstFrameNo", first);
    }

    private static void seed(JdbcTemplate db) {
        db.update("""
                insert into fin_ex_wb_task_schema_t (tenant_id,app_id,schema_version,definition_json,semantic_doc_ref,creation_date,last_update_date)
                values ('t','app','1','{}','fixture',now(),now())
                """);
        db.update("""
                insert into fin_ex_wb_task_t (task_id,tenant_id,owner_id,owner_name,creator_type,creator_id,creator_name,
                  create_request_id,channel,locale,app_id,app_name,title,status,responsible_agent_id,responsible_agent_name,
                  agent_execution_status,executing_agents_json,schema_version,creation_date,last_update_date)
                values ('T','t','owner','Owner','PRODUCT','app','App','create','AGENT','zh','app','App','Task','RUNNING',
                        'A','Agent','BUSY','[]','1',now(),now())
                """);
        db.update("insert into fin_ex_wb_task_member_t values ('T','t','member','Member',now(),now())");
        for (String id : List.of("S", "S2")) db.update("""
                insert into fin_ex_wb_task_step_t (task_id,step_id,title,sort_order,status,executing_agents_json,
                  executor_assignment_version,creation_date,last_update_date)
                values ('T',?,'Step',1,'RUNNING','[{"id":"A","name":"Agent"}]',1,now(),now())
                """, id);
    }
}
