/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.args;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

class WorkbenchTaskQueriesTest {
    private final UserContext u = new UserContext("t", "member", "M");
    private final WorkbenchQueryReadPort db = mock(WorkbenchQueryReadPort.class);
    private final WorkbenchPublicOutputReader output = mock(WorkbenchPublicOutputReader.class);
    private final WorkbenchTaskJson json = new WorkbenchTaskJson(new ObjectMapper());
    private final WorkbenchProperties properties = new WorkbenchProperties();
    private final WorkbenchTaskQueries queries = new WorkbenchTaskQueries(db, output, json, new WorkbenchQueryCursor(json, properties));
    private final Instant t0 = Instant.parse("2026-11-30T00:00:00Z");

    @Test
    void taskAndGroupsShareElapsedTimeWhileStepsKeepTheirOwnClock() {
        var task = args("task_id", "T", "creation_date", t0, "title", "Close", "status", "PENDING");
        when(db.task(anyMap())).thenReturn(task);
        when(db.list(anyMap())).thenReturn(List.of(task));
        when(db.groups(anyMap())).thenReturn(List.of(args("group_id", "g", "sort_order", 1)));
        assertThat(queries.list(u, Map.of(), 10).at("/items/0").has("elapsedSeconds")).isFalse();
        assertThat(queries.detail(u, "T", null).at("/groups/0").has("elapsedSeconds")).isFalse();

        task.putAll(args("status", "COMPLETED", "started_at", t0, "finished_at", t0.plusSeconds(125)));
        when(db.steps(anyMap())).thenReturn(List.of(args("group_id", "g", "step_id", "s", "sort_order", 1,
                "status", "COMPLETED", "started_at", t0.plusSeconds(50), "finished_at", t0.plusSeconds(60))));
        var detail = queries.detail(u, "T", null);
        assertThat(queries.list(u, Map.of(), 10).at("/items/0/elapsedSeconds").asLong()).isEqualTo(125);
        assertThat(detail.required("elapsedSeconds").asLong()).isEqualTo(125);
        assertThat(detail.at("/groups/0/elapsedSeconds").asLong()).isEqualTo(125);
        assertThat(detail.at("/steps/0/elapsedSeconds").asLong()).isEqualTo(10);
    }

    @Test
    void mergesStateAndOutputByFeedNotVersionAndFailsClosedOnAHole() {
        when(db.feedHead(anyMap())).thenReturn(6L);
        when(db.stateRange(anyMap())).thenReturn(List.of(args("feed_seq", 4, "task_version", 2, "source_event_id", "w", "changes_json",
                """
                [{"type":"step.updated","objectId":"s","executorsChanged":true,
                  "data":{"waitEventId":"w","status":"WAITING_HUMAN","executingAgents":[{"id":"hidden"}]}},
                 {"type":"step.upsert","objectId":"s2","executorsChanged":"true",
                  "data":{"waitEventId":"old","status":"WAITING_HUMAN"}}]
                """)));
        var e = json.object().put("kind", "TASK_OUTPUT").put("outputSeq", "2");
        when(output.range(u, "T", null, 2, 4)).thenReturn(List.of(new WorkbenchPublicOutputReader.Event(3, e)));
        var page = queries.events(u, "T", null, 2, 2);
        assertThat(page.path("nextAfterFeedSeq").textValue()).isEqualTo("4");
        assertThat(page.path("hasMore").asBoolean()).isTrue();
        assertThat(page.at("/items/0/offset").textValue()).isEqualTo("3");
        assertThat(page.at("/items/1/details/event/taskVersion").textValue()).isEqualTo("2");
        assertThat(page.at("/items/1/details/event/changes/0/data/waitEventId").textValue()).isEqualTo("w");
        assertThat(page.at("/items/1/details/event/changes/0/executorsChanged").booleanValue()).isTrue();
        assertThat(page.at("/items/1/details/event/changes/1/executorsChanged").isMissingNode()).isTrue();
        assertThat(page.at("/items/1/details/event/changes/1/data/waitEventId").isMissingNode()).isTrue();
        assertThat(page.toString()).doesNotContain("executingAgents", "hidden");
        when(output.range(u, "T", null, 2, 4)).thenReturn(List.of());
        assertThatThrownBy(() -> queries.events(u, "T", null, 2, 2)).isInstanceOfSatisfying(WorkbenchTaskFault.class,
                f -> assertThat(f.status()).isEqualTo(410));
    }

    @Test
    void waitingRoundIsIndependentOfOperationPagesAndSharedByDetailAndProcess() {
        var waiting = args("step_id", "s", "status", "WAITING_HUMAN", "sort_order", 1, "step_version", 9, "last_output_seq", 0);
        when(db.task(anyMap())).thenReturn(args("creation_date", t0, "status", "RUNNING"));
        when(db.feedHead(anyMap())).thenReturn(11L);
        when(db.step(anyMap())).thenReturn(waiting);
        when(db.steps(anyMap())).thenReturn(List.of(waiting, args("step_id", "s2", "status", "RUNNING", "sort_order", 2)));
        when(db.previousStates(anyMap())).thenReturn(List.of(
                args("task_version", 9, "source_event_id", "note", "changes_json",
                        "[{\"type\":\"step.updated\",\"objectId\":\"s\",\"data\":{\"status\":\"WAITING_HUMAN\"}}]"),
                args("task_version", 8, "source_event_id", "round-2", "changes_json",
                        "[{\"type\":\"step.upsert\",\"objectId\":\"s\",\"data\":{\"status\":\"WAITING_HUMAN\",\"waitEventId\":\"round-2\"}}]")));
        var detail = queries.detail(u, "T", null);
        var history = queries.process(u, "T", "s", null, 1);
        assertThat(detail.at("/steps/0/waitEventId").textValue()).isEqualTo("round-2");
        assertThat(detail.at("/steps/1/waitEventId").isMissingNode()).isTrue();
        assertThat(history.path("operations")).isEmpty();
        assertThat(history.path("waitEventId").textValue()).isEqualTo("round-2");
        verifyNoInteractions(output);
    }

    @Test
    void callerIsCheckedBeforeVersionsOrPrivateHistoryAreRead() {
        when(db.feedHead(anyMap())).thenReturn(null);
        when(db.stepHead(anyMap())).thenReturn(null);
        assertThatThrownBy(() -> queries.events(u, "T", "other", Long.MAX_VALUE, 10)).hasMessage("TASK_RESOURCE_NOT_FOUND");
        assertThatThrownBy(() -> queries.process(u, "T", "s", "bad", 5)).hasMessage("TASK_RESOURCE_NOT_FOUND");
        verify(db, never()).stateRange(anyMap());
        verifyNoInteractions(output);
    }

    @Test
    void usesOnlySelectedOperationsAndPublicPartsWithNoActiveCards() {
        when(db.feedHead(anyMap())).thenReturn(9L);
        when(db.step(anyMap())).thenReturn(args("status", "RUNNING", "summary", null, "step_version", 2, "last_output_seq", 11));
        when(db.operations(anyMap())).thenReturn(List.of(args("operation_id", "op", "started_at", t0, "status", "RUNNING")));
        var visible = json.array().add(json.object().put("partType", "ANSWER"));
        when(output.parts(u, "T", "s", List.of("op"))).thenReturn(Map.of("op", visible));
        var view = queries.process(u, "T", "s", null, 2);
        assertThat(view.path("lastOutputSeq").textValue()).isEqualTo("11");
        assertThat(view.at("/operations/0/parts")).isEqualTo(visible);
        assertThat(view.has("activeCards")).isFalse();
        assertThat(view.path("nextCursor").isNull()).isTrue();
    }

    @Test
    void completedStepResultUrlIsIndependentOfOperationsAndConfirmationOptions() {
        String url = "https://finance.example.invalid/results/42";
        var completed = args("status", "COMPLETED", "result_url", url, "step_version", 4L, "last_output_seq", 0L);
        when(db.step(anyMap())).thenReturn(completed);
        when(db.feedHead(anyMap())).thenReturn(12L);

        var process = queries.process(u, "T", "s", null, 1);
        assertThat(process.path("operations")).isEmpty();
        assertThat(process.path("resultUrl").textValue()).isEqualTo(url);
        assertThat(queries.stepProcess(u, "T", "s", page(null)).path("resultUrl").textValue()).isEqualTo(url);

        properties.setSigningKey("s".repeat(32));
        var a = args("operation_id", "o1", "status", "COMPLETED", "started_at", t0);
        var b = args("operation_id", "o2", "status", "COMPLETED", "started_at", t0.plusSeconds(1));
        when(db.operations(anyMap())).thenReturn(List.of(a, b), List.of(b));
        String cursor = queries.process(u, "T", "s", null, 1).required("nextCursor").textValue();
        assertThat(queries.process(u, "T", "s", cursor, 1).required("resultUrl").textValue()).isEqualTo(url);
    }

    @Test
    void incompleteLegacyOrUntrustedResultsAreOmittedAndTaskMembershipIsRequired() {
        when(db.feedHead(anyMap())).thenReturn(12L);
        for (var row : List.of(args("status", "RUNNING", "result_url", "https://finance.example.invalid/result"),
                args("status", "COMPLETED"), args("status", "COMPLETED", "result_url", " "),
                args("status", "COMPLETED", "result_url", "http://finance.example.invalid/result"))) {
            when(db.step(anyMap())).thenReturn(row);
            assertThat(queries.process(u, "T", "s", null, 50).has("resultUrl")).isFalse();
        }
        clearInvocations(db);
        when(db.feedHead(anyMap())).thenReturn(null);
        assertThatThrownBy(() -> queries.process(u, "T", "s", null, 50)).hasMessage("TASK_RESOURCE_NOT_FOUND");
        verify(db, never()).step(anyMap());
    }

    @Test
    void confirmationHistoryHasItsOwnAuthorizedCursorAndReadOnlyCardProjection() {
        properties.setSigningKey("s".repeat(32));
        when(db.feedHead(anyMap())).thenReturn(21L);
        when(db.step(anyMap())).thenReturn(args("status", "RUNNING", "step_version", 3L, "last_output_seq", 10L));
        var handled = confirmation("HANDLED", "one", 9);
        handled.put("result_summary", "reviewed");
        var closed = confirmation("CLOSED_UNCONFIRMED", "two", 7);
        when(db.humanConfirmations(anyMap())).thenAnswer(call -> {
            Map<String, Object> params = call.getArgument(0);
            assertThat(params).containsEntry("take", 2).containsEntry("user", "member");
            if (params.containsKey("beforeSeq")) {
                assertThat(params).containsEntry("beforeSeq", 9L);
                return List.of(closed);
            }
            return List.of(handled, closed);
        });
        var first = queries.stepProcess(u, "T", "s", page(null));
        var item = first.at("/humanConfirmations/history/items/0");
        assertThat(item.path("resultSummary").asText()).isEqualTo("reviewed");
        assertThat(item.required("displayData")).isEqualTo(json.read((String) handled.get("data_json")));
        assertThat(item.has("data") || item.has("handledAt") || item.path("canHandle").asBoolean()).isFalse();
        assertThat(item.has("receiptId")).isFalse();
        assertThat(first.path("nextCursor").isNull()).isTrue();
        String cursor = first.at("/humanConfirmations/history/nextCursor").textValue();
        var next = queries.stepProcess(u, "T", "s", page(cursor));
        assertThat(next.at("/humanConfirmations/history/items/0/cardId").textValue()).isEqualTo("two");
        assertThat(next.at("/humanConfirmations/history/items/0/displayData")).isEqualTo(json.read((String) closed.get("data_json")));
        assertThat(next.at("/humanConfirmations/history/items/0").has("resultData")).isFalse();
        assertThat(next.at("/humanConfirmations/history/nextCursor").isNull()).isTrue();

        when(db.feedHead(anyMap())).thenReturn(22L);
        assertThatThrownBy(() -> queries.stepProcess(u, "T", "s", page(cursor))).hasMessage("INVALID_cursor");
        when(db.feedHead(anyMap())).thenReturn(null);
        assertThatThrownBy(() -> queries.stepProcess(u, "T", "s", page(cursor))).hasMessage("TASK_RESOURCE_NOT_FOUND");
    }

    private WorkbenchTaskQueries.StepProcessOptions page(String cursor) {
        return new WorkbenchTaskQueries.StepProcessOptions(null, 50, "humanConfirmations", cursor, 1);
    }

    @Test
    void historyPreservesPersistedFractionalAmountsFromBothCardAndReceipt() {
        when(db.feedHead(anyMap())).thenReturn(21L);
        when(db.step(anyMap())).thenReturn(args("status", "RUNNING", "step_version", 3L, "last_output_seq", 10L));
        var handled = confirmation("HANDLED", "amount-review", 9);
        handled.put("data_json", "{\"question\":{\"declaredAmount\":12345678901234.567891}}");
        handled.put("result_data_json", "{\"answer\":{\"confirmedAmount\":98765432109876.123459}}");
        when(db.humanConfirmations(anyMap())).thenReturn(List.of(handled));

        var item = queries.stepProcess(u, "T", "s", page(null)).at("/humanConfirmations/history/items/0");
        var declared = new BigDecimal("12345678901234.567891");
        assertThat(item.at("/displayData/question/declaredAmount").decimalValue()).isEqualByComparingTo(declared);
        assertThat(item.at("/resultData/question/declaredAmount").decimalValue()).isEqualByComparingTo(declared);
        assertThat(item.at("/resultData/answer/confirmedAmount").decimalValue())
                .isEqualByComparingTo(new BigDecimal("98765432109876.123459"));
    }

    private Map<String,Object> confirmation(String status, String cardId, long first) {
        return args("card_id", cardId, "wait_event_id", "round", "card_status", status, "first_output_seq", first,
                "app_id", "finance", "card_type", "review", "creation_date", t0, "data_json",
                """
                {"caseRef":"J17","question":"请选择复核结果","options":[{"value":"approve","label":"通过"}],
                 "optionalNote":null,"自定义字段":{"required":false}}
                """);
    }

    @Test
    void listCursorIsBoundToPrincipalFiltersAndSchemaAndSeeksByTypedValue() {
        properties.setSigningKey("a".repeat(32));
        when(db.schema(anyMap())).thenReturn(args("schema_version", "1", "definition_json",
                "{\"amount\":{\"type\":\"number\",\"sort\":true},\"name\":{\"type\":\"text\",\"search\":true}}"));
        var one = args("task_id", "A", "creation_date", t0, "sort_value", new BigDecimal("2.11"));
        var two = args("task_id", "B", "creation_date", t0, "sort_value", new BigDecimal("3.22"));
        when(db.list(anyMap())).thenAnswer(call -> {
            Map<String, Object> p = call.getArgument(0);
            assertThat(p).containsEntry("tenant", "t").containsEntry("user", "member").containsEntry("take", 2);
            assertThat((List<?>)p.get("conditions")).singleElement().isEqualTo(
                    args("key", "name", "type", "TEXT", "value", "%a!_!%!!%", "search", true));
            if (p.containsKey("afterId")) {
                assertThat(p).containsEntry("afterId", "A").containsEntry("afterValue", new BigDecimal("2.11"));
                return List.of(two);
            }
            return List.of(one, two);
        });
        var filters = new java.util.HashMap<>(Map.of("search.name", "a_%!", "sort", "amount", "appId", "finance"));
        var first = queries.list(u, filters, 1);
        String cursor = first.path("nextCursor").textValue();
        assertThat(cursor).isNotBlank();
        filters.put("cursor", cursor);
        assertThat(queries.list(u, filters, 1).at("/items/0/taskId").textValue()).isEqualTo("B");
        assertThatThrownBy(() -> queries.list(new UserContext("t", "other", "name"), filters, 1)).hasMessage("INVALID_cursor");
        filters.put("direction", "desc");
        assertThatThrownBy(() -> queries.list(u, filters, 1)).hasMessage("INVALID_cursor");
        assertThatThrownBy(() -> queries.list(u, Map.of("sort", "notRegistered", "appId", "finance"), 1))
                .hasMessage("INVALID_extensionField");
    }
}
