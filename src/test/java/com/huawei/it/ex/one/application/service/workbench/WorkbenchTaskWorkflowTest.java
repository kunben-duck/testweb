/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.integration.notification.UserNotificationPublisher;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchTaskRepository;
import com.huawei.it.ex.one.domain.notification.UserNotification;
import com.huawei.it.ex.one.domain.notification.UserNotificationRecipient;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

class WorkbenchTaskWorkflowTest {
    private final WorkbenchTaskRepository store = mock(WorkbenchTaskRepository.class);
    private static final String TENANT = "demo";
    private final WorkbenchTaskJson json = new WorkbenchTaskJson(new ObjectMapper());
    private final WorkbenchTaskSignals signals = mock(WorkbenchTaskSignals.class);
    private final WorkbenchTaskLedger ledger = new WorkbenchTaskLedger(store, signals, json);
    private final WorkbenchProperties properties = new WorkbenchProperties();
    private final WorkbenchTaskExtensions extensions = new WorkbenchTaskExtensions(store, json, properties);
    private final WorkbenchTaskAccess access = mock(WorkbenchTaskAccess.class);
    private final UserNotificationPublisher notifications = mock(UserNotificationPublisher.class);
    private final WorkbenchTaskCreation create = new WorkbenchTaskCreation(store, access, extensions, ledger, json,
            notifications);
    private final WorkbenchTaskStateChanges sync = new WorkbenchTaskStateChanges(store, ledger, extensions,
            new WorkbenchPlanChanges(store, json), json, mock(WorkbenchTaskOutputs.class), properties);
    private Map<String,Object> snapshot;
    private final Map<String,Map<String,Object>> events = new HashMap<>();
    private final Map<String,Map<String,Object>> steps = new HashMap<>();

    @BeforeEach
    void storage() {
        when(access.enabled()).thenReturn(true);
        when(store.tenantIdsForApp("finance")).thenReturn(List.of(TENANT));
        when(store.creationReceipt(any())).thenReturn(null);
        when(store.schema(any())).thenReturn(Map.of("schema_version","1","definition_json","{}"));
        when(store.insertTask(any())).thenAnswer(i -> {snapshot = new HashMap<>(i.<Map<String,Object>>getArgument(0)); return 1;});
        when(store.lockTask(any())).thenAnswer(i -> snapshot != null && snapshot.get("task_id").equals(i.getArgument(0))
                ? new HashMap<>(snapshot) : null);
        when(store.updateTask(any())).thenAnswer(i -> {snapshot = new HashMap<>(i.<Map<String,Object>>getArgument(0)); return 1;});
        when(store.insertEvent(any())).thenAnswer(i -> {
            Map<String,Object> row = i.getArgument(0);
            events.put((String)row.get("source_event_id"),new HashMap<>(row));
            return 1;
        });
        when(store.findEvent(any())).thenAnswer(i -> {
            var row = events.get(i.<Map<String,Object>>getArgument(0).get("source_event_id"));
            if (row == null) return null;
            var result = new HashMap<>(row);
            result.put("actor_id","lead");
            return result;
        });
        when(store.saveStep(any())).thenAnswer(i -> {
            Map<String,Object> row = i.getArgument(0);
            steps.put((String)row.get("step_id"), new HashMap<>(row));
            return 1;
        });
        when(store.lockStep(any())).thenAnswer(i -> {
            var row = steps.get(i.<Map<String,Object>>getArgument(0).get("step_id"));
            return row == null ? null : new HashMap<>(row);
        });
    }

    private ObjectNode createBody() {
        return json.read("""
                {"appId":"finance","appName":"财务","requestId":"biz-1","channel":"EXTERNAL","locale":"zh","title":"月结",
                 "creator":{"type":"PRODUCT","id":"finance","name":"财务"},"owner":{"id":"lin","name":"林"},
                 "responsibleAgent":{"id":"lead","name":"主责"},"executingAgents":[],"status":"PENDING",
                 "agentExecutionStatus":"IDLE","plannedStart":"2026-11-30T09:03"}
                """);
    }

    private ObjectNode batch(String event, String version, String changes) {
        return json.read("""
                {"kind":"STATE_CHANGE","agentId":"lead","assignmentVersion":"1","eventId":"%s",
                 "expectedTaskVersion":"%s","changes":%s}
                """.formatted(event,version,changes));
    }

    @Test
    void creationRetryUsesVersionOneRatherThanLatestState() {
        ObjectNode body = createBody();
        var participants = body.putArray("participants");
        participants.addObject().put("id", "lin").put("name", "林");
        participants.addObject().put("id", "reviewer").put("name", "复核人");
        var initial = create.create(body);
        assertThat(snapshot.get("plan_start_at")).isEqualTo(Instant.parse("2026-11-30T01:03:00Z"));
        assertThat(snapshot).doesNotContainKeys("create_hash","caller_id","create_ack_json");
        assertThat(initial.created()).isTrue();
        String taskId = initial.response().required("taskId").textValue();
        var notification = new UserNotification("task.created", Map.of("taskId", taskId));
        verify(notifications).publish(new UserNotificationRecipient(TENANT, "lin"), notification);
        verify(notifications).publish(new UserNotificationRecipient(TENANT, "reviewer"), notification);
        var started = batch("start","1","[{\"type\":\"task.updated\",\"data\":{\"status\":\"RUNNING\"}}]");
        sync.sync(taskId, started);
        when(store.creationReceipt(any())).thenReturn(events.get("create:biz-1"));
        var retry = create.create(body.deepCopy().put("tenantId", TENANT));
        assertThat(retry.created()).isFalse();
        assertThat(retry.response()).isEqualTo(initial.response());
        assertThatThrownBy(() -> create.create(body.put("title","不同任务"))).hasMessage("CREATE_KEY_CONFLICT");
        verify(store).insertTask(any());
        verifyNoMoreInteractions(notifications);
    }

    @Test
    void unknownTaskCannotReadAnExistingStateAckOrPublishChanges() {
        var body = createBody();
        body.putArray("participants").addObject().put("id", "reviewer").put("name", "Reviewer");
        var id = create.create(body).response().required("taskId").textValue();
        var event = batch("start", "1", "[{\"type\":\"task.updated\",\"data\":{\"status\":\"RUNNING\"}}]");
        clearInvocations(store, signals);
        assertUnknownTaskRejected(event);

        var ack = sync.sync(id, event);
        assertThat(ack.required("taskVersion").textValue()).isEqualTo("2");
        verify(signals).changed(id, null);
        clearInvocations(store, signals);
        assertUnknownTaskRejected(event);
        assertThat(sync.sync(id, event)).isEqualTo(ack);
        verify(store).lockTask(id);
        verify(store).findEvent(Map.of("task_id", id, "source_event_id", "start"));
        verifyNoMoreInteractions(store);
        verifyNoInteractions(signals);
    }

    private void assertUnknownTaskRejected(ObjectNode event) {
        assertThatThrownBy(() -> sync.sync("missing", event)).isInstanceOfSatisfying(WorkbenchTaskFault.class, e -> {
            assertThat(e.status()).isEqualTo(404);
            assertThat(e.publicResponse()).isEqualTo(Map.of("code", "TASK_RESOURCE_NOT_FOUND"));
        });
        verify(store).lockTask("missing");
        verifyNoMoreInteractions(store);
        verifyNoInteractions(signals);
    }

    @Test
    void waitingIsExplicitAndStepRevisionIsOncePerBatch() {
        var id = create.create(createBody()).response().path("taskId").textValue();
        var plan = batch("start","1","""
                [{"type":"task.updated","data":{"status":"RUNNING"}},
                 {"type":"step.upsert","data":{"stepId":"s1","title":"核差","sortOrder":1,"status":"RUNNING"}},
                 {"type":"step.updated","data":{"stepId":"s1","description":"核差说明"}}]
                """);
        sync.sync(id,plan);
        assertThat(steps.get("s1").get("step_version")).isEqualTo(1L);
        var waiting = batch("wait-1","2","""
                [{"type":"step.updated","data":{"stepId":"s1","status":"WAITING_HUMAN"}}]
                """);
        var ack = sync.sync(id,waiting);
        var publicChanges = json.parse((String)events.get("wait-1").get("changes_json"));
        assertThat(publicChanges.path(0).at("/data/waitEventId").textValue()).isEqualTo("wait-1");
        assertThat(sync.sync(id,waiting)).isEqualTo(ack);
        assertThat(steps.get("s1").get("step_version")).isEqualTo(2L);
        assertThat(snapshot.get("status")).isEqualTo("RUNNING");
        assertThat(ack.path("taskVersion").textValue()).isEqualTo("3");
    }

    @Test
    void currentStepExecutorCanReportProgressButCannotEditThePlanOrReassignTheStep() {
        var id = create.create(createBody()).response().path("taskId").textValue();
        sync.sync(id, batch("plan", "1", """
                [{"type":"step.upsert","data":{"stepId":"s1","title":"Review","sortOrder":1,"status":"RUNNING",
                  "executingAgents":[{"id":"worker","name":"Worker"}]}}]
                """));
        for (String denied : List.of(
                """
                [{"type":"step.upsert","data":{"stepId":"s1","summary":"draft"}}]
                """,
                """
                [{"type":"step.updated","data":{"stepId":"s1","executingAgents":[]}}]
                """)) {
            var request = batch("report", "2", denied).put("agentId", "worker");
            assertFault(403, "TASK_ACCESS_DENIED", () -> sync.sync(id, request));
        }
        var report = batch("report", "2", """
                [{"type":"step.updated","data":{"stepId":"s1","summary":"draft"}}]
                """).put("agentId", "worker");
        sync.sync(id, report);
        assertThat(steps.get("s1")).containsEntry("summary", "draft").containsEntry("step_version", 2L);
    }

    @Test
    void handoffNeedsNoCallerListButNewWritesRequireTheCurrentAgentAndBothVersions() {
        var id = create.create(createBody()).response().required("taskId").textValue();
        var handoff = batch("move", "1", """
                [{"type":"task.assigned","data":{"responsibleAgent":{"id":"next","name":"Next"}}}]
                """);
        var assigned = sync.sync(id, handoff);
        assertThat(assigned.required("assignmentVersion").textValue()).isEqualTo("2");
        assertThat(snapshot).containsEntry("responsible_agent_id", "next");
        clearInvocations(store, signals);
        var update = batch("start", "2", "[{\"type\":\"task.updated\",\"data\":{\"status\":\"RUNNING\"}}]");
        assertFault(409, "STALE_ASSIGNMENT", () -> sync.sync(id, update.deepCopy().put("agentId", "next")));
        update.put("assignmentVersion", "2");
        assertFault(403, "TASK_ACCESS_DENIED", () -> sync.sync(id, update));
        update.put("agentId", "next");
        assertFault(409, "STALE_TASK_VERSION", () -> sync.sync(id, update.deepCopy().put("expectedTaskVersion", "1")));
        verify(store, never()).updateTask(any());
        verify(store, never()).insertEvent(any());
        verify(store, never()).audit(any());
        verifyNoInteractions(signals);

        assertThat(sync.sync(id, update).required("taskVersion").textValue()).isEqualTo("3");
        assertThat(snapshot).containsEntry("status", "RUNNING");
    }

    @Test
    void relaxedExtensionsWithoutDictionaryKeepShapeLimitsAndSkipIndexWrites() {
        when(store.schema(any())).thenReturn(null);
        var body = createBody().put("tenantId", TENANT);
        var values = body.putObject("extensions").put("company_code", "0021");
        assertFault(400, "INVALID_SCHEMA_REQUIRED", () -> create.create(body));
        properties.setRelaxedWorkflowValidation(true);
        assertFault(400, "INVALID_extensions", () -> create.create(createBody().put("extensions", "invalid")));
        String id = create.create(body).response().required("taskId").asText();
        assertThat(snapshot.get("extensions_json")).isEqualTo(values.toString());
        var update = batch("fields", "1", """
                [{"type":"task.updated","data":{"extensions":{}}}]
                """);
        var fields = update.withObject("/changes/0/data/extensions");
        for (int i = 0; i < 65; i++) fields.put("field" + i, i);
        assertFault(400, "INVALID_extensions", () -> sync.sync(id, update));
        fields.remove("field64");
        sync.sync(id, update);
        assertThat(snapshot.get("extensions_json")).isEqualTo(fields.toString());
        verify(store, never()).pinTaskSchema(any());
        verify(store, never()).indexValue(any());
        verify(store, never()).clearValues(any());
    }

    @Test
    void relaxedModeStillValidatesRegisteredFieldsAndFailsIfThePinnedVersionIsMissing() {
        properties.setRelaxedWorkflowValidation(true);
        var body = createBody();
        body.putObject("extensions").put("currency", "USD");
        assertFault(400, "INVALID_UNREGISTERED_FIELD", () -> create.create(body));
        when(store.schema(any())).thenReturn(Map.of("schema_version", "1",
                "definition_json", "{\"currency\":{\"type\":\"TEXT\"}}"));
        String id = create.create(body).response().required("taskId").asText();
        assertThat(snapshot).containsEntry("schema_version", "1");
        verify(store).indexValue(any());
        when(store.schema(any())).thenReturn(null);
        var update = batch("new-currency", "1", """
                [{"type":"task.updated","data":{"extensions":{"currency":"EUR"}}}]
                """);
        assertFault(400, "INVALID_SCHEMA_REQUIRED", () -> sync.sync(id, update));
    }

    @Test
    void relaxedProgressUsesTheLockedVersionAndPreservesEventAndAssignmentIdentity() {
        String id = create.create(createBody()).response().required("taskId").textValue();
        var progress = batch("progress", "1", """
                [{"type":"task.updated","data":{"statusDescription":"Checking"}}]
                """);
        progress.remove("expectedTaskVersion");
        assertFault(400, "INVALID_expectedTaskVersion", () -> sync.sync(id, progress));

        properties.setRelaxedWorkflowValidation(true);
        assertFault(409, "STALE_ASSIGNMENT", () -> sync.sync(id, progress.deepCopy().put("assignmentVersion", "2")));
        assertFault(403, "TASK_ACCESS_DENIED", () -> sync.sync(id, progress.deepCopy().put("agentId", "other")));
        assertFault(409, "STALE_TASK_VERSION", () -> sync.sync(id, progress.deepCopy().put("expectedTaskVersion", "2")));
        assertFault(400, "INVALID_expectedTaskVersion", () -> sync.sync(id, progress.deepCopy().put("expectedTaskVersion", "bad")));
        var ack = sync.sync(id, progress);
        assertThat(ack.required("taskVersion").asText()).isEqualTo("2");
        var changedPayload = progress.deepCopy().put("expectedTaskVersion", "1");
        assertFault(409, "EVENT_CONFLICT", () -> sync.sync(id, changedPayload));
        var next = changedPayload.put("eventId", "next");
        assertThat(sync.sync(id, next).required("taskVersion").asText()).isEqualTo("3");
        assertThat(snapshot.get("previous")).isEqualTo(2L);
        assertThat(sync.sync(id, progress)).isEqualTo(ack);
        assertThat(events).containsOnlyKeys("create:biz-1", "progress", "next");

        for (String control : List.of(
                """
                [{"type":"task.assigned","data":{"responsibleAgent":{"id":"other","name":"Other"}}}]
                """,
                """
                [{"type":"task.deleted","data":{"requestId":"delete-1"}}]
                """,
                """
                [{"type":"task.updated","data":{"status":"TERMINATED"}}]
                """,
                """
                [{"type":"task.updated","data":{"participants":[]}}]
                """)) {
            var stale = batch("control", "1", control);
            assertFault(409, "STALE_TASK_VERSION", () -> sync.sync(id, stale));
            stale.remove("expectedTaskVersion");
            assertFault(400, "INVALID_expectedTaskVersion", () -> sync.sync(id, stale));
        }
    }

    @Test
    void relaxedPendingStepCanFinishDirectlyButCannotReopenOrUseAnUnsafeResultUrl() {
        String id = create.create(createBody()).response().required("taskId").textValue();
        sync.sync(id, batch("plan", "1", """
                [{"type":"step.upsert","data":{"stepId":"s1","title":"Review","sortOrder":1,"status":"PENDING"}}]
                """));
        String url = "https://finance.example/reports/J17";
        var completion = batch("done", "2", """
                [{"type":"step.updated","data":{"stepId":"s1","status":"COMPLETED","resultUrl":"%s"}}]
                """.formatted(url));
        assertFault(409, "STEP_NOT_SETTLED", () -> sync.sync(id, completion));
        properties.setRelaxedWorkflowValidation(true);
        var unsafe = completion.deepCopy();
        ((ObjectNode) unsafe.at("/changes/0/data")).put("resultUrl", "http://finance.example/report");
        assertFault(400, "INVALID_resultUrl", () -> sync.sync(id, unsafe));
        assertThat(sync.sync(id, completion).required("taskVersion").asText()).isEqualTo("3");
        assertThat(steps.get("s1")).containsEntry("status", "COMPLETED").containsEntry("result_url", url);
        assertThat(steps.get("s1").get("started_at")).isEqualTo(steps.get("s1").get("finished_at")).isNotNull();

        var reopen = batch("reopen", "3", """
                [{"type":"step.updated","data":{"stepId":"s1","status":"RUNNING"}}]
                """);
        assertFault(409, "INVALID_TRANSITION", () -> sync.sync(id, reopen));
        var skipTask = batch("skip-task", "3", """
                [{"type":"task.updated","data":{"status":"SKIPPED"}}]
                """);
        assertThatThrownBy(() -> sync.sync(id, skipTask)).isInstanceOf(WorkbenchTaskFault.class);
        assertThat(snapshot).containsEntry("task_version", 3L).containsEntry("status", "PENDING");
    }

    @Test
    void relaxedBatchCanFinishTaskBeforeItsExistingStepAndKeepsTheirRevisionsInOneEvent() {
        properties.setRelaxedWorkflowValidation(true);
        String id = create.create(createBody()).response().required("taskId").textValue();
        sync.sync(id, batch("plan", "1", """
                [{"type":"step.upsert","data":{"stepId":"s1","title":"Review","sortOrder":1,"status":"PENDING"}}]
                """));
        var finish = batch("finish", "2", """
                [{"type":"task.updated","data":{"status":"COMPLETED"}},
                 {"type":"step.updated","data":{"stepId":"s1","status":"COMPLETED"}}]
                """);
        sync.sync(id, finish);
        assertThat(snapshot).containsEntry("status", "COMPLETED").containsEntry("task_version", 3L);
        assertThat(steps.get("s1")).containsEntry("status", "COMPLETED").containsEntry("step_version", 2L);
        assertThat(json.parse((String) events.get("finish").get("changes_json"))).hasSize(2);

        var reopen = batch("reopen", "3", """
                [{"type":"task.updated","data":{"status":"RUNNING"}}]
                """);
        assertThatThrownBy(() -> sync.sync(id, reopen)).isInstanceOf(WorkbenchTaskFault.class);
        assertThat(snapshot).containsEntry("status", "COMPLETED").containsEntry("task_version", 3L);
    }

    @Test
    void groupSummaryUsesStepTextLimitsAndIsNotAcceptedByRemoval() {
        String id = create.create(createBody()).response().path("taskId").textValue();
        var request = batch("tax", "1", """
                [{"type":"group.upsert","data":{"groupId":"tax","title":"正常计税","sortOrder":3}}]
                """);
        var data = (ObjectNode) request.at("/changes/0/data");
        data.put("summary", 123);
        assertFault(400, "INVALID_summary", () -> sync.sync(id, request));
        for (String invalid : List.of("  ", "计".repeat(65537))) {
            data.put("summary", invalid);
            assertFault(400, "INVALID_summary", () -> sync.sync(id, request));
        }
        verify(store, never()).saveGroup(any());
        String limit = "计".repeat(65535) + "𠮷";
        data.put("summary", limit);
        sync.sync(id, request);
        assertThat(json.parse((String) events.get("tax").get("changes_json")).at("/0/data/summary").textValue())
                .isEqualTo(limit);
        var remove = batch("delete", "2", """
                [{"type":"group.removed","data":{"groupId":"tax","summary":null}}]
                """);
        assertFault(400, "INVALID_summary", () -> sync.sync(id, remove));
    }

    @Test
    void aTaskTransitionToEitherTerminalStateMustCloseItsBatch() {
        var id = create.create(createBody()).response().path("taskId").textValue();
        sync.sync(id, batch("start", "1", "[{\"type\":\"task.updated\",\"data\":{\"status\":\"RUNNING\"}}]"));
        for (String terminal : List.of("COMPLETED", "TERMINATED")) {
            var request = batch("end", "2", """
                    [{"type":"task.updated","data":{"status":"%s"}},
                     {"type":"group.upsert","data":{"groupId":"late","title":"Late","sortOrder":1}}]
                    """.formatted(terminal));
            assertFault(400, "INVALID_TERMINAL_MUST_BE_LAST", () -> sync.sync(id, request));
            assertThat(events).doesNotContainKey("end");
            assertThat(snapshot).containsEntry("status", "RUNNING").containsEntry("task_version", 2L);
        }
        verify(store, never()).saveGroup(any());
        sync.sync(id, batch("end", "2", """
                [{"type":"group.upsert","data":{"groupId":"g","title":"Review","sortOrder":1}},
                 {"type":"task.updated","data":{"status":"COMPLETED"}}]
                """));
        var published = json.parse((String) events.get("end").get("changes_json"));
        assertThat(published.at("/0/type").textValue()).isEqualTo("group.upsert");
        assertThat(published.at("/1/type").textValue()).isEqualTo("task.updated");
        var late = batch("late", "3", "[{\"type\":\"group.removed\",\"data\":{\"groupId\":\"g\"}}]");
        assertFault(409, "TERMINAL", () -> sync.sync(id, late));
    }

    @Test
    void malformedKindAndHandoffOrDeleteInTheWrongPositionRemainBadRequests() {
        var id = create.create(createBody()).response().path("taskId").textValue();
        var unknown = batch("unknown", "1", "[{\"type\":\"group.other.removed\",\"data\":{}}]");
        assertFault(400, "INVALID_changeType", () -> sync.sync(id, unknown));
        var handoff = batch("move", "1", """
                [{"type":"task.assigned","data":{"responsibleAgent":{"id":"next","name":"Next"}}},
                 {"type":"task.updated","data":{"status":"RUNNING"}}]
                """);
        assertFault(400, "INVALID_HANDOFF_MUST_BE_LAST", () -> sync.sync(id, handoff));
        var delete = batch("delete", "1", """
                [{"type":"task.deleted","data":{"requestId":"request"}},{"type":"task.updated","data":{"title":"New"}}]
                """);
        assertFault(400, "INVALID_DELETE_MUST_BE_ALONE", () -> sync.sync(id, delete));
        assertThat(events).containsOnlyKeys("create:biz-1");
    }

    private void assertFault(int status, String code, Runnable run) {
        assertThatThrownBy(run::run).isInstanceOfSatisfying(WorkbenchTaskFault.class, fault -> {
            assertThat(fault.status()).isEqualTo(status);
            assertThat(fault.getMessage()).isEqualTo(code);
        });
    }

    @Test
    void delegatedExecutorMayReportOrderedBusinessActionsOnlyAtCompletion() {
        var id = create.create(createBody()).response().required("taskId").textValue();
        sync.sync(id, batch("plan", "1", """
                [{"type":"step.upsert","data":{"stepId":"s1","title":"Review","sortOrder":1,"status":"RUNNING",
                 "executingAgents":[{"id":"helper","name":"Helper"}]}}]"""));
        var done = batch("done", "2", """
                [{"type":"step.updated","data":{"stepId":"s1","status":"COMPLETED","summary":"Balanced",
                 "executionDetails":[{"title":"Check"},{"title":"Post","result":"J17"}]}}]""").put("agentId", "helper");
        var early = done.deepCopy();
        ((ObjectNode) early.at("/changes/0/data")).remove("status");
        assertFault(409, "EXECUTION_DETAILS_NOT_AT_COMPLETION", () -> sync.sync(id, early));
        assertFault(403, "TASK_ACCESS_DENIED", () -> sync.sync(id, done.deepCopy().put("agentId", "other")));
        var noSummary = done.deepCopy();
        ((ObjectNode) noSummary.at("/changes/0/data")).remove("summary");
        assertFault(409, "STEP_NOT_SETTLED", () -> sync.sync(id, noSummary));
        sync.sync(id, done);
        assertThat(json.parse((String) steps.get("s1").get("execution_details_json")))
                .isEqualTo(done.at("/changes/0/data/executionDetails"));
        assertThat((String) events.get("done").get("changes_json")).contains("refresh").doesNotContain("executionDetails", "J17");
        var late = done.deepCopy().put("eventId", "late").put("expectedTaskVersion", "3");
        ((ObjectNode) late.at("/changes/0/data")).putArray("executionDetails");
        assertFault(409, "EXECUTION_DETAILS_NOT_AT_COMPLETION", () -> sync.sync(id, late));
    }

    @Test
    void resultLinkIsOptionalAndCanOnlyBeReportedByAnAuthorizedAgentAtCompletion() {
        String id = create.create(createBody()).response().required("taskId").textValue();
        var plan = batch("plan", "1", """
                [{"type":"step.upsert","data":{"stepId":"s1","title":"Review","sortOrder":1,"status":"RUNNING",
                "executingAgents":[{"id":"helper","name":"Helper"}]}}]""");
        String url = "https://finance.example/reports?caseId=J17";
        var createWithLink = plan.deepCopy();
        ((ObjectNode) createWithLink.at("/changes/0/data")).put("resultUrl", url);
        assertFault(409, "RESULT_URL_NOT_AT_COMPLETION", () -> sync.sync(id, createWithLink));
        sync.sync(id, plan);
        var done = batch("done", "2", """
                [{"type":"step.updated","data":{"stepId":"s1","status":"COMPLETED","summary":"Balanced"}}]""")
                .put("agentId", "helper");
        var payload = (ObjectNode) done.at("/changes/0/data");
        for (String invalid : List.of("http://finance.example/result", "https://user@finance.example/result",
                "https://finance.example/report?access_token=hidden", "/reports/123", " ", url + "a".repeat(2048))) {
            payload.put("resultUrl", invalid);
            assertFault(400, "INVALID_resultUrl", () -> sync.sync(id, done));
        }
        payload.putNull("resultUrl");
        assertFault(400, "INVALID_resultUrl", () -> sync.sync(id, done));
        payload.put("resultUrl", 123);
        assertFault(400, "INVALID_resultUrl", () -> sync.sync(id, done));
        payload.put("resultUrl", url);
        assertFault(403, "TASK_ACCESS_DENIED", () -> sync.sync(id, done.deepCopy().put("agentId", "other")));
        sync.sync(id, done);
        assertThat(steps.get("s1")).containsEntry("result_url", url);
        assertThat((String) events.get("done").get("changes_json")).contains("refresh").doesNotContain("resultUrl", url);
        var late = done.deepCopy().put("eventId", "late").put("expectedTaskVersion", "3");
        assertFault(409, "RESULT_URL_NOT_AT_COMPLETION", () -> sync.sync(id, late));
        ((ObjectNode) late.at("/changes/0/data")).putNull("resultUrl");
        assertFault(409, "RESULT_URL_NOT_AT_COMPLETION", () -> sync.sync(id, late));
    }

    @Test
    void invalidBusinessActionsNeverCompleteTheStepOrConsumeTheEventId() {
        var id = create.create(createBody()).response().required("taskId").textValue();
        sync.sync(id, batch("plan", "1", """
                [{"type":"step.upsert","data":{"stepId":"s1","title":"Check","sortOrder":1,"status":"RUNNING"}}]"""));
        var done = batch("done", "2", """
                [{"type":"step.upsert","data":{"stepId":"s1","status":"COMPLETED","summary":"Balanced"}}]""");
        var data = (ObjectNode) done.at("/changes/0/data");
        for (var invalid : List.of("null", "{}", "[null]", "[{}]", "[{\"title\":\" \"}]",
                "[{\"title\":\"A\",\"result\":3}]", "[{\"title\":\"A\",\"extra\":true}]",
                "[{\"title\":\"" + "a".repeat(101) + "\"}]", "[{\"title\":\"A\",\"result\":\"" + "a".repeat(1001) + "\"}]",
                "[" + "{\"title\":\"A\"},".repeat(128) + "{\"title\":\"Z\"}]")) {
            data.set("executionDetails", json.parse(invalid));
            assertThatThrownBy(() -> sync.sync(id, done)).isInstanceOfSatisfying(WorkbenchTaskFault.class,
                    e -> assertThat(e.status()).isEqualTo(400));
            assertThat(steps.get("s1")).containsEntry("status", "RUNNING");
            assertThat(events).doesNotContainKey("done");
        }
        data.putArray("executionDetails");
        sync.sync(id, done);
        assertThat(steps.get("s1")).containsEntry("status", "COMPLETED").doesNotContainKey("execution_details_json");
        data.withArray("executionDetails").addObject().put("title", "Late");
        assertFault(409, "EVENT_CONFLICT", () -> sync.sync(id, done));
        assertFault(409, "EXECUTION_DETAILS_NOT_AT_COMPLETION", () -> sync.sync(id,
                done.deepCopy().put("eventId", "late").put("expectedTaskVersion", "3")));
    }

    @Test
    void incompletePlanCannotFinishEvenWhenAgentReportsCompletion() {
        var id = create.create(createBody()).response().path("taskId").textValue();
        sync.sync(id,batch("start","1","[{\"type\":\"task.updated\",\"data\":{\"status\":\"RUNNING\"}}]"));
        when(store.blockedSteps(any())).thenReturn(List.of("s1"));
        when(store.openOperations(any())).thenReturn(List.of("o2"));
        var completion = batch("done","2","[{\"type\":\"task.updated\",\"data\":{\"status\":\"COMPLETED\"}}]");
        assertThatThrownBy(() -> sync.sync(id,completion)).isInstanceOfSatisfying(WorkbenchTaskFault.class,
                e -> assertThat(e.publicResponse()).containsEntry("blockedStepIds",List.of("s1")).containsEntry("blockedOperationIds",List.of("o2")));
        assertThat(events).doesNotContainKey("done");
        assertThat(snapshot.get("task_version")).isEqualTo(2L);
    }

    @Test
    void deletingRequiresAnUnexpiredConfirmationFromThisAssignmentAndVersion() {
        var id = create.create(createBody()).response().path("taskId").textValue();
        sync.sync(id,batch("stop","1","[{\"type\":\"task.updated\",\"data\":{\"status\":\"TERMINATED\"}}]"));
        var deletion = batch("delete","2","[{\"type\":\"task.deleted\",\"data\":{\"requestId\":\"confirmed-1\"}}]");
        var proof = json.object().put("confirmed",true).put("expectedTaskVersion","2").put("assignmentVersion","1");
        when(store.deleteIntent(any())).thenAnswer(i -> Map.of("detail_json",proof.toString()));
        assertThatThrownBy(() -> sync.sync(id,deletion)).hasMessage("TASK_ACCESS_DENIED");
        proof.put("confirmationExpiresAt",Instant.now().minusSeconds(1).toString());
        assertThatThrownBy(() -> sync.sync(id,deletion)).hasMessage("TASK_ACCESS_DENIED");
        assertThat(events).doesNotContainKey("delete");
        proof.put("confirmationExpiresAt",Instant.now().plusSeconds(30).toString());
        assertThat(sync.sync(id,deletion).path("taskVersion").asText()).isEqualTo("3");
        assertThat(snapshot.get("deleted_at")).isNotNull();
    }

    @Test
    void explicitTenantCanCreateWithoutADictionaryRegistration() {
        String tenant = "𠮷".repeat(128);
        when(store.schema(any())).thenReturn(null);
        var body = createBody().put("tenantId", tenant);
        var result = create.create(body);
        assertThat(result.created()).isTrue();
        assertThat(snapshot).containsEntry("tenant_id", tenant);
        assertThat(snapshot.get("schema_version")).isNull();
        verify(store, never()).tenantIdsForApp(any());
        verify(notifications).publish(new UserNotificationRecipient(tenant, "lin"),
                new UserNotification("task.created", Map.of("taskId", result.response().required("taskId").textValue())));
        verifyNoMoreInteractions(notifications);
    }

    @Test
    void missingUnresolvableTenantAndInvalidTenantValuesCannotCreateAnyRows() {
        when(store.tenantIdsForApp("finance")).thenReturn(List.of());
        assertFault(400, "INVALID_TENANT_ID", () -> create.create(createBody()));
        for (ObjectNode body : List.of(createBody().putNull("tenantId"), createBody().put("tenantId", 7),
                createBody().put("tenantId", ""), createBody().put("tenantId", "  "),
                createBody().put("tenantId", "tenant\0id"), createBody().put("tenantId", "\uD800"),
                createBody().put("tenantId", "𠮷".repeat(129)))) {
            assertFault(400, "INVALID_TENANT_ID", () -> create.create(body));
        }
        verify(store, never()).insertTask(any());
        verifyNoInteractions(signals, notifications);
    }

    @Test
    void malformedDatesOrForgedServerFieldsCannotCreateAnyRows() {
        for (String invalid : List.of("2026-11-30", "2026-02-31T09:03","2026-11-30T09:03:00Z")) {
            assertThatThrownBy(() -> create.create(createBody().put("plannedStart",invalid))).hasMessage("INVALID_PLAN_TIME");
        }
        assertFault(400, "INVALID_taskId", () -> create.create(createBody().put("taskId", "supplied-id")));
        verify(store,never()).insertTask(any());
    }
}
