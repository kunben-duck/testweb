/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.integration.notification.UserNotificationPublisher;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputDisplay;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchMapper;
import com.huawei.it.ex.one.infrastructure.persistence.WorkbenchOutputMapper;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import java.sql.Connection;

/** Shares the monthly acceptance suite's opt-in and throwaway PG16 container; never takes a JDBC URL. */
@EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkbenchWriteTransactionTest {
    private static final String START = """
            {"type":"task.updated","data":{"status":"RUNNING"}}""";
    private static final String STEP = """
            {"type":"step.upsert","data":{"stepId":"s1","title":"Review","sortOrder":1,"status":"RUNNING"}}""";
    private static final String TERMINATE = """
            {"type":"task.updated","data":{"status":"TERMINATED"}}""";
    private final WorkbenchTaskJson json = new WorkbenchTaskJson(new ObjectMapper());
    private WorkbenchMonthlyClosePostgresFixture pg;
    private SqlSessionFactory sessions;
    private JdbcTemplate jdbc;

    @BeforeAll
    void start() throws Exception {
        pg = new WorkbenchMonthlyClosePostgresFixture();
        jdbc = new JdbcTemplate(pg.dataSource);
        jdbc.update("INSERT INTO fin_ex_wb_task_schema_t VALUES ('demo','finance','1','{}','catalog:1',now(),now())");
        var config = new Configuration(new Environment("race", new JdbcTransactionFactory(), pg.dataSource));
        config.setMapUnderscoreToCamelCase(true);
        for (Class<?> mapper : List.of(WorkbenchMapper.class, WorkbenchOutputMapper.class)) {
            String resource = "mapper/persistence/" + mapper.getSimpleName() + ".opengauss.xml";
            String xml = WorkbenchMonthlyClosePostgresFixture.postgresMapper(WorkbenchMonthlyClosePostgresFixture.resource(resource));
            try (var input = new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))) {
                new XMLMapperBuilder(input, config, resource, config.getSqlFragments()).parse();
            }
        }
        sessions = new SqlSessionFactoryBuilder().build(config);
    }

    @AfterAll
    void stop() throws Exception {
        if (pg != null) pg.close();
    }

    @Test
    void concurrentProductCreateReturnsOneTaskAndOriginalReceipt() throws Exception {
        concurrentCreate(createBody(uuid()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sessionId", "taskCreationContext"})
    void concurrentChatCreateRereadsReceiptAfterWaitingForSourceSession(String sourceField) throws Exception {
        String sessionId = uuid();
        jdbc.update("INSERT INTO fin_ex_chat_session_t(id,tenant_id,user_id,status) VALUES (?,'demo','owner','ACTIVE')", sessionId);
        concurrentCreate(chatBody(uuid()).put(sourceField, sessionId));
    }

    private void concurrentCreate(ObjectNode body) throws Exception {
        String request = body.required("requestId").asText();
        try (var winner = sessions.openSession(false)) {
            var first = services(winner).creation.create(body);
            var retry = contend(winner, s -> services(s).creation.create(body.deepCopy()));
            assertThat(first.created()).isTrue();
            assertThat(retry.created()).isFalse();
            assertThat(retry.response()).isEqualTo(first.response());
            String id = first.response().path("taskId").textValue();
            assertThat(value("SELECT count(*) FROM fin_ex_wb_task_t WHERE create_request_id=?", request)).isEqualTo("1");
            assertLedger(id, 1);
            boolean chat = "CHAT".equals(body.required("channel").asText());
            assertThat(value("SELECT count(*) FROM fin_ex_wb_task_session_t WHERE task_id=?", id)).isEqualTo(chat ? "1" : "0");
        }
    }

    @Test
    void directChatCreateUsesTheOwnedSessionForTenantAndCanOnlyBindItOnce() {
        String request = uuid();
        String session = uuid();
        String otherSession = uuid();
        var body = chatBody(request).put("sessionId", session);
        jdbc.update("INSERT INTO fin_ex_chat_session_t(id,tenant_id,user_id,status) VALUES "
                + "(?,'session-tenant','owner','ACTIVE'),(?,'session-tenant','owner','ACTIVE')", session, otherSession);

        var first = tx(s -> services(s).creation.create(body));
        String id = first.response().required("taskId").asText();
        assertThat(first.created()).isTrue();
        assertThat(value("SELECT tenant_id FROM fin_ex_wb_task_t WHERE task_id=?", id)).isEqualTo("session-tenant");
        assertThat(jdbc.queryForMap("SELECT session_id, tenant_id, user_id, relation_type FROM fin_ex_wb_task_session_t WHERE task_id=?", id))
                .containsEntry("session_id", session).containsEntry("tenant_id", "session-tenant")
                .containsEntry("user_id", "owner").containsEntry("relation_type", "SOURCE");

        var retry = body.deepCopy().put("tenantId", "session-tenant").put("taskCreationContext", "expired");
        var replay = tx(s -> services(s).creation.create(retry));
        assertThat(replay.created()).isFalse();
        assertThat(replay.response()).isEqualTo(first.response());
        assertThatThrownBy(() -> tx(s -> services(s).creation.create(body.deepCopy().put("sessionId", otherSession))))
                .hasMessage("CREATE_KEY_CONFLICT");
        assertThatThrownBy(() -> tx(s -> services(s).creation.create(body.deepCopy().put("requestId", uuid()))))
                .hasMessage("SESSION_ALREADY_LINKED");
    }

    @ParameterizedTest
    @CsvSource({"sessionId,false,false", "sessionId,true,false", "sessionId,false,true",
            "taskCreationContext,false,false", "taskCreationContext,true,false", "taskCreationContext,false,true"})
    void chatCanOmitEitherIdentity(String source, boolean owner, boolean creator) {
        String session = uuid();
        jdbc.update("INSERT INTO fin_ex_chat_session_t(id,tenant_id,user_id,status) VALUES (?,'demo','owner','ACTIVE')", session);
        var body = chatBody(uuid()).put(source, session);
        if (!owner) body.remove("owner");
        if (!creator) body.remove("creator");
        var first = tx(s -> services(s).creation.create(body));
        String taskId = first.response().required("taskId").asText();
        String name = owner || creator ? "Owner" : "owner";
        assertThat(jdbc.queryForMap("SELECT owner_id,owner_name,creator_type,creator_id,creator_name "
                        + "FROM fin_ex_wb_task_t WHERE task_id=?", taskId))
                .containsEntry("owner_id", "owner").containsEntry("owner_name", name)
                .containsEntry("creator_type", "USER").containsEntry("creator_id", "owner").containsEntry("creator_name", name);
        assertThat(value("SELECT user_id FROM fin_ex_wb_task_session_t WHERE task_id=?", taskId)).isEqualTo("owner");
        var retry = tx(s -> services(s).creation.create(body));
        assertThat(retry.created()).isFalse();
        assertThat(retry.response()).isEqualTo(first.response());
    }

    @Test
    void directChatCreateRejectsMissingDeletedForeignOrTenantMismatchedSourcesWithoutWritingATask() {
        String request = uuid();
        String session = uuid();
        var body = chatBody(request).put("sessionId", session);
        assertThatThrownBy(() -> tx(s -> services(s).creation.create(body))).hasMessage("TASK_RESOURCE_NOT_FOUND");
        jdbc.update("INSERT INTO fin_ex_chat_session_t(id,tenant_id,user_id,status) VALUES (?,'session-tenant','other','ACTIVE')", session);
        assertThatThrownBy(() -> tx(s -> services(s).creation.create(body))).hasMessage("TASK_RESOURCE_NOT_FOUND");
        for (String omitted : List.of("owner", "creator")) {
            var partial = body.deepCopy();
            partial.remove(omitted);
            assertThatThrownBy(() -> tx(s -> services(s).creation.create(partial))).hasMessage("TASK_RESOURCE_NOT_FOUND");
        }
        body.remove(List.of("owner", "creator"));
        jdbc.update("UPDATE fin_ex_chat_session_t SET user_id='owner',status='DELETED' WHERE id=?", session);
        assertThatThrownBy(() -> tx(s -> services(s).creation.create(body))).hasMessage("TASK_RESOURCE_NOT_FOUND");
        jdbc.update("UPDATE fin_ex_chat_session_t SET status='ACTIVE' WHERE id=?", session);
        assertThatThrownBy(() -> tx(s -> services(s).creation.create(body.deepCopy().put("tenantId", "other-tenant"))))
                .hasMessage("TASK_ACCESS_DENIED");
        assertThat(value("SELECT count(*) FROM fin_ex_wb_task_t WHERE create_request_id=?", request)).isEqualTo("0");
        assertThat(value("SELECT count(*) FROM fin_ex_wb_task_session_t WHERE session_id=?", session)).isEqualTo("0");
    }

    @Test
    void twoBatchesAtTheSameVersionOnlyCommitOneEventAndOneFeedPosition() throws Exception {
        String id = createId();
        var a = batch("first", 1, START);
        var b = batch("second", 1, START);
        try (var winner = sessions.openSession(false)) {
            var ack = services(winner).state.sync(id, a);
            var code = contend(winner, s -> {
                assertThatThrownBy(() -> services(s).state.sync(id, b)).hasMessage("STALE_TASK_VERSION");
                s.rollback(true);
                return services(s).state.sync(id, a);
            });
            assertThat(code).isEqualTo(ack);
        }
        assertLedger(id, 2);
    }

    @Test
    void invalidFinalPlanRollsBackEarlierWritesAndKeepsTheRejectedEventIdReusable() throws Exception {
        String id = createId();
        String group = """
                {"type":"group.upsert","data":{"groupId":"g","title":"Group","sortOrder":1}}""";
        String inGroup = STEP.replace("\"sortOrder\":1", "\"sortOrder\":1,\"groupId\":\"g\"");
        assertThatThrownBy(() -> sync(id, batch("plan", 1, group, inGroup,
                "{\"type\":\"group.removed\",\"data\":{\"groupId\":\"g\"}}"))).hasMessage("GROUP_NOT_EMPTY");
        assertThat(value("SELECT count(*) FROM fin_ex_wb_task_group_t WHERE task_id=?", id)).isEqualTo("0");
        assertThat(value("SELECT count(*) FROM fin_ex_wb_task_step_t WHERE task_id=?", id)).isEqualTo("0");
        assertLedger(id, 1);
        sync(id, batch("plan", 1, group, inGroup));
        assertLedger(id, 2);
    }

    @Test
    void terminationDoesNotAdvanceAnAlreadyChangedStepTwice() throws Exception {
        String id = runningStep();
        sync(id, batch("stop", 2, "{\"type\":\"step.updated\",\"data\":{\"stepId\":\"s1\",\"summary\":\"partial\"}}",
                TERMINATE));
        assertLedger(id, 3);
        assertThat(value("SELECT status FROM fin_ex_wb_task_step_t WHERE task_id=?", id)).isEqualTo("TERMINATED");
        assertThat(value("SELECT step_version FROM fin_ex_wb_task_step_t WHERE task_id=?", id)).isEqualTo("2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "TERMINATED"})
    void stoppingOneStepSealsOnlyItsOperation(String status) throws Exception {
        String id = createId();
        sync(id, batch("start", 1, START, STEP, STEP.replace("s1", "s2")));
        var s1 = frame("s1", "first", 1, false);
        var firstAck = tx(s -> output(s, id, s1));
        tx(s -> output(s, id, frame("s2", "parallel", 1, false)));
        tx(s -> output(s, id, frame(null, "planning", 1, false)));
        sync(id, batch("stop-step", 2, stepStatus(status)));
        assertThat(opState(id, "first")).isEqualTo("INTERRUPTED:1");
        assertThat(opState(id, "parallel")).isEqualTo("RUNNING:1");
        assertThat(opState(id, "planning")).isEqualTo("RUNNING:1");
        assertThat(value("SELECT status FROM fin_ex_wb_task_t WHERE task_id=?", id)).isEqualTo("RUNNING");
        if ("FAILED".equals(status)) {
            sync(id, batch("retry", 3, stepStatus("RUNNING")));
            assertRetryRequiresNewOperation(id, "s1", s1, firstAck);
        } else {
            assertThatThrownBy(() -> tx(s -> output(s, id, frame("s1", "first", 2, true))))
                    .hasMessage("OPERATION_CLOSED");
        }
        tx(s -> output(s, id, frame("s2", "parallel", 2, true)));
        assertThat(opState(id, "parallel")).isEqualTo("COMPLETED:2");
    }

    @Test
    void failedTaskSealsTaskAndStepWorkAndRecoveryRequiresANewOperation() throws Exception {
        String id = runningStep();
        var first = frame(null, "first", 1, false);
        var ack = tx(s -> output(s, id, first));
        tx(s -> output(s, id, frame("s1", "step-op", 1, false)));
        sync(id, batch("fail", 2, START.replace("RUNNING", "FAILED")));
        assertThat(opState(id, "first")).isEqualTo("INTERRUPTED:1");
        assertThat(opState(id, "step-op")).isEqualTo("INTERRUPTED:1");
        sync(id, batch("recover", 3, START));
        assertRetryRequiresNewOperation(id, null, first, ack);
        assertThatThrownBy(() -> tx(s -> output(s, id, frame("s1", "step-op", 2, true))))
                .hasMessage("OPERATION_CLOSED");
    }

    private void assertRetryRequiresNewOperation(String id, String step, ObjectNode firstBatch, ObjectNode originalAck) {
        ObjectNode replay = tx(s -> output(s, id, firstBatch));
        assertThat(replay).isEqualTo(originalAck);
        assertThatThrownBy(() -> tx(s -> output(s, id, frame(step, "first", 2, true)))).hasMessage("OPERATION_CLOSED");
        assertThat(opState(id, "first")).isEqualTo("INTERRUPTED:1");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fin_ex_wb_task_output_frame_t WHERE task_id=? AND operation_id=?",
                Integer.class, id, "first")).isEqualTo(1);
        tx(s -> output(s, id, frame(step, "retry-op", 1, true)));
        assertThat(opState(id, "retry-op")).isEqualTo("COMPLETED:1");
    }

    private String opState(String id, String op) {
        return jdbc.queryForObject("SELECT status || ':' || last_frame_no FROM fin_ex_wb_task_operation_t "
                + "WHERE task_id=? AND operation_id=?", String.class, id, op);
    }

    private String stepStatus(String status) {
        return "{\"type\":\"step.updated\",\"data\":{\"stepId\":\"s1\",\"status\":\"" + status + "\"}}";
    }

    @Test
    void committedTailSurvivesConcurrentTermination() throws Exception {
        String id = runningStep();
        openOperation(id);
        try (var winner = sessions.openSession(false)) {
            var ack = tail(winner, id);
            contend(winner, s -> services(s).state.sync(id, batch("stop", 2, TERMINATE)));
            assertThat(ack.path("lastAcceptedFrameNo").asText()).isEqualTo("2");
        }
        assertLedger(id, 3);
        assertThat(value("SELECT status FROM fin_ex_wb_task_operation_t WHERE task_id=?", id)).isEqualTo("COMPLETED");
        assertThat(value("SELECT count(*) FROM fin_ex_wb_task_output_frame_t WHERE task_id=?", id)).isEqualTo("1");
    }

    @Test
    void committedTerminationRejectsWaitingTailWithoutAdvancingItsCursor() throws Exception {
        String id = runningStep();
        openOperation(id);
        try (var winner = sessions.openSession(false)) {
            services(winner).state.sync(id, batch("stop", 2, TERMINATE));
            contend(winner, s -> {
                assertThatThrownBy(() -> tail(s, id)).hasMessage("OPERATION_CLOSED");
                s.rollback(true);
                return null;
            });
        }
        assertLedger(id, 3);
        assertThat(value("SELECT status FROM fin_ex_wb_task_operation_t WHERE task_id=?", id)).isEqualTo("INTERRUPTED");
        assertThat(value("SELECT last_frame_no FROM fin_ex_wb_task_operation_t WHERE task_id=?", id)).isEqualTo("1");
        assertThat(value("SELECT count(*) FROM fin_ex_wb_task_output_frame_t WHERE task_id=?", id)).isEqualTo("0");
    }

    @Test
    void mixedPublicPatchIncludesEveryChangedPublicValueOrRequiresRefresh() throws Exception {
        String id = createId();
        String end = "2026-11-30T23:59";
        sync(id, batch("edit", 1, """
                {"type":"task.updated","data":{"title":"Corrected","plannedEnd":"2026-11-30T23:59"}}"""));
        assertThat(value("SELECT to_char(plan_end_at AT TIME ZONE 'Asia/Shanghai','YYYY-MM-DD HH24:MI') "
                + "FROM fin_ex_wb_task_t WHERE task_id=?", id)).isEqualTo("2026-11-30 23:59");
        var notice = json.parse(value("SELECT changes_json FROM fin_ex_wb_task_event_t WHERE task_id=? AND task_version=2", id)).get(0);
        if (!notice.path("refresh").asBoolean()) {
            assertThat(notice.at("/data/title").asText()).isEqualTo("Corrected");
            assertThat(notice.at("/data/plannedEnd").asText()).as("persisted notice: %s", notice).isEqualTo(end);
        }
    }

    @Test
    void equivalentJsonNumbersReplayTheCreationReceipt() {
        var first = createBody(uuid());
        first.putObject("taskContext").put("amount", 1);
        var retry = first.deepCopy();
        retry.withObject("/taskContext").put("amount", 1.0);
        var initial = tx(s -> services(s).creation.create(first));
        var replay = tx(s -> services(s).creation.create(retry));
        assertThat(replay.created()).isFalse();
        assertThat(replay.response()).isEqualTo(initial.response());
    }

    private void openOperation(String id) throws Exception {
        jdbc.update("""
                INSERT INTO fin_ex_wb_task_operation_t
                (task_id,operation_id,scope,step_id,agent_id,assignment_version,status,last_frame_no,
                checkpoint_json,started_at,creation_date,last_update_date)
                VALUES (?,'op','STEP','s1','lead',1,'RUNNING',1,'{}',now(),now(),now())
                """, id);
    }

    private ObjectNode tail(SqlSession session, String id) {
        return output(session, id, frame("s1", "op", 2, true));
    }

    private ObjectNode frame(String step, String op, int first, boolean tail) {
        var body = json.object().put("kind", "OUTPUT_FRAMES").put("agentId", "lead").put("assignmentVersion", "1")
                .put("scope", step == null ? "TASK" : "STEP").put("operationId", op).put("firstFrameNo", String.valueOf(first));
        if (step != null) body.put("stepId", step);
        body.putArray("frames").addObject().put("type", tail ? "end" : "heartbeat");
        return body;
    }

    private ObjectNode output(SqlSession session, String id, ObjectNode body) {
        return outputs(session).append(id, body);
    }

    private WorkbenchTaskOutputs outputs(SqlSession session) {
        var mapper = session.getMapper(WorkbenchOutputMapper.class);
        WorkbenchOutputDisplay display = (op, checkpoint, frames, watermark, now, cards) -> {
            boolean finished = "end".equals(frames.get(0).path("type").asText());
            var events = json.array();
            if (finished) events.addObject().put("type", "message.completed");
            return new WorkbenchOutputDisplay.Display("result", "{}", finished, List.of(), events);
        };
        return new WorkbenchTaskOutputs(mapper, mapper, display, json, new WorkbenchProperties(),
                mock(WorkbenchTaskSignals.class));
    }

    // The winner has written but not committed. Observe the exact server-side wait edge before releasing it.
    private <T> T contend(SqlSession winner, Function<SqlSession, T> competingCall) throws Exception {
        int holder = pid(winner.getConnection());
        var worker = Executors.newSingleThreadExecutor();
        var waiting = new java.util.concurrent.CompletableFuture<Integer>();
        try {
            var result = worker.submit(() -> {
                try (var other = sessions.openSession(false)) {
                    waiting.complete(pid(other.getConnection()));
                    var response = competingCall.apply(other);
                    other.commit(true);
                    return response;
                }
            });
            int waiter = waiting.get(5, TimeUnit.SECONDS);
            try (var observer = pg.dataSource.getConnection();
                    var locks = observer.prepareStatement("SELECT ? = ANY(pg_blocking_pids(?))")) {
                locks.setInt(1, holder);
                locks.setInt(2, waiter);
                for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(7); ; ) {
                    try (var rows = locks.executeQuery()) {
                        rows.next();
                        if (rows.getBoolean(1)) break;
                    }
                    if (result.isDone()) throw new AssertionError("No observed contention: " + result.get());
                    if (System.nanoTime() >= end) throw new AssertionError("Timed out observing expected row/unique-key lock");
                    Thread.sleep(10);
                }
            }
            winner.commit(true);
            return result.get(7, TimeUnit.SECONDS);
        } finally {
            winner.rollback(true);
            worker.shutdownNow();
            worker.awaitTermination(16, TimeUnit.SECONDS);
        }
    }

    private static int pid(Connection connection) throws Exception {
        try (var stmt = connection.createStatement(); var rows = stmt.executeQuery("SELECT pg_backend_pid()")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private String runningStep() {
        String id = createId();
        sync(id, batch("start", 1, START, STEP));
        return id;
    }

    @Test
    void completionDetailsRollBackWithTheBatchAndCannotBeOverwrittenAfterCommit() {
        String id = runningStep();
        String finish = """
                {"type":"step.upsert","data":{"stepId":"s1","status":"COMPLETED","summary":"Done",
                 "resultUrl":"https://finance.example/reports/J17","executionDetails":[{"title":"Check"},{"title":"Post","result":"J17"}]}}""";
        String query = "SELECT execution_details_json FROM fin_ex_wb_task_step_t WHERE task_id=?";
        String linkQuery = "SELECT result_url FROM fin_ex_wb_task_step_t WHERE task_id=?";
        String invalid = "{\"type\":\"group.removed\",\"data\":{\"groupId\":\"missing\"}}";
        assertThatThrownBy(() -> sync(id, batch("finish", 2, finish, invalid))).hasMessage("TASK_RESOURCE_NOT_FOUND");
        assertThat(value(query, id)).isNull();
        assertThat(value(linkQuery, id)).isNull();
        assertThat(value("SELECT status FROM fin_ex_wb_task_step_t WHERE task_id=?", id)).isEqualTo("RUNNING");
        sync(id, batch("finish", 2, finish));
        sync(id, batch("finish", 2, finish));
        assertThatThrownBy(() -> sync(id, batch("finish", 2, finish.replace("/reports/J17", "/reports/other"))))
                .hasMessage("EVENT_CONFLICT");
        assertThatThrownBy(() -> sync(id, batch("amend", 3, finish.replace("J17", "J18"))))
                .hasMessage("EXECUTION_DETAILS_NOT_AT_COMPLETION");
        sync(id, batch("rename", 3, "{\"type\":\"step.updated\",\"data\":{\"stepId\":\"s1\",\"title\":\"Archived\"}}"));
        assertThat(json.parse(value(query, id))).isEqualTo(json.read(finish).at("/data/executionDetails"));
        assertThat(value(linkQuery, id)).isEqualTo("https://finance.example/reports/J17");
        String legacy = runningStep();
        sync(legacy, batch("legacy", 2, """
                {"type":"step.updated","data":{"stepId":"s1","status":"COMPLETED","summary":"Done"}}"""));
        assertThat(value(linkQuery, legacy)).isNull();
        String addedLater = """
                {"type":"step.updated","data":{"stepId":"s1","status":"COMPLETED","resultUrl":"https://finance.example/later"}}""";
        assertThatThrownBy(() -> sync(legacy, batch("amend", 3, addedLater))).hasMessage("RESULT_URL_NOT_AT_COMPLETION");
        assertThat(value(linkQuery, legacy)).isNull();
    }

    @Test
    void cardReceiptsAreAtomicWithResumeAndNeverReopenOrCompleteOtherCards() {
        String id = createId();
        String plan = """
                {"type":"step.upsert","data":{"stepId":"s1","title":"Review","sortOrder":1,"status":"RUNNING",
                "executingAgents":[{"id":"lead","name":"Lead"}]}}""";
        sync(id, batch("plan", 1, START, plan));
        String wait = """
                {"type":"step.updated","data":{"stepId":"s1","status":"WAITING_HUMAN"}}""";
        sync(id, batch("wait", 2, wait));
        seedCard(id, "one", 1);
        seedCard(id, "two", 2);
        String first = receipt("one", "r1");
        String second = receipt("two", "r2");
        String resume = """
                {"type":"step.updated","data":{"stepId":"s1","status":"RUNNING"}}""";
        var both = batch("handled", 3, first, resume);
        sync(id, both);
        sync(id, both.deepCopy());
        seedCard(id, "arrived-after-resume", 3);
        jdbc.update("UPDATE fin_ex_wb_task_human_card_t SET first_task_version=4,task_version=4 WHERE task_id=? AND card_id='arrived-after-resume'", id);
        assertThatThrownBy(() -> sync(id, batch("wrong-round", 4, receipt("arrived-after-resume", "r3"))))
                .hasMessage("CARD_RECEIPT_UNAVAILABLE");
        assertThat(value("SELECT count(*) FROM fin_ex_wb_task_human_card_t WHERE task_id=? AND receipt_id IS NOT NULL", id)).isEqualTo("1");
        assertThat(value("SELECT step_version FROM fin_ex_wb_task_step_t WHERE task_id=?", id)).isEqualTo("3");
        assertThat(value("SELECT changes_json FROM fin_ex_wb_task_event_t WHERE task_id=? AND source_event_id='handled'", id))
                .contains("step.card_handled", "refresh").doesNotContain("receiptId", "cardId", "resultSummary", "r1");
        assertThatThrownBy(() -> sync(id, batch("duplicate", 4, first))).hasMessage("CARD_RECEIPT_CONFLICT");
        assertThatThrownBy(() -> sync(id, batch("misapplied", 4, receipt("two", "r1")))).hasMessage("CARD_RECEIPT_CONFLICT");
        assertThatThrownBy(() -> sync(id, batch("rollback", 4, second,
                "{\"type\":\"group.upsert\",\"data\":{\"groupId\":\"g\",\"status\":\"bad\"}}"))).hasMessage("INVALID_status");
        sync(id, batch("stop", 4, TERMINATE));
        sync(id, batch("late", 5, second));
        assertThat(value("SELECT status FROM fin_ex_wb_task_step_t WHERE task_id=?", id)).isEqualTo("TERMINATED");
        assertThat(value("SELECT count(*) FROM fin_ex_wb_task_human_card_t WHERE task_id=? AND receipt_id IS NOT NULL AND handled_at IS NULL", id)).isEqualTo("2");
    }

    @Test
    void onlyARealRoundAndUninterruptedCardGrantCanReceiveAnOutcome() {
        String id = createId();
        String step = """
                {"type":"step.upsert","data":{"stepId":"s1","title":"Review","sortOrder":1,"status":"RUNNING",
                "executingAgents":[{"id":"worker","name":"Worker"}]}}""";
        sync(id, batch("plan", 1, START, step));
        seedCard(id, "one", 1);
        String outcome = receipt("one", "r");
        var report = batch("report", 2, outcome).put("agentId", "worker");
        assertThatThrownBy(() -> sync(id, report)).hasMessage("CARD_RECEIPT_UNAVAILABLE");
        sync(id, batch("wait", 2, """
                {"type":"step.updated","data":{"stepId":"s1","status":"WAITING_HUMAN"}}"""));
        report.put("expectedTaskVersion", "3");
        assertThatThrownBy(() -> sync(id, report.deepCopy().put("agentId", "lead"))).hasMessage("TASK_ACCESS_DENIED");
        String grant = """
                {"type":"step.updated","data":{"stepId":"s1","executingAgents":[{"id":"lead","name":"Lead"}]}}""";
        sync(id, batch("reassign", 3, grant));
        sync(id, batch("regrant", 4, grant.replace("lead", "worker")));
        assertThatThrownBy(() -> sync(id, report.put("expectedTaskVersion", "5"))).hasMessage("CARD_RECEIPT_UNAVAILABLE");
        assertThat(value("SELECT count(*) FROM fin_ex_wb_task_human_card_t WHERE task_id=? AND receipt_id IS NOT NULL", id)).isEqualTo("0");
    }

    private void seedCard(String task, String card, long seq) {
        jdbc.update("""
                INSERT INTO fin_ex_wb_task_human_card_t(task_id,step_id,wait_event_id,card_id,first_output_seq,last_output_seq,
                    assignment_version,agent_id,first_task_version,task_version,action,visible_users_json,app_id,card_type,data_json,creation_date,last_update_date)
                VALUES (?,'s1','wait',?,?,?,1,?,2,2,'UPSERT','["owner"]','finance','approval','{}',now(),now())
                """, task, card, seq, seq, value("SELECT CAST(executing_agents_json AS json)->0->>'id' FROM fin_ex_wb_task_step_t WHERE task_id=?", task));
    }

    private static String receipt(String card, String receipt) {
        return """
                {"type":"step.card_handled","data":{"stepId":"s1","waitEventId":"wait","cardId":"%s","receiptId":"%s"}}"""
                .formatted(card, receipt);
    }

    private String createId() {
        return tx(s -> services(s).creation.create(createBody(uuid())).response().path("taskId").textValue());
    }

    private void sync(String id, ObjectNode b) {
        tx(s -> services(s).state.sync(id, b));
    }

    private <T> T tx(Function<SqlSession, T> body) {
        try (var session = sessions.openSession(false)) {
            var result = body.apply(session);
            session.commit(true);
            return result;
        }
    }

    private Services services(SqlSession session) {
        var store = session.getMapper(WorkbenchMapper.class);
        var ledger = new WorkbenchTaskLedger(store, mock(WorkbenchTaskSignals.class), json);
        var properties = new WorkbenchProperties();
        var extensions = new WorkbenchTaskExtensions(store, json, properties);
        var access = mock(WorkbenchTaskAccess.class);
        when(access.enabled()).thenReturn(true);
        // The race starts after successful identity verification; do not simulate authentication over the network.
        when(access.verify(anyString(), anyString(), anyString(), nullable(String.class))).thenAnswer(i -> json.object()
                .put("tenant", "demo").put("session", i.<String>getArgument(0)).put("run", "run")
                .put("user", "owner").put("agent", "lead").put("skillId", "skill"));
        return new Services(new WorkbenchTaskCreation(store, access, extensions, ledger, json,
                mock(UserNotificationPublisher.class)),
                new WorkbenchTaskStateChanges(store, ledger, extensions, new WorkbenchPlanChanges(store, json), json,
                        outputs(session), properties));
    }

    private record Services(WorkbenchTaskCreation creation, WorkbenchTaskStateChanges state) { }

    private ObjectNode createBody(String id) {
        return json.read("""
                {"requestId":"%s","channel":"AGENT","locale":"zh","appId":"finance","appName":"Finance",
                 "title":"Review","status":"PENDING","owner":{"id":"owner","name":"Owner"},
                 "creator":{"type":"PRODUCT","id":"finance","name":"Finance"},
                 "responsibleAgent":{"id":"lead","name":"Lead"},"executingAgents":[],"agentExecutionStatus":"IDLE"}
                """.formatted(id));
    }

    private ObjectNode chatBody(String request) {
        var body = createBody(request).put("channel", "CHAT");
        body.putObject("creator").put("type", "USER").put("id", "owner").put("name", "Owner");
        return body;
    }

    private ObjectNode batch(String event, int version, String... changes) {
        return json.read("""
                {"kind":"STATE_CHANGE","agentId":"lead","assignmentVersion":"1","eventId":"%s",
                 "expectedTaskVersion":"%s","changes":[%s]}
                """.formatted(event, version, String.join(",", changes)));
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    private void assertLedger(String id, int versions) throws Exception {
        String expected = Integer.toString(versions);
        assertThat(value("SELECT task_version FROM fin_ex_wb_task_t WHERE task_id=?", id)).isEqualTo(expected);
        assertThat(value("SELECT last_feed_seq FROM fin_ex_wb_task_t WHERE task_id=?", id)).isEqualTo(expected);
        assertThat(value("SELECT count(*) FROM fin_ex_wb_task_event_t WHERE task_id=?", id)).isEqualTo(expected);
        assertThat(value("SELECT count(*) FROM fin_ex_wb_task_audit_t WHERE task_id=?", id)).isEqualTo(expected);
    }

    private String value(String sql, String id) {
        return jdbc.queryForObject(sql, String.class, id);
    }
}
