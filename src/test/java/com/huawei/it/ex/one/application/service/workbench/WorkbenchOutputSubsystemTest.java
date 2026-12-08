/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.Batch;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.Card;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.CardBoundary;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.Part;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.Step;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader.Task;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputWriter;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.workbench.WorkbenchTaskOperation;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.DomainAgentResponseNormalizer;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.WorkbenchOutputDisplayAdapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

class WorkbenchOutputSubsystemTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final WorkbenchTaskJson j = new WorkbenchTaskJson(mapper);
    private final WorkbenchOutputReader read = mock(WorkbenchOutputReader.class);
    private final WorkbenchOutputWriter write = mock(WorkbenchOutputWriter.class);
    private final WorkbenchTaskSignals signals = mock(WorkbenchTaskSignals.class);
    private final WorkbenchOutputDisplayAdapter display = new WorkbenchOutputDisplayAdapter(mapper, j, new DomainAgentResponseNormalizer(mapper));
    private final WorkbenchTaskOutputs outputs = new WorkbenchTaskOutputs(write, read, display, j, new WorkbenchProperties(), signals);
    private final WorkbenchQueryReadPort queryRows = mock(WorkbenchQueryReadPort.class);
    private final WorkbenchTaskQueries queries = new WorkbenchTaskQueries(queryRows, outputs, j, new WorkbenchQueryCursor(j, new WorkbenchProperties()));
    private final Task task = new Task("app", "A", "RUNNING", 1, 7, 5, "owner", 5, "tenant");
    private final Step step = new Step("WAITING_HUMAN", 7, "[{\"id\":\"A\"}]", 1, null);
    private final UserContext viewer = new UserContext("tenant", "viewer", "viewer");

    @BeforeEach
    void setUp() {
        when(read.visibleTask("tenant", "viewer", "T")).thenReturn(task);
        when(read.step("T", "S")).thenReturn(step);
        when(read.cardBoundary("T", "S")).thenReturn(new CardBoundary(null, 0));
        when(write.lockTask("T", true)).thenReturn(task);
        when(write.lockTask("T", false)).thenReturn(task);
        when(write.saveOperation(any())).thenReturn(1);
        when(write.advanceTask(any())).thenReturn(1);
        when(write.advanceStep(any())).thenReturn(1);
    }

    private ObjectNode input() {
        return j.read("""
                {"kind":"OUTPUT_FRAMES","agentId":"A","assignmentVersion":"1","scope":"TASK","operationId":"op",
                 "firstFrameNo":"1","frames":[{"type":"heartbeat"}]}
                """);
    }

    @Test
    void heartbeatReservesIdentityAndStoresOnlyReceiptAndCheckpoint() {
        var body = input().put("scope", "STEP").put("stepId", "S");
        when(write.lockStep("T", "S")).thenReturn(new Step("RUNNING", 7, step.executors(), 1, null));
        var op = new WorkbenchTaskOperation("STEP", "S", "A", 1, "RUNNING", 0, 0, "{}");
        when(write.lockOperation(any())).thenReturn(null, op);
        assertThat(outputs.append("T", body).toString()).isEqualTo("{\"lastAcceptedFrameNo\":\"1\",\"lastOutputSeq\":\"7\"}");
        var order = inOrder(write);
        order.verify(write).lockTask("T", false);
        order.verify(write).lockStep("T", "S");
        order.verify(write).lockOperation(any());
        order.verify(write).reserve(any());
        order.verify(write).lockOperation(any());
        var capture = ArgumentCaptor.forClass(WorkbenchOutputWriter.Batch.class);
        verify(write).insertBatch(capture.capture());
        assertThat(capture.getValue().firstOutput()).isNull();
        assertThat(capture.getValue().lastFeed()).isNull();
        assertThat(capture.getValue().events()).isEqualTo("[]");
        verify(write, never()).advanceStep(any());
        verify(write, never()).advanceTask(any());
        verify(signals, never()).changed(any(), any());
    }

    @Test
    void taskBatchAllocatesBothRangesAndNeverChangesBusinessState() {
        var body = input();
        body.putArray("frames").addObject().put("content", "done").put("endFlag", true);
        when(write.lockOperation(any())).thenReturn(new WorkbenchTaskOperation("TASK", null, "A", 1, "RUNNING", 0, 0, "{}"));
        assertThat(outputs.append("T", body)).isEqualTo(j.read("""
            {"lastAcceptedFrameNo":"1","lastOutputSeq":"7","lastFeedSeq":"9"}
            """));
        var batch = ArgumentCaptor.forClass(WorkbenchOutputWriter.Batch.class);
        verify(write).lockTask("T", true);
        verify(write).advanceTask(batch.capture());
        assertThat(batch.getValue().firstOutput()).isEqualTo(6);
        assertThat(batch.getValue().firstFeed()).isEqualTo(8);
        verify(signals).changed("T", null);
        verify(write, never()).advanceStep(any());
    }

    @Test
    void closedOperationOriginalSenderMayRecoverExactAckWithoutCurrentAssignmentOrReplayPayload() {
        var body = input();
        when(write.lockTask("T", true)).thenReturn(new Task("app", "B", "COMPLETED", 2, 99, 98, "owner", 15, "tenant"));
        when(write.lockOperation(any())).thenReturn(new WorkbenchTaskOperation("TASK", null, "A", 1, "INTERRUPTED", 3, 30, "{}"));
        String ack = "{\"lastAcceptedFrameNo\":\"1\",\"lastOutputSeq\":\"0\",\"lastFeedSeq\":\"1\"}";
        when(write.receipt(any())).thenReturn(new WorkbenchOutputWriter.Receipt(j.hash(body), ack));
        assertThat(outputs.append("T", body)).isEqualTo(j.read(ack));
        body.withArray("frames").addObject().put("content", "different");
        assertThatThrownBy(() -> outputs.append("T", body)).hasMessage("BATCH_CONFLICT");
        assertThatThrownBy(() -> outputs.append("T", body.put("agentId", "B"))).hasMessage("STALE_ASSIGNMENT");
        assertThatThrownBy(() -> outputs.append("T", body.put("assignmentVersion", "2"))).hasMessage("OPERATION_MISMATCH");
        verify(write, never()).insertBatch(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"TASK", "STEP"})
    void unknownTaskCannotReadReceiptWriteOrNotifyBeforeOrAfterTheSameBatch(String scope) {
        boolean taskScope = "TASK".equals(scope);
        var body = input().put("scope", scope);
        if (!taskScope) {
            body.put("stepId", "S");
            when(write.lockStep("T", "S")).thenReturn(new Step("RUNNING", 7, step.executors(), 1, null));
        }
        body.putArray("frames").addObject().put("content", "done").put("endFlag", true);
        var op = new WorkbenchTaskOperation(scope, taskScope ? null : "S", "A", 1, "RUNNING", 0, 0, "{}");
        when(write.lockOperation(any())).thenReturn(null, op);
        assertUnknownTaskRejected(body, taskScope);

        var ack = outputs.append("T", body);
        var saved = ArgumentCaptor.forClass(WorkbenchOutputWriter.Batch.class);
        verify(write).insertBatch(saved.capture());
        verify(signals).changed("T", taskScope ? null : "s:S");
        var batch = saved.getValue();
        when(write.lockOperation(any())).thenReturn(new WorkbenchTaskOperation(scope, taskScope ? null : "S", "A",
                1, "COMPLETED", batch.lastFrame(), 0, "{}"));
        when(write.receipt(any())).thenReturn(new WorkbenchOutputWriter.Receipt(batch.hash(), batch.ack()));
        clearInvocations(write, read, signals);

        assertUnknownTaskRejected(body, taskScope);
        assertThat(outputs.append("T", body)).isEqualTo(ack);
        verify(write).lockTask("T", taskScope);
        if (!taskScope) verify(write).lockStep("T", "S");
        verify(write).lockOperation(any());
        verify(write).receipt(any());
        verifyNoMoreInteractions(write);
        verifyNoInteractions(read, signals);
    }

    private void assertUnknownTaskRejected(ObjectNode body, boolean taskScope) {
        assertThatThrownBy(() -> outputs.append("missing", body)).isInstanceOfSatisfying(WorkbenchTaskFault.class,
                e -> {
                    assertThat(e.status()).isEqualTo(404);
                    assertThat(e.publicResponse()).containsOnly(Map.entry("code", "TASK_RESOURCE_NOT_FOUND"));
                });
        verify(write).lockTask("missing", taskScope);
        verifyNoMoreInteractions(write);
        verifyNoInteractions(read, signals);
    }

    @Test
    void unassignedAgentCannotStartTaskOutputAndOldGenerationCannotReserveAnOperation() {
        assertThatThrownBy(() -> outputs.append("T", input().put("agentId", "B")))
                .hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> outputs.append("T", input().put("assignmentVersion", "2")))
                .hasMessage("STALE_ASSIGNMENT");
        verify(write, never()).reserve(any());
        verify(write, never()).insertBatch(any());
        verifyNoInteractions(signals);
    }

    @Test
    void crossBatchResumeMatchesUnsplitTagsAndPartsWithoutPublishingPrivateDiagnostics() {
        var frames = (ArrayNode) j.parse("""
            [{"content":"a<thi"},{"content":"nk>checking</thi"},{"content":"nk>b"},{"traceId":"private"},{"endFlag":true}]
            """);
        var all = display.assemble("op", null, frames, 0, Instant.EPOCH, null);
        var checkpoint = (String) null;
        long seq = 0;
        var events = j.array();
        for (var f : frames) {
            var next = display.assemble("op", checkpoint, j.array().add(f), seq, Instant.EPOCH, null);
            checkpoint = next.checkpoint();
            events.addAll(next.events());
            seq += next.events().size();
            if (next.finished()) {
                assertThat(next.content()).isEqualTo(all.content());
                assertThat(next.parts().getLast().partOrder()).isEqualTo(all.parts().getLast().partOrder());
            }
        }
        assertThat(events).isEqualTo(all.events());
        assertThat(events.toString()).doesNotContain("private");
    }

    @Test
    void mergedFeedReadsOnlyRequestedOffsetsEvenWhenTheyStartInABatch() {
        when(read.outputRange(any())).thenReturn(List.of(batch(1, 3, 3, 5)));
        stateAtSix("ev", "[{\"type\":\"task.updated\",\"data\":{\"context\":\"secret\"}}]");
        var result = queries.events(viewer, "T", null, 3, 3);
        assertThat(result.path("items")).hasSize(3);
        assertThat(result.at("/items/0/details/event/outputSeq").textValue()).isEqualTo("2");
        assertThat(result.at("/items/2/offset").textValue()).isEqualTo("6");
        assertThat(result.path("hasMore").asBoolean()).isTrue();
        assertThat(result.toString()).doesNotContain("secret");
        when(read.outputRange(any())).thenReturn(List.of(new Batch("op", 1, 3, 3, 5, null)));
        assertThatThrownBy(() -> queries.events(viewer, "T", null, 3, 1)).hasMessage("TASK_REFRESH_REQUIRED");
        assertThat(queries.events(viewer, "T", null, 5, 1).path("items")).hasSize(1);
    }

    private void stateAtSix(String id, String changes) {
        when(queryRows.feedHead(any())).thenReturn(7L);
        when(queryRows.stateRange(any())).thenAnswer(invocation -> {
            Map<String,Object> range = invocation.getArgument(0);
            return (long)range.get("after") < 6 && (long)range.get("through") >= 6
                    ? List.of(Map.of("feed_seq", 6L, "task_version", 3L, "source_event_id", id, "changes_json", changes)) : List.of();
        });
    }

    @Test
    void adapterTranslatesProtocolFailureWithoutLeakingFrame() {
        var frames = j.array().add(j.read("{\"type\":\"agent.async_started\",\"secret\":\"never-echo\"}"));
        assertThatThrownBy(() -> display.assemble("op", null, frames, 0, Instant.EPOCH, null))
                .isInstanceOf(WorkbenchTaskFault.class).hasMessage("INVALID_OUTPUT_FRAME");
    }

    @Test
    void stateProjectionKeepsVerifiedWaitEntryAndExecutorMarkerAlongsideRefresh() {
        stateAtSix("wait", """
                [{"type":"step.updated","objectId":"S","refresh":true,"executorsChanged":true,
                  "data":{"status":"WAITING_HUMAN","waitEventId":"wait","executingAgents":["private"]}},
                 {"type":"step.upsert","objectId":"other","data":{"status":"WAITING_HUMAN","waitEventId":"old"}},
                 {"type":"group.upsert","objectId":"S","executorsChanged":true,"data":{"status":"WAITING_HUMAN","waitEventId":"wait"}},
                 {"type":"step.updated","objectId":"S","data":{"status":"RUNNING","waitEventId":"wait"}},
                 {"type":"step.updated","objectId":"S","executorsChanged":false,"data":{"statusDescription":"same","waitEventId":"wait"}}]
                """);
        var changes = queries.events(viewer, "T", null, 5, 1).at("/items/0/details/event/changes");
        assertThat(changes.at("/0/refresh").asBoolean()).isTrue();
        assertThat(changes.at("/0/executorsChanged").asBoolean()).isTrue();
        assertThat(changes.at("/0/data/waitEventId").textValue()).isEqualTo("wait");
        for (int i : List.of(1, 2, 3, 4)) {
            assertThat(changes.at("/" + i + "/data/waitEventId").isMissingNode()).isTrue();
            assertThat(changes.get(i).has("executorsChanged")).isFalse();
        }
        assertThat(changes.toString()).doesNotContain("private", "executingAgents");
    }

    @Test
    void malformedCardReplayNeverFallsBackToRawStoredPayload() {
        for (String details : List.of(
                "{\"type\":\"runtime.card\",\"payload\":{\"cardId\":\"private\",\"purpose\":\"HUMAN\"}}",
                "{\"type\":\"future.unreviewed\",\"payload\":{\"private\":1}}",
                "{\"type\":\"runtime.card\",\"payload\":{\"sourceType\":\"workbench.step_card\",\"outputSeq\":\"7\",\"cardId\":\"private\"}}")) {
            var stored = j.read(details).put("operationId", "op").put("outputSeq", "3");
            when(read.outputRange(any())).thenReturn(List.of(new Batch("op", 3, 3, 3, 3, j.array().add(stored).toString())));
            assertThat(outputs.range(viewer, "T", "S", 2, 3).getFirst().event()).isEqualTo(
                    j.read("{\"kind\":\"STEP_OUTPUT\",\"outputSeq\":\"3\",\"refresh\":true}"));
        }
    }

    private Batch batch(int first, int last, int start, int end) {
        var events = j.array();
        for (int i = first; i <= last; i++) events.addObject().put("outputSeq", String.valueOf(i)).put("operationId", "op")
            .put("type", "message.delta").putObject("payload").put("delta", "x");
        return new Batch("op", first, last, start, end, events.toString());
    }

    @Test
    void scopedReadRechecksMembershipAndFailsOnMissingStepOffsets() {
        assertThatThrownBy(() -> outputs.range(viewer, "T", "S", 2, 3)).hasMessage("TASK_REFRESH_REQUIRED");
        when(read.visibleTask("tenant", "viewer", "T")).thenReturn(null);
        assertThatThrownBy(() -> outputs.parts(viewer, "T", "S", List.of("op"))).hasMessage("TASK_RESOURCE_NOT_FOUND");
        assertThatThrownBy(() -> outputs.range(viewer, "T", "S", 7, 7)).hasMessage("TASK_RESOURCE_NOT_FOUND");
    }

    private ObjectNode human() {
        return j.read("""
            {"type":"workbench.step_card","cardId":"id","purpose":"HUMAN","action":"UPSERT","appId":"app",
            "title":"secret-title","cardType":"form","data":{"caseRef":"abc"},"visibleUserIds":["viewer"],"waitEventId":"wait"}
            """);
    }

    @Test
    void waitIsBoundToActualEntryAndLatestRevisionSupersedesAllPagesAndReplay() {
        var cards = new WorkbenchStepCards(read, j, new WorkbenchStepCards.Scope("tenant", "T", "S", task, step));
        var payload = cards.accept(human(), 3, "op", "A", Set.of("viewer"));
        latest("op", payload);
        var event = j.object().put("type", "runtime.card").put("operationId", "op").put("outputSeq", "3").set("payload", payload);
        when(read.outputRange(any())).thenReturn(List.of(new Batch("op", 3, 3, 3, 3, j.array().add(event).toString())));
        var expected = j.read("{\"kind\":\"STEP_OUTPUT\",\"outputSeq\":\"3\",\"refresh\":true}");
        assertThat(outputs.range(viewer, "T", "S", 2, 3).getFirst().event()).isEqualTo(expected);
        when(read.cardBoundary("T", "S")).thenReturn(new CardBoundary("wait", 0));
        var visible = outputs.range(viewer, "T", "S", 2, 3).getFirst().event();
        assertThat(visible.at("/payload/waitEventId").asText()).isEqualTo("wait");
        assertThat(visible.at("/payload/data/caseRef").asText()).isEqualTo("abc");
        assertThat(visible.toString()).doesNotContain("visibleUserIds", "_taskVersion");
        when(read.handledCard("T", "S", "wait", "id")).thenReturn(true);
        assertThat(outputs.range(viewer, "T", "S", 2, 3).getFirst().event()).isEqualTo(expected);
        var stored = new Part("op", 1, "CARD", WorkbenchStepCards.TYPE, null, "secret", "DONE",
                "ANSWER", "CARD", true, payload.toString());
        when(read.parts("T", "S", List.of("op"))).thenReturn(List.of(stored));
        assertThat(outputs.parts(viewer, "T", "S", List.of("op"))).isEmpty();
        when(read.handledCard("T", "S", "wait", "id")).thenReturn(false);
        var newer = payload.deepCopy().put("outputSeq", "5");
        newer.putArray("visibleUserIds").add("other");
        latest("new-op", newer);
        assertThat(outputs.range(viewer, "T", "S", 2, 3).getFirst().event()).isEqualTo(expected);
        latest("op", payload);
        when(read.cardBoundary("T", "S")).thenReturn(new CardBoundary("again", 0));
        assertThat(outputs.range(viewer, "T", "S", 2, 3).getFirst().event()).isEqualTo(expected);
    }

    private void latest(String op, ObjectNode payload) {
        when(read.latestCard("T", "S", "id")).thenReturn(new Card(op, "A", 1, payload.toString()));
    }

    @Test
    void onlyRealGrantChangesOnThisStepInvalidateEarlierCardsEvenAfterRegrant() {
        var first = new WorkbenchStepCards(read, j, new WorkbenchStepCards.Scope("tenant", "T", "S", task, step));
        var p = first.accept(human(), 3, "op", "A", Set.of("viewer"));
        latest("op", p);
        when(read.cardBoundary("T", "S")).thenReturn(new CardBoundary("wait", 0));
        assertThat(first.project("op", p, "viewer")).isNotNull();
        Task current = new Task("app", "A", "RUNNING", 1, 9, 5, "owner", 8, "tenant");
        var afterRegrant = new WorkbenchStepCards(read, j, new WorkbenchStepCards.Scope("tenant", "T", "S", current, step));
        when(read.cardBoundary("T", "S")).thenReturn(new CardBoundary("wait", 8));
        assertThat(afterRegrant.project("op", p, "viewer")).isNull();
        assertThat(afterRegrant.waitEventId()).isEqualTo("wait");
        var fresh = afterRegrant.accept(human(), 4, "new-op", "A", Set.of("viewer"));
        assertThat(afterRegrant.project("new-op", fresh, "viewer")).isNotNull();
    }

    @Test
    void relaxedHumanAudienceAcceptsBadListsWithoutOpeningSaasOrGrantingReadAccess() {
        var scope = new WorkbenchStepCards.Scope("tenant", "T", "S", task, step);
        var cards = new WorkbenchStepCards(read, j, scope, true);
        var members = Set.of("viewer");
        when(read.cardBoundary("T", "S")).thenReturn(new CardBoundary("wait", 0));
        for (String invalid : List.of("null", "[]", "\"viewer\"", "[null,7]")) {
            var frame = human();
            frame.set("visibleUserIds", j.parse(invalid));
            var p = cards.accept(frame, 1, "op", "A", members);
            assertThat(p.required("visibleUserIds")).isEqualTo(j.array());
            assertThat(cards.project("op", p, "viewer")).isNull();
        }
        var saas = j.read("""
                {"type":"workbench.step_card","purpose":"SAAS","action":"UPSERT","appId":"app",
                 "cardId":"page","url":"https://finance.example/","visibleUserIds":["outsider"]}
                """);
        assertThatThrownBy(() -> cards.accept(saas, 2, "op", "A", members)).hasMessage("TASK_ACCESS_DENIED");
        saas.remove("visibleUserIds");
        assertThat(cards.accept(saas, 2, "op", "A", members).has("visibleUserIds")).isFalse();
    }

    @Test
    void relaxedHumanCardTextStillEnforcesLengthAndNestedFieldConstraints() {
        var cards = new WorkbenchStepCards(read, j, new WorkbenchStepCards.Scope("tenant", "T", "S", task, step), true);
        var frame = human();
        var option = frame.withObject("/data").putArray("options").addObject();
        String boundary = "📋".repeat(999) + "\n";
        option.put("label", boundary);
        assertThat(cards.accept(frame, 1, "op", "A", Set.of("viewer")).at("/data/options/0/label").textValue())
                .isEqualTo(boundary);
        option.put("label", boundary + "。");
        assertThatThrownBy(() -> cards.accept(frame, 2, "op", "A", Set.of("viewer"))).hasMessage("INVALID_data");
        option.put("label", "请选择：").put("accessToken", "invalid field");
        assertThatThrownBy(() -> cards.accept(frame, 2, "op", "A", Set.of("viewer"))).hasMessage("INVALID_data");
        option.remove("accessToken");
        var nested = option;
        for (int i = 0; i < 13; i++) nested = nested.putObject("child");
        assertThatThrownBy(() -> cards.accept(frame, 2, "op", "A", Set.of("viewer"))).hasMessage("INVALID_data");
    }

    @Test
    void withdrawalInheritsOldAudienceAndOnlyAuthorizedStepExecutorCanPublish() {
        var cards = new WorkbenchStepCards(read, j, new WorkbenchStepCards.Scope("tenant", "T", "S", task, step));
        assertThatThrownBy(() -> cards.accept(human(), 1, "op", "B", Set.of("viewer"))).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> cards.accept(human(), 1, "op", "A", Set.of("other"))).hasMessage("TASK_ACCESS_DENIED");
        var old = cards.accept(human(), 1, "op", "A", Set.of("viewer"));
        var remove = j.read("{\"type\":\"workbench.step_card\",\"purpose\":\"HUMAN\",\"action\":\"REMOVE\",\"cardId\":\"id\"}");
        var tombstone = cards.accept(remove, 2, "other-op", "A", Set.of());
        when(read.cardBoundary("T", "S")).thenReturn(new CardBoundary("wait", 0));
        assertThat(cards.project("op", old, "viewer")).isNull();
        assertThat(cards.project("other-op", tombstone, "owner")).isNull();
        assertThat(cards.project("other-op", tombstone, "viewer").toString()).contains("REMOVE").doesNotContain("visibleUserIds", "data", "title");
        verify(read).latestCard("T", "S", "id");
        verify(read).cardBoundary("T", "S");
        assertThatThrownBy(() -> cards.accept(remove.put("purpose", "SAAS"), 3, "op", "A", Set.of())).hasMessage("CARD_PURPOSE_CONFLICT");
    }

    @Test
    void validHttpsWithBusinessQueryNeedsNoRegistryAndUnsafeUrisOrPayloadsAreRejected() {
        assertThat(WorkbenchStepCards.trusted("https://finance.example/case?caseId=17&tab=detail")).isTrue();
        for (String url : List.of("http://x/", "https://u:pw@x/", "javascript:x", "https://x/?token=123",
                "https://x/?to=https%3A%2F%2Fy", "https://x/%0d%0aevil")) assertThat(WorkbenchStepCards.trusted(url)).isFalse();
        var cards = new WorkbenchStepCards(read, j, new WorkbenchStepCards.Scope("tenant", "T", "S", task, step));
        var f = human();
        f.withObject("/data").put("script", "code");
        assertThatThrownBy(() -> cards.accept(f, 1, "op", "A", Set.of("viewer"))).hasMessage("INVALID_data");
    }

    @Test
    void humanCardRenderUrlMustBeAnOptionalTopLevelHttpsAddress() {
        var cards = new WorkbenchStepCards(read, j, new WorkbenchStepCards.Scope("tenant", "T", "S", task, step));
        for (String invalid : List.of("http://finance.example/render", "https://finance.example/render?token=private", "")) {
            var frame = human().put("cardUrl", invalid);
            assertThatThrownBy(() -> cards.accept(frame, 1, "op", "A", Set.of("viewer"))).hasMessage("INVALID_cardUrl");
        }
        var nullUrl = human().putNull("cardUrl");
        assertThatThrownBy(() -> cards.accept(nullUrl, 1, "op", "A", Set.of("viewer"))).hasMessage("INVALID_cardUrl");
        var nested = human();
        nested.withObject("/data").put("cardUrl", "https://finance.example/render");
        assertThatThrownBy(() -> cards.accept(nested, 1, "op", "A", Set.of("viewer"))).hasMessage("INVALID_data");
    }
}
