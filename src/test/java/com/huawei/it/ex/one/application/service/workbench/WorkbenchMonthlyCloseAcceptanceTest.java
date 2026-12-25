/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchMonthlyCloseFixture.LEAD;
import static com.huawei.it.ex.one.application.service.workbench.WorkbenchMonthlyCloseFixture.LIN;
import static com.huawei.it.ex.one.application.service.workbench.WorkbenchMonthlyCloseFixture.NEXT;
import static com.huawei.it.ex.one.application.service.workbench.WorkbenchMonthlyCloseFixture.ZHOU;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.interfaces.workbench.WorkbenchReactiveInternalTaskController;
import com.huawei.it.ex.one.interfaces.workbench.WorkbenchTaskController;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import reactor.test.StepVerifier;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Opt in with -Dworkbench.monthly.postgres=true; no existing JDBC URL or running database can be selected. */
@EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
class WorkbenchMonthlyCloseAcceptanceTest {
    private static final String INVOICE_CARD_URL = "https://finance.example/render/invoice";
    private WorkbenchMonthlyCloseFixture f;
    private WorkbenchTaskCreation create;
    private WorkbenchTaskQueries query;
    private WorkbenchTaskLive live;
    private WorkbenchTaskIngress ingress;
    private String task;
    private final SoftAssertions contracts = new SoftAssertions();

    @TestConfiguration(proxyBeanMethods = false)
    @ComponentScan(basePackageClasses = WorkbenchReactiveInternalTaskController.class,
            excludeFilters = @ComponentScan.Filter(Configuration.class))
    static class WorkbenchHttpApi { }

    @Test
    void agentCreatesAndUpdatesWithoutTenantHeaderAndMemberCanReadTheTask() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var fixture = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            new ReactiveWebApplicationContextRunner().withParent(fixture.app)
                    .withPropertyValues("financeex.workbench.enabled=true").withUserConfiguration(WorkbenchHttpApi.class)
                    .run(ctx -> {
                        var http = WebTestClient.bindToController(ctx.getBean(WorkbenchReactiveInternalTaskController.class),
                                ctx.getBean(WorkbenchTaskController.class)).build();
                        String createPath = "/v1/internal/tasks";
                        var command = fixture.request("01");
                        var response = http.post().uri(createPath).contentType(MediaType.APPLICATION_JSON).bodyValue(command)
                                .exchange().expectStatus().isCreated().expectBody(JsonNode.class).returnResult().getResponseBody();
                        String id = response.required("taskId").textValue();
                        http.post().uri(createPath).header("X-Tenant-Id", "another-tenant").contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(command).exchange().expectStatus().isOk().expectBody().jsonPath("$.taskId").isEqualTo(id);
                        http.post().uri(createPath + "/" + id + "/sync").contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(fixture.request("03")).exchange().expectStatus().isOk();
                        http.get().uri("/v1/chat/tasks/" + id).exchange().expectStatus().isOk().expectBody()
                                .jsonPath("$.status").isEqualTo("RUNNING").jsonPath("$.steps[0].stepId").isEqualTo("s1");
                    });
        }
    }

    @Test
    void groupSummaryIsStoredPublishedAndPatchedIndependentlyOfSteps() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var fixture = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepareRunningStep(fixture);
            var request = f.request("03").put("eventId", "evt_9b69898262524629").put("expectedTaskVersion", "2");
            var data = request.putArray("changes").addObject().put("type", "group.upsert").putObject("data");
            String id = "task_d30f68268d1a42c88555c88a03995d0a";
            String summary = "正常计税完成：6 个作业全部成功";
            data.put("groupId", id).put("title", "正常计税").put("sortOrder", 3).put("summary", summary);
            var ack = ingress.sync(task, request);
            assertThat(ingress.sync(task, request)).isEqualTo(ack);
            assertThat(query.detail(ZHOU, task, null).at("/groups/1/summary").textValue()).isEqualTo(summary);
            assertThat(f.jdbc.queryForObject("SELECT summary FROM fin_ex_wb_task_group_t WHERE task_id=? AND group_id=?",
                    String.class, task, id)).isEqualTo(summary);
            long first = ack.required("feedSeq").asLong();
            var topic = new WorkbenchTaskLive.Topic(task, null);
            StepVerifier.create(f.app.getBean(WorkbenchTaskLive.class).follow(ZHOU, topic, first - 1))
                    .thenConsumeWhile(WorkbenchTaskLive.Delivery::idle)
                    .assertNext(d -> assertThat(d.envelope().at("/details/event/changes/0/data")).isEqualTo(data))
                    .thenCancel().verify(Duration.ofSeconds(10));

            data.removeAll().put("groupId", id).put("title", "税款核对");
            ingress.sync(task, request.put("eventId", "rename").put("expectedTaskVersion", "3"));
            assertThat(query.detail(LIN, task, null).at("/groups/1/summary").textValue()).isEqualTo(summary);
            data.removeAll().put("groupId", id).put("summary", "已复核");
            ingress.sync(task, request.put("eventId", "revise").put("expectedTaskVersion", "4"));
            var group = query.detail(LIN, task, null).at("/groups/1");
            assertThat(group.path("title").textValue()).isEqualTo("税款核对");
            assertThat(group.path("summary").textValue()).isEqualTo("已复核");
            data.putNull("summary");
            var clear = ingress.sync(task, request.put("eventId", "clear").put("expectedTaskVersion", "5"));
            assertThat(query.detail(LIN, task, null).at("/groups/1").has("summary")).isFalse();
            var replay = query.events(LIN, task, null, clear.required("feedSeq").asLong() - 1, 1);
            assertThat(replay.at("/items/0/details/event/changes/0/data/summary").isNull()).isTrue();
        }
    }

    @Test
    void oneWaitCallbackPublishesPrivateCardsAndTheirOutcomeThroughTheExistingStepApi() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var fixture = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepareRunningStep(fixture);
            new ReactiveWebApplicationContextRunner().withParent(f.app)
                    .withPropertyValues("financeex.workbench.enabled=true").withUserConfiguration(WorkbenchHttpApi.class)
                    .run(ctx -> {
                        var http = WebTestClient.bindToController(ctx.getBean(WorkbenchReactiveInternalTaskController.class),
                                ctx.getBean(WorkbenchTaskController.class)).build();
                        String syncPath = "/v1/internal/tasks/" + task + "/sync";
                        var wait = inlineWait();
                        var ack = http.post().uri(syncPath).contentType(MediaType.APPLICATION_JSON).bodyValue(wait)
                                .exchange().expectStatus().isOk().expectBody(JsonNode.class).returnResult().getResponseBody();
                        assertThat(ack.required("eventId").asText()).isEqualTo("wait-1");
                        assertThat(ack.required("taskVersion").asText()).isEqualTo("3");
                        http.post().uri(syncPath).contentType(MediaType.APPLICATION_JSON).bodyValue(wait)
                                .exchange().expectStatus().isOk().expectBody(JsonNode.class).isEqualTo(ack);
                        head(3, 3, 0, 2);
                        assertThat(query.process(ZHOU, task, "s1", null, 10).required("operations")).isEmpty();

                        var cards = confirmations(http);
                        assertThat(cards.required("pending").findValuesAsText("cardId"))
                                .containsExactlyInAnyOrder("invoice-review", "voucher-review");
                        for (var card : cards.required("pending")) {
                            if ("invoice-review".equals(card.required("cardId").asText())) {
                                assertThat(card.required("cardUrl").textValue()).isEqualTo(INVOICE_CARD_URL);
                            } else {
                                assertThat(card.has("cardUrl")).isFalse();
                            }
                            assertThat(card.required("status").asText()).isEqualTo("PENDING");
                            assertThat(card.required("canHandle").asBoolean()).isTrue();
                            assertThat(card.required("waitEventId").asText()).isEqualTo("wait-1");
                            assertThat(card.required("appId").asText()).isEqualTo("finance");
                            assertThat(card.required("cardType").asText()).isEqualTo("invoiceDecision");
                            assertThat(card.at("/data/options")).isEqualTo(wait.at("/changes/0/data/humanConfirmations/0/data/options"));
                        }
                        assertThat(cards.at("/history/items")).isEmpty();
                        checkPrivateWaitFeeds();

                        var receipt = invoiceReceipt("3");
                        var receiptAck = ingress.sync(task, receipt);
                        assertThat(ingress.sync(task, receipt)).isEqualTo(receiptAck);
                        var after = confirmations(http);
                        assertThat(after.required("pending").findValuesAsText("cardId")).containsExactly("voucher-review");
                        var handled = after.at("/history/items/0");
                        assertThat(handled.required("status").asText()).isEqualTo("HANDLED");
                        assertThat(handled.required("cardId").asText()).isEqualTo("invoice-review");
                        assertThat(handled.required("cardUrl").textValue()).isEqualTo(INVOICE_CARD_URL);
                        assertThat(handled.required("canHandle").asBoolean()).isFalse();
                        assertThat(handled.required("resultSummary").asText()).isEqualTo("Invoice approved");
                        assertThat(handled.required("displayData")).isEqualTo(wait.at("/changes/0/data/humanConfirmations/0/data"));
                        assertThat(handled.has("resultData")).isFalse();
                        assertThat(handled.has("data")).isFalse();
                        ingress.sync(task, f.request("10").put("expectedTaskVersion", "4"));
                        var closed = confirmations(http);
                        assertThat(closed.required("pending")).isEmpty();
                        assertThat(closed.at("/history/items").findValuesAsText("status"))
                                .containsExactlyInAnyOrder("HANDLED", "CLOSED_UNCONFIRMED");
                    });
        }
    }

    @Test
    void relaxedCallbacksCanSkipWorkflowStagesAndReportLateResultsWithoutLeakingCardsOrLeavingOpenOperations() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var fixture = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            f = fixture;
            ingress = f.app.getBean(WorkbenchTaskIngress.class);
            query = f.app.getBean(WorkbenchTaskQueries.class);
            task = f.app.getBean(WorkbenchTaskCreation.class).create(f.request("01")).response().required("taskId").asText();
            var plan = f.request("03");
            ((ObjectNode) plan.at("/changes/2/data")).put("status", "PENDING");
            ingress.sync(task, plan);
            var wait = inlineWait();
            assertThatThrownBy(() -> ingress.sync(task, wait)).hasMessage("HUMAN_CONFIRMATIONS_NOT_IN_WAIT");
            f.app.getBean(WorkbenchProperties.class).setRelaxedWorkflowValidation(true);
            assertThatThrownBy(() -> ingress.sync(task, wait.deepCopy().put("expectedTaskVersion", "1")))
                    .hasMessage("STALE_TASK_VERSION");
            assertThat(ingress.sync(task, wait).required("taskVersion").asText()).isEqualTo("3");
            var options = new WorkbenchTaskQueries.StepProcessOptions(null, 10, "humanConfirmations", null, 10);
            var visible = query.stepProcess(ZHOU, task, "s1", options);
            assertThat(visible.required("waitEventId").asText()).isEqualTo("wait-1");
            assertThat(visible.at("/humanConfirmations/pending")).hasSize(2);
            assertThat(query.stepProcess(LIN, task, "s1", options).at("/humanConfirmations/pending")).isEmpty();

            ingress.sync(task, f.request("04").put("stepId", "s2"));
            var taskOutput = f.request("04").put("scope", "TASK").put("operationId", "task-op");
            taskOutput.remove("stepId");
            ingress.sync(task, taskOutput);
            var finishStep = f.request("07").put("eventId", "close-s2");
            ((ObjectNode) finishStep.at("/changes/0/data")).put("stepId", "s2").put("status", "COMPLETED");
            assertThat(ingress.sync(task, finishStep).required("taskVersion").asText()).isEqualTo("4");
            String operationStatus = "select status from fin_ex_wb_task_operation_t where task_id=? and operation_id=?";
            assertThat(f.jdbc.queryForObject(operationStatus, String.class, task, "op-check")).isEqualTo("INTERRUPTED");
            assertThat(f.jdbc.queryForObject(operationStatus, String.class, task, "task-op")).isEqualTo("RUNNING");

            var finishTask = f.request("07").put("eventId", "close-task");
            finishTask.remove("expectedTaskVersion");
            finishTask.putArray("changes").addObject().put("type", "task.updated").putObject("data").put("status", "COMPLETED");
            ingress.sync(task, finishTask);
            assertThat(f.jdbc.queryForObject(operationStatus, String.class, task, "task-op")).isEqualTo("INTERRUPTED");
            var late = f.request("07").put("eventId", "close-s1");
            ((ObjectNode) late.at("/changes/0/data")).put("status", "COMPLETED");
            assertThatThrownBy(() -> ingress.sync(task, late.deepCopy().put("agentId", "outsider")))
                    .hasMessage("TASK_ACCESS_DENIED");
            assertThat(ingress.sync(task, late).required("taskVersion").asText()).isEqualTo("6");
            var result = late.deepCopy().put("eventId", "s1-result");
            var data = (ObjectNode) result.at("/changes/0/data");
            data.remove("status");
            data.put("resultUrl", "https://finance.example/reports/J17");
            data.putArray("executionDetails").addObject().put("title", "Reconciled");
            ingress.sync(task, result);
            var detail = query.stepProcess(ZHOU, task, "s1", options);
            assertThat(detail.required("resultUrl").asText()).isEqualTo("https://finance.example/reports/J17");
            assertThat(detail.at("/executionDetails/0/title").asText()).isEqualTo("Reconciled");
            assertThat(detail.at("/humanConfirmations/pending")).isEmpty();
            assertThat(detail.at("/humanConfirmations/history/items")).hasSize(2);

            var amend = late.deepCopy().put("eventId", "s1-summary");
            var patch = (ObjectNode) amend.at("/changes/0/data");
            patch.remove("status");
            patch.put("summary", "Confirmed");
            ingress.sync(task, amend);
            assertThat(query.stepProcess(ZHOU, task, "s1", options).at("/executionDetails/0/title").asText())
                    .isEqualTo("Reconciled");
            amend.put("eventId", "s1-clear-details");
            patch.putArray("executionDetails");
            ingress.sync(task, amend);
            var cleared = query.stepProcess(ZHOU, task, "s1", options);
            assertThat(cleared.has("executionDetails")).isFalse();
            assertThat(cleared.required("resultUrl").asText()).isEqualTo("https://finance.example/reports/J17");
        }
    }

    @Test
    void relaxedHumanAudienceDoesNotBlockSyncOrGrantVisibilityToUnlistedUsers() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var fixture = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepareRunningStep(fixture);
            var wait = inlineWait();
            ((ObjectNode) wait.at("/changes/0/data/humanConfirmations/0")).remove("visibleUserIds");
            ((ObjectNode) wait.at("/changes/0/data/humanConfirmations/1")).putArray("visibleUserIds")
                    .add("not-a-member").add(7).add(ZHOU.ownerUserId());
            assertThatThrownBy(() -> ingress.sync(task, wait)).hasMessage("INVALID_visibleUserIds");
            f.app.getBean(WorkbenchProperties.class).setRelaxedWorkflowValidation(true);
            var ack = ingress.sync(task, wait);
            assertThat(ingress.sync(task, wait)).isEqualTo(ack);
            var options = new WorkbenchTaskQueries.StepProcessOptions(null, 10, "humanConfirmations", null, 10);
            assertThat(query.stepProcess(ZHOU, task, "s1", options).at("/humanConfirmations/pending")
                    .findValuesAsText("cardId")).containsExactly("voucher-review");
            assertThat(query.stepProcess(LIN, task, "s1", options).at("/humanConfirmations/pending")).isEmpty();
            assertThat(query.events(ZHOU, task, "s1", 0, 10).toString()).doesNotContain("invoice-review", INVOICE_CARD_URL);
            assertThat(query.events(LIN, task, "s1", 0, 10).toString()).doesNotContain("invoice-review", "voucher-review");
            var raw = f.request("05").put("stepId", "s2").put("firstFrameNo", "1");
            var card = (ObjectNode) raw.at("/frames/2").deepCopy();
            card.putArray("visibleUserIds").add("not-a-member");
            raw.putArray("frames").add(card);
            var frameAck = ingress.sync(task, raw);
            assertThat(ingress.sync(task, raw)).isEqualTo(frameAck);
            var rows = f.jdbc.queryForList("SELECT visible_users_json FROM fin_ex_wb_task_human_card_t WHERE task_id=? ORDER BY card_id",
                    String.class, task);
            assertThat(rows).containsExactly("[]", "[]", "[\"" + ZHOU.ownerUserId() + "\"]");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void humanCardsPreserveCustomDataInStepDetailAndEventsForBothWritePaths(boolean relaxed) throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var fixture = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepareRunningStep(fixture);
            f.app.getBean(WorkbenchProperties.class).setRelaxedWorkflowValidation(relaxed);
            String question = """
                    请确认公司 **0451（华为技术服务有限公司）** 的 VAT 场景：

                    | 序号 | 场景名称 | 提交方式 |
                    |:---:|:---|:---:|
                    | 1 | "中国区VAT申报 / 一般纳税人" | SingleTemp |
                    """;
            var wait = inlineWait();
            wait.withArray("/changes/0/data/humanConfirmations").remove(1);
            var inlineCard = (ObjectNode) wait.at("/changes/0/data/humanConfirmations/0");
            inlineCard.put("cardType", "uploadFile").put("title", "请上传所需文件");
            var inlineData = inlineCard.putObject("data").put("title", "请上传 IT04M 进项税票认证明细导入文件")
                    .put("description", "请按 IT04M 模板整理数据（公司：0021），上传 .xlsx 文件。")
                    .put("templateFileName", "IT04M_进项税票认证明细模板.xlsx");

            var raw = f.request("05").put("firstFrameNo", "1");
            var rawCard = (ObjectNode) raw.at("/frames/2");
            var rawData = rawCard.putObject("data").put("question", question);
            rawData.putArray("options").addObject().put("label", "另选场景：补充说明");
            raw.putArray("frames").add(rawCard);
            var originalInline = inlineData.deepCopy();
            var originalRaw = rawData.deepCopy();
            ingress.sync(task, raw);
            ingress.sync(task, wait);
            var options = new WorkbenchTaskQueries.StepProcessOptions(null, 10, "humanConfirmations", null, 10);
            var pending = query.stepProcess(ZHOU, task, "s1", options).at("/humanConfirmations/pending");
            assertThat(pending.findValuesAsText("cardId")).containsExactlyInAnyOrder("transit-17", "invoice-review");
            assertThat(pending.findValues("data")).containsExactlyInAnyOrder(originalRaw, originalInline);
            var events = query.events(ZHOU, task, "s1", 0, 10).required("items");
            assertThat(events.findValues("data")).containsExactlyInAnyOrder(originalRaw, originalInline);
            assertThat(query.stepProcess(LIN, task, "s1", options).at("/humanConfirmations/pending")).isEmpty();
        }
    }

    private void checkPrivateWaitFeeds() {
        var outsider = query.stepProcess(LIN, task, "s1",
                new WorkbenchTaskQueries.StepProcessOptions(null, 10, "humanConfirmations", null, 10));
        assertThat(outsider.at("/humanConfirmations/pending")).isEmpty();
        assertThat(outsider.toString()).doesNotContain("invoice-review", "voucher-review", "Confidential approve", INVOICE_CARD_URL);
        for (var reader : List.of(LIN, ZHOU)) {
            var event = query.events(reader, task, null, 2, 10).at("/items/0/details/event");
            assertThat(event.at("/changes/0/data/waitEventId").asText()).isEqualTo("wait-1");
            assertThat(event.at("/changes/0/refresh").asBoolean()).isTrue();
            assertThat(event.toString()).doesNotContain("invoice-review", "voucher-review", "Confidential approve",
                    "invoiceDecision", "visibleUserIds", "humanConfirmations", INVOICE_CARD_URL);
        }
        var stepEvents = query.events(ZHOU, task, "s1", 0, 10).required("items");
        assertThat(stepEvents).hasSize(2);
        assertThat(stepEvents.findValuesAsText("cardId")).containsExactly("invoice-review", "voucher-review");
        assertThat(stepEvents.at("/0/details/event/payload/cardUrl").textValue()).isEqualTo(INVOICE_CARD_URL);
        assertThat(stepEvents.at("/1/details/event/payload/cardUrl").isMissingNode()).isTrue();
        assertThat(stepEvents.toString()).contains("Confidential approve").doesNotContain("visibleUserIds");
        var hidden = query.events(LIN, task, "s1", 0, 10).required("items");
        assertThat(hidden.findValuesAsText("offset")).isEqualTo(stepEvents.findValuesAsText("offset"));
        assertThat(hidden.toString()).doesNotContain("invoice-review", "voucher-review", "Confidential approve", INVOICE_CARD_URL);
        for (var event : hidden) assertThat(event.at("/details/event/refresh").asBoolean()).isTrue();
    }

    @Test
    void rejectedInlineCardRollsBackStateAndStepOutputsAndTheSameEventCanBeRetried() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var fixture = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepareRunningStep(fixture);
            f.app.getBean(WorkbenchProperties.class).setMaxFrames(2);
            var wait = inlineWait();
            var oversized = wait.deepCopy();
            var secondStep = oversized.withArray("changes").addObject().put("type", "step.updated").putObject("data");
            secondStep.put("stepId", "s2").put("status", "WAITING_HUMAN");
            secondStep.putArray("humanConfirmations").add(wait.at("/changes/0/data/humanConfirmations/0").deepCopy());
            assertThatThrownBy(() -> ingress.sync(task, oversized)).hasMessage("TOO_MANY_FRAMES");
            var leavesWait = wait.deepCopy();
            leavesWait.withArray("changes").add(f.request("10").at("/changes/0").deepCopy());
            assertThatThrownBy(() -> ingress.sync(task, leavesWait)).hasMessage("HUMAN_CONFIRMATIONS_AMBIGUOUS_WAIT");
            var bad = wait.deepCopy();
            ((ObjectNode) bad.at("/changes/0/data/humanConfirmations/1")).putArray("visibleUserIds").add("non-member");
            assertThatThrownBy(() -> ingress.sync(task, bad)).hasMessage("TASK_ACCESS_DENIED");
            var invalidUrl = wait.deepCopy();
            ((ObjectNode) invalidUrl.at("/changes/0/data/humanConfirmations/1")).put("cardUrl", "http://finance.example");
            assertThatThrownBy(() -> ingress.sync(task, invalidUrl)).hasMessage("INVALID_cardUrl");
            var duplicate = wait.deepCopy();
            ((ObjectNode) duplicate.at("/changes/0/data/humanConfirmations/1")).put("cardId", "invoice-review");
            assertThatThrownBy(() -> ingress.sync(task, duplicate)).hasMessage("INVALID_cardId");
            var noWait = wait.deepCopy();
            ((ObjectNode) noWait.at("/changes/0/data")).put("status", "RUNNING");
            assertThatThrownBy(() -> ingress.sync(task, noWait)).hasMessage("HUMAN_CONFIRMATIONS_NOT_IN_WAIT");
            var noCards = wait.deepCopy();
            ((ObjectNode) noCards.at("/changes/0/data")).putArray("humanConfirmations");
            assertThatThrownBy(() -> ingress.sync(task, noCards)).hasMessage("INVALID_humanConfirmations");
            head(2, 2, 0, 0);
            assertThat(step(query.detail(ZHOU, task, null), "s1").required("status").asText()).isEqualTo("RUNNING");
            assertThat(f.jdbc.queryForObject("SELECT count(*) FROM fin_ex_wb_task_human_card_t WHERE task_id=?", Integer.class, task)).isZero();
            assertThat(query.process(ZHOU, task, "s1", null, 10).required("operations")).isEmpty();
            var ack = ingress.sync(task, wait);
            assertThat(ingress.sync(task, wait)).isEqualTo(ack);
            var conflict = wait.deepCopy();
            ((ObjectNode) conflict.at("/changes/0/data/humanConfirmations/0")).put("title", "Different title");
            assertThatThrownBy(() -> ingress.sync(task, conflict)).hasMessage("EVENT_CONFLICT");
            head(3, 3, 0, 2);
        }
    }

    @Test
    void callbacksDuringTheSameWaitReviseTheAudienceAndOptionsWithoutReopeningHandledCards() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var fixture = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepareRunningStep(fixture);
            ingress.sync(task, f.request("07"));
            var add = inlineWait().put("eventId", "late-cards").put("expectedTaskVersion", "3");
            ((ObjectNode) add.at("/changes/0/data")).remove("status");
            ingress.sync(task, add);
            var revision = inlineWait().put("eventId", "revise").put("expectedTaskVersion", "4");
            var cards = ((ObjectNode) revision.at("/changes/0/data")).withArray("humanConfirmations");
            cards.remove(1);
            var invoice = (ObjectNode) cards.get(0);
            invoice.remove("cardUrl");
            invoice.putArray("visibleUserIds").add(LIN.ownerUserId());
            invoice.withObject("/data").putArray("options").addObject().put("value", "hold").put("label", "Return to preparer");
            var revisionAck = ingress.sync(task, revision);
            assertThat(ingress.sync(task, revision)).isEqualTo(revisionAck);
            head(5, 5, 0, 3);

            var grant = new WorkbenchTaskQueries.StepProcessOptions(null, 10, "humanConfirmations", null, 10);
            var owner = query.stepProcess(LIN, task, "s1", grant);
            var pending = owner.at("/humanConfirmations/pending");
            assertThat(pending.findValuesAsText("cardId")).containsExactly("invoice-review");
            assertThat(pending.at("/0/waitEventId").asText()).isEqualTo("wait-1");
            assertThat(pending.at("/0/data/options")).isEqualTo(invoice.at("/data/options"));
            assertThat(pending.at("/0/cardUrl").isMissingNode()).isTrue();
            assertThat(owner.toString()).doesNotContain("Confidential approve", "voucher-review");
            var previousAudience = query.stepProcess(ZHOU, task, "s1", grant);
            assertThat(previousAudience.at("/humanConfirmations/pending").findValuesAsText("cardId"))
                    .containsExactly("voucher-review");
            assertThat(previousAudience.toString()).doesNotContain("invoice-review", "Return to preparer");
            assertThat(query.events(ZHOU, task, "s1", 0, 5).toString()).doesNotContain("invoice-review", "Return to preparer");
            var queryRows = f.jdbc.queryForMap("""
                    SELECT count(*) AS cards, count(DISTINCT wait_event_id) AS rounds, min(wait_event_id) AS wait_id
                    FROM fin_ex_wb_task_human_card_t WHERE task_id=? AND step_id='s1'
                    """, task);
            assertThat(queryRows).containsEntry("cards", 2L).containsEntry("rounds", 1L).containsEntry("wait_id", "wait-1");

            ingress.sync(task, invoiceReceipt("5"));
            revision.put("eventId", "reopen").put("expectedTaskVersion", "6");
            assertThatThrownBy(() -> ingress.sync(task, revision)).hasMessage("HUMAN_CARD_ALREADY_HANDLED");
            head(6, 6, 0, 3);
            var after = query.stepProcess(LIN, task, "s1", grant).required("humanConfirmations");
            assertThat(after.required("pending")).isEmpty();
            assertThat(after.at("/history/items/0/status").asText()).isEqualTo("HANDLED");
            assertThat(after.at("/history/items/0/canHandle").asBoolean()).isFalse();
            assertThat(after.at("/history/items/0/cardUrl").isMissingNode()).isTrue();
            assertThat(after.at("/history/items/0/displayData")).isEqualTo(invoice.required("data"));
        }
    }

    private ObjectNode invoiceReceipt(String version) {
        var receipt = f.request("07").put("eventId", "booked").put("expectedTaskVersion", version);
        receipt.putArray("changes").addObject().put("type", "step.card_handled").putObject("data")
                .put("stepId", "s1").put("cardId", "invoice-review").put("waitEventId", "wait-1")
                .put("receiptId", "r-booked").put("resultSummary", "Invoice approved");
        return receipt;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void optionalResultDataAcceptsEmptyAndArbitraryObjectsBeforeReturningThemInHistory(boolean relaxed) throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var fixture = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepareRunningStep(fixture);
            var props = f.app.getBean(WorkbenchProperties.class);
            props.setRelaxedWorkflowValidation(relaxed);
            var wait = inlineWait();
            var invoice = (ObjectNode) wait.at("/changes/0/data/humanConfirmations/0/data");
            var voucher = (ObjectNode) wait.at("/changes/0/data/humanConfirmations/1/data");
            var form = voucher.putObject("form").put("question", "是否已上传？").put("note", "尚待填写");
            form.putArray("answer").add("未选择");
            voucher.put("custom", "旧值");
            ingress.sync(task, wait);
            var receipt = invoiceReceipt("3");
            var data = (ObjectNode) receipt.at("/changes/0/data");
            data.remove("resultSummary");
            var json = f.app.getBean(WorkbenchTaskJson.class);
            for (String invalid : List.of("null", "[]", "42", "\"text\"")) {
                data.set("resultData", json.parse(invalid));
                assertThatThrownBy(() -> ingress.sync(task, receipt)).hasMessage("INVALID_resultData");
            }
            data.putObject("resultData");
            ingress.sync(task, receipt);
            var options = new WorkbenchTaskQueries.StepProcessOptions(null, 10, "humanConfirmations", null, 10);
            var item = query.stepProcess(ZHOU, task, "s1", options).at("/humanConfirmations/history/items/0");
            assertThat(item.required("displayData")).isEqualTo(invoice);
            assertThat(item.required("resultData")).isEqualTo(invoice);
            assertThat(item.has("resultSummary")).isFalse();

            props.setMaxBatchBytes(1024);
            receipt.put("eventId", "booked-voucher").put("expectedTaskVersion", "4");
            data.put("cardId", "voucher-review").put("receiptId", "r-voucher");
            var outcome = data.putObject("resultData").put("description", "**复核通过**\n".repeat(200));
            outcome.putObject("form").putNull("note").putArray("answer").add("已上传").add("已复核");
            outcome.putObject("custom").put("confirmed", true);
            outcome.putArray("上传-记录").addObject().put("fileUrl", "https://finance.example/files/IT04M")
                    .put("大小", 123).put("已确认", true).putNull("备注");
            ingress.sync(task, receipt);
            var expected = outcome.deepCopy();
            expected.withObject("/form").put("question", "是否已上传？");
            expected.set("options", voucher.required("options"));
            var history = query.stepProcess(ZHOU, task, "s1", options).at("/humanConfirmations/history/items");
            assertThat(history.findValues("resultData")).containsExactlyInAnyOrder(invoice, expected);
            assertThat(history.findValues("displayData")).containsExactlyInAnyOrder(invoice, voucher);
            var persisted = f.jdbc.queryForMap("SELECT data_json, result_data_json FROM fin_ex_wb_task_human_card_t"
                    + " WHERE task_id=? AND card_id='voucher-review'", task);
            assertThat(json.read((String) persisted.get("data_json"))).isEqualTo(voucher);
            assertThat(json.read((String) persisted.get("result_data_json"))).isEqualTo(outcome);
        }
    }

    private void prepareRunningStep(WorkbenchMonthlyCloseFixture fixture) {
        f = fixture;
        ingress = f.app.getBean(WorkbenchTaskIngress.class);
        query = f.app.getBean(WorkbenchTaskQueries.class);
        task = f.app.getBean(WorkbenchTaskCreation.class).create(f.request("01")).response().required("taskId").asText();
        var plan = f.request("03");
        ((ObjectNode) plan.at("/changes/3/data")).put("status", "RUNNING");
        ingress.sync(task, plan);
    }

    private ObjectNode inlineWait() {
        var wait = f.request("07");
        var cards = ((ObjectNode) wait.at("/changes/0/data")).putArray("humanConfirmations");
        for (String id : List.of("invoice-review", "voucher-review")) {
            var card = cards.addObject().put("cardId", id).put("cardType", "invoiceDecision").put("title", "Review invoice");
            if ("invoice-review".equals(id)) card.put("cardUrl", INVOICE_CARD_URL);
            card.putArray("visibleUserIds").add(ZHOU.ownerUserId());
            var options = card.putObject("data").putArray("options");
            options.addObject().put("value", "approve").put("label", "Confidential approve");
            options.addObject().put("value", "decline").put("label", "Decline");
        }
        return wait;
    }

    @Test
    void stepDetailSeparatesHandledAndPendingCardsAcrossWaitingRounds() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var fixture = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            f = fixture;
            ingress = f.app.getBean(WorkbenchTaskIngress.class);
            task = f.app.getBean(WorkbenchTaskCreation.class).create(f.request("01")).response().path("taskId").asText();
            ingress.sync(task, f.request("03"));
            var member = new AtomicReference<>(ZHOU);
            var http = WebTestClient.bindToController(new WorkbenchTaskController(
                    f.app.getBean(WorkbenchTaskQueries.class), f.app.getBean(WorkbenchTaskSessions.class),
                    new WorkbenchIdentityTrust(member::get), f.app.getBean(WorkbenchTaskLive.class))).build();

            submitCards("wait-1", "invoice", "voucher");
            assertThat(confirmations(http).at("/pending")).isEmpty();
            ingress.sync(task, f.request("07"));
            assertThat(confirmations(http).at("/pending").findValuesAsText("cardId"))
                    .containsExactlyInAnyOrder("invoice", "voucher");

            var handled = f.request("07").put("eventId", "booked-17").put("expectedTaskVersion", "3");
            handled.putArray("changes").addObject().put("type", "step.card_handled").putObject("data")
                    .put("stepId", "s1").put("cardId", "invoice").put("waitEventId", "wait-1")
                    .put("receiptId", "receipt-17").put("handledAt", "2026-11-30T01:05:00Z")
                    .put("resultSummary", "Receipt J17");
            var outcome = ((ObjectNode) handled.at("/changes/0/data")).putObject("resultData");
            outcome.put("decision", "privateMatch").putArray("checks").add(17).add(false).addNull();
            var ack = ingress.sync(task, handled);
            assertThat(ingress.sync(task, handled)).isEqualTo(ack);
            var altered = handled.deepCopy();
            ((ObjectNode) altered.at("/changes/0/data/resultData")).put("decision", "other");
            assertThatThrownBy(() -> ingress.sync(task, altered)).hasMessage("EVENT_CONFLICT");
            assertThat(f.jdbc.queryForObject("SELECT changes_json FROM fin_ex_wb_task_event_t"
                    + " WHERE task_id=? AND source_event_id='booked-17'", String.class, task))
                    .contains("refresh").doesNotContain("privateMatch", "resultData");
            var current = confirmations(http);
            assertThat(current.path("pending").findValuesAsText("cardId")).containsExactly("voucher");
            assertThat(current.at("/history/items/0/cardId").asText()).isEqualTo("invoice");
            assertThat(current.at("/history/items/0/resultSummary").asText()).isEqualTo("Receipt J17");
            assertThat(current.at("/history/items/0/resultData")).isEqualTo(outcome.deepCopy().put("caseRef", "case-17"));
            assertThat(current.at("/history/items/0/displayData")).isEqualTo(f.app.getBean(WorkbenchTaskJson.class)
                    .object().put("caseRef", "case-17"));
            assertThat(current.at("/pending/0").has("resultData")).isFalse();
            assertThat(current.at("/history/items/0/canHandle").booleanValue()).isFalse();
            assertThat(current.at("/history/items/0").has("data")).isFalse();
            member.set(LIN);
            assertThat(confirmations(http).toString()).doesNotContain("invoice", "voucher", "Receipt J17", "privateMatch");

            member.set(ZHOU);
            ingress.sync(task, f.request("10").put("expectedTaskVersion", "4"));
            submitCards("wait-2", "invoice");
            ingress.sync(task, f.request("07").put("eventId", "wait-2").put("expectedTaskVersion", "5"));
            var second = confirmations(http);
            assertThat(second.at("/pending/0/cardId").asText()).isEqualTo("invoice");
            assertThat(second.at("/pending/0/waitEventId").asText()).isEqualTo("wait-2");
            assertThat(second.at("/history/items").findValuesAsText("status"))
                    .containsExactlyInAnyOrder("HANDLED", "CLOSED_UNCONFIRMED");
            verifyHistoryAfterHandoff(http);
        }
    }

    private void verifyHistoryAfterHandoff(WebTestClient http) {
        var handoff = f.request("12").put("expectedTaskVersion", "6");
        ((com.fasterxml.jackson.databind.node.ArrayNode) handoff.get("changes")).remove(0);
        ingress.sync(task, handoff);
        var view = confirmations(http);
        assertThat(view.path("pending")).isEmpty();
        assertThat(view.at("/history/items").findValuesAsText("status"))
                .containsExactlyInAnyOrder("HANDLED", "CLOSED_UNCONFIRMED", "CLOSED_UNCONFIRMED");
        assertThat(view.path("history").toString()).contains("Receipt J17", "case-17");

        var resume = f.request("10").put("eventId", "grant-next").put("agentId", NEXT)
                .put("expectedTaskVersion", "7").put("assignmentVersion", "2");
        var data = (ObjectNode) resume.at("/changes/0/data");
        data.putArray("executingAgents").addObject().put("id", NEXT).put("name", "New executor");
        ingress.sync(task, resume);
        var narrow = f.request("05").put("operationId", "limited-audience").put("agentId", NEXT)
                .put("assignmentVersion", "2").put("firstFrameNo", "1");
        var newCard = (ObjectNode) narrow.at("/frames/2").deepCopy();
        newCard.put("cardId", "invoice").put("waitEventId", "future-round");
        newCard.putArray("visibleUserIds").add(LIN.ownerUserId());
        narrow.putArray("frames").add(newCard).addObject().put("endFlag", true);
        ingress.sync(task, narrow);
        assertThat(confirmations(http).toString()).contains("voucher").doesNotContain("invoice", "Receipt J17", "privateMatch");
    }

    private void submitCards(String wait, String... ids) {
        var batch = f.request("05").put("operationId", "op-" + wait).put("firstFrameNo", "1");
        var frames = batch.putArray("frames");
        for (String id : ids) {
            var card = frames.addObject().put("type", "workbench.step_card").put("cardId", id)
                    .put("purpose", "HUMAN").put("action", "UPSERT").put("appId", "finance")
                    .put("cardType", "review").put("waitEventId", wait).put("title", id);
            card.putArray("visibleUserIds").add(ZHOU.ownerUserId());
            card.putObject("data").put("caseRef", "case-17");
        }
        frames.addObject().put("endFlag", true);
        ingress.sync(task, batch);
    }

    private JsonNode confirmations(WebTestClient http) {
        return http.get().uri("/v1/chat/tasks/" + task + "/steps/s1/process?include=humanConfirmations")
                .exchange().expectStatus().isOk().expectBody(JsonNode.class).returnResult()
                .getResponseBody().required("humanConfirmations");
    }

    @Test
    void completedStepResultLinkCoexistsWithExecutionAndConfirmationHistory() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var fixture = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            f = fixture;
            ingress = f.app.getBean(WorkbenchTaskIngress.class);
            task = f.app.getBean(WorkbenchTaskCreation.class).create(f.request("01")).response().required("taskId").asText();
            ingress.sync(task, f.request("03"));
            submitCards("wait-1", "invoice");
            for (String tx : List.of("07", "10", "11")) ingress.sync(task, f.request(tx));
            var link = "https://finance.example.invalid/vouchers/J17";
            var finish = f.request("12");
            ((ObjectNode) finish.at("/changes/0/data")).put("resultUrl", link);
            var ack = ingress.sync(task, finish);
            assertThat(ingress.sync(task, finish)).isEqualTo(ack);
            var member = new AtomicReference<>(ZHOU);
            var http = WebTestClient.bindToController(new WorkbenchTaskController(
                    f.app.getBean(WorkbenchTaskQueries.class), f.app.getBean(WorkbenchTaskSessions.class),
                    new WorkbenchIdentityTrust(member::get), f.app.getBean(WorkbenchTaskLive.class))).build();
            String steps = "/v1/chat/tasks/" + task + "/steps/";
            http.get().uri(steps + "s1/process?include=humanConfirmations&limit=1").exchange().expectStatus().isOk()
                    .expectBody().jsonPath("$.resultUrl").isEqualTo(link).jsonPath("$.summary").isNotEmpty()
                    .jsonPath("$.executionDetails[0].title").isNotEmpty().jsonPath("$.operations[0].operationId").isNotEmpty()
                    .jsonPath("$.humanConfirmations.history.items[0].cardId").isEqualTo("invoice");

            ingress.sync(task, f.request("13"));
            var noLink = f.request("14");
            ((ObjectNode) noLink.at("/changes/0/data")).remove("resultUrl");
            ingress.sync(task, noLink);
            ingress.sync(task, f.request("15"));
            member.set(LIN);
            http.get().uri(steps + "s1/process").exchange().expectStatus().isOk().expectBody().jsonPath("$.resultUrl").isEqualTo(link);
            http.get().uri(steps + "s2/process").exchange().expectStatus().isOk().expectBody()
                    .jsonPath("$.status").isEqualTo("COMPLETED").jsonPath("$.resultUrl").doesNotHaveJsonPath();
            member.set(new UserContext("demo", "guest", "Guest"));
            http.get().uri(steps + "s1/process").exchange().expectStatus().isNotFound();
        }
    }

    @Test
    void monthlyCloseThroughCommittedCommandsSnapshotsAndPerUserSubscriptions() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var fixture = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            f = fixture;
            create = f.app.getBean(WorkbenchTaskCreation.class);
            query = f.app.getBean(WorkbenchTaskQueries.class);
            live = f.app.getBean(WorkbenchTaskLive.class);
            ingress = f.app.getBean(WorkbenchTaskIngress.class);
            startAndPlan();
            checkMemberVisibilityThroughHttp();
            waitForReview();
            resumeAndHandoff();
            rejectPlanChangesAfterCompletion();
            completeAndRecover();
            contracts.assertAll();
        }
    }

    private void startAndPlan() {
        var first = create.create(f.request("01"));
        task = first.response().required("taskId").textValue();
        assertThat(first.created()).isTrue();
        assertThat(task).matches("task_[0-9a-f]{32}");
        assertThat(first.response()).isEqualTo(f.expected("01").put("taskId", task));
        head(1, 1, 0, -1);
        assertThat(query.list(ZHOU, java.util.Map.of(), 10).at("/items/0/taskId").textValue()).isEqualTo(task);
        ack("02"); head(1, 3, 2, -1);
        ack("03"); head(2, 4, 2, 0);
        ack("04"); head(2, 4, 2, 1);
        ack("05"); head(2, 4, 2, 4);
        assertThat(query.process(ZHOU, task, "s1", null, 10).toString()).contains("case-page").doesNotContain("transit-17");
        ack("06"); head(2, 4, 2, 5);
        ack("04"); head(2, 4, 2, 5); // Retry the first batch after its operation has closed.
    }

    private void checkMemberVisibilityThroughHttp() {
        var current = new AtomicReference<UserContext>();
        var controller = new WorkbenchTaskController(query, f.app.getBean(WorkbenchTaskSessions.class),
                new WorkbenchIdentityTrust(current::get), live);
        var http = WebTestClient.bindToController(controller).build();
        String uri = "/v1/chat/tasks/" + task;
        for (var member : List.of(LIN, ZHOU)) {
            current.set(member);
            http.get().uri(uri).header("X-Tenant-Id", "other").exchange().expectStatus().isOk()
                    .expectBody().jsonPath("$.taskId").isEqualTo(task);
        }
        for (var outsider : List.of(new UserContext("demo", "guest", "Guest"),
                new UserContext("other", LIN.ownerUserId(), "Lin"))) {
            current.set(outsider);
            http.get().uri(uri).header("X-Tenant-Id", "demo").exchange().expectStatus().isNotFound();
            http.get().uri(uri + "/events/stream?scope=TASK&afterSeq=0").accept(MediaType.TEXT_EVENT_STREAM)
                    .header("X-Tenant-Id", "demo").exchange().expectStatus().isNotFound();
        }
        current.set(null);
        http.get().uri(uri).header("X-Tenant-Id", "demo").exchange().expectStatus().isUnauthorized();
    }

    private void waitForReview() {
        var topic = new WorkbenchTaskLive.Topic(task, null);
        StepVerifier.create(live.follow(ZHOU, topic, 4))
                .expectNextMatches(WorkbenchTaskLive.Delivery::idle)
                .then(() -> ack("07"))
                .thenConsumeWhile(WorkbenchTaskLive.Delivery::idle)
                .assertNext(d -> {
                    var item = d.envelope();
                    assertThat(item.required("offset").textValue()).isEqualTo("5");
                    assertThat(item.at("/details/event/changes/0/data/status").textValue()).isEqualTo("WAITING_HUMAN");
                    assertThat(item.at("/details/event/changes/0/data/waitEventId").textValue()).isEqualTo("wait-1");
                    assertThat(item.toString()).doesNotContain("transit-17", "case-17", "visibleUserIds");
                }).thenCancel().verify(Duration.ofSeconds(10));
        head(3, 5, 2, 5);
        var detail = query.detail(ZHOU, task, null);
        assertThat(detail.path("status").textValue()).isEqualTo("RUNNING");
        assertThat(step(detail, "s1").path("status").textValue()).isEqualTo("WAITING_HUMAN");
        assertThat(step(detail, "s2").path("status").textValue()).isEqualTo("RUNNING");
        contracts.assertThat(step(detail, "s1").path("waitEventId").textValue()).as("WAIT detail.s1.waitEventId").isEqualTo("wait-1");
        var review = query.process(ZHOU, task, "s1", null, 10);
        contracts.assertThat(review.path("waitEventId").textValue()).as("WAIT step process.waitEventId").isEqualTo("wait-1");
        assertThat(review.toString()).contains("transit-17", "case-17", "case-page").doesNotContain("visibleUserIds", "_taskVersion");
        assertThat(query.process(LIN, task, "s1", null, 10).toString()).contains("case-page").doesNotContain("transit-17", "case-17");
        for (var user : List.of(ZHOU, LIN)) {
            var page = query.events(user, task, "s1", 2, 2);
            var card = page.at("/items/1/details/event");
            assertThat(page.at("/items/1/offset").textValue()).isEqualTo("4");
            if (user.equals(ZHOU)) assertThat(card.at("/payload/cardId").textValue()).isEqualTo("transit-17");
            else {
                assertThat(card.required("refresh").booleanValue()).isTrue();
                assertThat(card.toString()).doesNotContain("transit-17", "case-17", "wait-1");
            }
            var streamed = subscription(user, "s1", 2, 2);
            assertThat(streamed).containsExactly(page.at("/items/0"), page.at("/items/1"));
        }
        var sessions = f.app.getBean(WorkbenchTaskSessions.class);
        var id = f.request("08").required("requestId").textValue();
        var opened = sessions.open(ZHOU, task, id);
        assertThat(opened.created()).isTrue();
        assertThat(opened.session().relationType()).isEqualTo("PERSONAL");
        assertThat(sessions.open(ZHOU, task, id).created()).isFalse();
        assertThat(sessions.list(ZHOU, task, null, 10).items()).containsExactly(opened.session());
        assertThat(sessions.list(LIN, task, null, 10).items()).isEmpty();
        // 09 is an external product form, not a ChatService command. Neither 08 nor 09 advances Workbench.
        head(3, 5, 2, 5);
    }

    private void resumeAndHandoff() {
        ack("10"); head(4, 6, 2, 5);
        assertThat(query.process(ZHOU, task, "s1", null, 10).toString()).doesNotContain("transit-17", "case-17");
        assertThat(query.events(ZHOU, task, "s1", 3, 1).at("/items/0/details/event/refresh").booleanValue()).isTrue();
        ack("11"); head(4, 6, 2, 7);
        var premature = f.request("12").put("agentId", NEXT);
        assertThatThrownBy(() -> ingress.sync(task, premature)).hasMessage("TASK_ACCESS_DENIED");
        head(4, 6, 2, 7);
        assertThat(step(query.detail(LIN, task, null), "s1").required("status").textValue()).isEqualTo("RUNNING");
        ack("12"); head(5, 7, 2, 7);
        ack("12");
        var entries = f.request("12").at("/changes/0/data").required("executionDetails");
        for (var member : List.of(LIN, ZHOU)) {
            var page = query.process(member, task, "s1", null, 1);
            assertThat(page.required("executionDetails")).isEqualTo(entries);
            assertThat(query.process(member, task, "s1", page.required("nextCursor").textValue(), 1)
                    .required("executionDetails")).isEqualTo(entries);
            assertThat(query.detail(member, task, null).findValue("executionDetails")).isNull();
            var notice = query.events(member, task, null, 6, 1).at("/items/0/details/event/changes/0");
            assertThat(notice.path("refresh").asBoolean()).isTrue();
            assertThat(notice.toString()).doesNotContain("executionDetails", "归档复核记录");
        }
        assertThatThrownBy(() -> query.process(new UserContext("demo", "other", "Other"), task, "s1", null, 1))
                .hasMessage("TASK_RESOURCE_NOT_FOUND");
        var stale = f.request("13").put("agentId", LEAD).put("assignmentVersion", "1");
        assertThatThrownBy(() -> ingress.sync(task, stale)).hasMessage("STALE_ASSIGNMENT");
        var oldLead = f.request("13").put("agentId", LEAD);
        assertThatThrownBy(() -> ingress.sync(task, oldLead)).hasMessage("TASK_ACCESS_DENIED");
        var early = f.request("15").put("eventId", "too-early").put("expectedTaskVersion", "5");
        assertThatThrownBy(() -> ingress.sync(task, early)).hasMessage("TASK_NOT_SETTLED");
        head(5, 7, 2, 7);
        ack("13"); head(6, 8, 2, 7);
        ack("14"); head(7, 9, 2, 7);
        assertThat(query.process(ZHOU, task, "s2", null, 1).has("executionDetails")).isFalse();
        var running = query.detail(ZHOU, task, null);
        assertThat(running.required("status").textValue()).isEqualTo("RUNNING");
        assertThat(running.at("/progress/completed").intValue()).isEqualTo(2);
    }

    private void rejectPlanChangesAfterCompletion() {
        var request = f.request("15");
        var changes = request.withArray("/changes");
        var group = request.objectNode().put("type", "group.upsert");
        group.putObject("data").put("groupId", "rollback-probe").put("title", "Review").put("sortOrder", 99);
        changes.insert(0, group);
        changes.addObject().put("type", "group.removed").putObject("data").put("groupId", "rollback-probe");
        assertThatThrownBy(() -> ingress.sync(task, request)).isInstanceOfSatisfying(WorkbenchTaskFault.class,
                fault -> {
                    assertThat(fault.status()).isEqualTo(400);
                    assertThat(fault.getMessage()).isEqualTo("INVALID_TERMINAL_MUST_BE_LAST");
                });
        assertThat(f.jdbc.queryForObject("SELECT COUNT(*) FROM fin_ex_wb_task_group_t WHERE task_id=? AND group_id=?",
                Integer.class, task, "rollback-probe")).isZero();
        head(7, 9, 2, 7);
    }

    private void completeAndRecover() {
        ack("15"); head(8, 10, 2, 7);
        var done = query.detail(ZHOU, task, "taskProcess");
        assertThat(done.path("status").textValue()).isEqualTo("COMPLETED");
        assertThat(done.path("assignmentVersion").textValue()).isEqualTo("2");
        assertThat(step(done, "s2").path("lastOutputSeq").textValue()).isEqualTo("0");
        checkFinalTaskStream();
        var s1 = query.events(ZHOU, task, "s1", 0, 10);
        assertThat(s1.path("items")).hasSize(7);
        assertThat(s1.toString()).doesNotContain("transit-17", "case-17", "visibleUserIds");
        var replay = create.create(f.request("01"));
        assertThat(replay.created()).isFalse();
        assertThat(replay.response()).isEqualTo(f.expected("01").put("taskId", task));
        ack("15");
        assertThatThrownBy(() -> live.authorize(new UserContext("demo", "stranger", "X"),
                new WorkbenchTaskLive.Topic(task, "s1"), 0)).hasMessage("TASK_RESOURCE_NOT_FOUND");

        assertThat(f.jdbc.update("update fin_ex_wb_task_output_frame_t set expires_at=now()-interval '1 second' "
                + "where task_id=? and operation_id='op-plan' and first_frame_no=1", task)).isEqualTo(1);
        assertThatThrownBy(() -> query.events(ZHOU, task, null, 1, 2)).isInstanceOfSatisfying(WorkbenchTaskFault.class,
                e -> { assertThat(e.status()).isEqualTo(410); assertThat(e.getMessage()).isEqualTo("TASK_REFRESH_REQUIRED"); });
        StepVerifier.create(live.follow(ZHOU, new WorkbenchTaskLive.Topic(task, null), 1))
                .expectErrorMessage("TASK_REFRESH_REQUIRED").verify(Duration.ofSeconds(5));
        var refreshed = query.detail(ZHOU, task, "taskProcess");
        assertThat(refreshed.path("feedSeq").textValue()).isEqualTo("10");
        assertThat(refreshed.at("/taskProcess/operations/0/operationId").textValue()).isEqualTo("op-plan");
        assertThat(refreshed.at("/taskProcess/operations/0/parts").size()).isPositive();
        assertThat(query.events(ZHOU, task, null, 10, 1).path("items")).isEmpty();
        assertThat(query.events(ZHOU, task, "s1", 6, 1).at("/items/0/offset").textValue()).isEqualTo("7");
        ack("02"); head(8, 10, 2, 7);
        assertThat(f.jdbc.update("update fin_ex_wb_task_output_frame_t set expires_at=now()-interval '1 second' "
                + "where task_id=? and operation_id='op-post' and first_frame_no=1", task)).isEqualTo(1);
        assertThatThrownBy(() -> live.authorize(ZHOU, new WorkbenchTaskLive.Topic(task, "s1"), 5))
                .hasMessage("TASK_REFRESH_REQUIRED");
        var history = query.process(ZHOU, task, "s1", null, 10);
        assertThat(history.path("lastOutputSeq").textValue()).isEqualTo("7");
        assertThat(history.path("operations").findValuesAsText("operationId")).containsExactlyInAnyOrder("op-post", "op-check");
        assertThat(history.toString()).contains("J17").doesNotContain("transit-17", "visibleUserIds");
        assertThat(query.events(ZHOU, task, null, 9, 1).at("/items/0/offset").textValue()).isEqualTo("10");
        ack("11"); head(8, 10, 2, 7);
    }

    private void checkFinalTaskStream() {
        var streamed = subscription(ZHOU, null, 0, 10);
        int index = 0;
        for (String tx : List.of("01", "02", "03", "07", "10", "12", "13", "14", "15")) {
            for (var expected : f.transactions.get(tx).required("events")) {
                var next = streamed.get(index++);
                assertThat(next.path("topicId").textValue()).isEqualTo("task:" + task);
                assertThat(next.path("offset")).isEqualTo(expected.required("offset"));
                var event = next.at("/details/event");
                var wanted = expected.at("/details/event");
                assertThat(event.required("kind")).isEqualTo(wanted.required("kind"));
                for (String field : List.of("taskVersion", "operationId", "type", "outputSeq")) {
                    assertThat(event.path(field)).as("transaction %s, %s", tx, field).isEqualTo(wanted.path(field));
                }
            }
        }
        assertThat(index).isEqualTo(10);
    }

    private void ack(String tx) {
        assertThat(ingress.sync(task, f.request(tx))).as("documented ACK for transaction %s", tx)
                .isEqualTo(f.expected(tx));
    }
    private void head(int version, int feed, int taskOutput, int s1) {
        var detail = query.detail(ZHOU, task, null);
        assertThat(detail.path("taskVersion").textValue()).as("business version").isEqualTo("" + version);
        assertThat(detail.path("feedSeq").textValue()).as("merged task feed").isEqualTo("" + feed);
        assertThat(detail.path("lastTaskOutputSeq").textValue()).as("task output").isEqualTo("" + taskOutput);
        if (s1 < 0) assertThat(detail.path("steps")).isEmpty();
        else assertThat(step(detail, "s1").path("lastOutputSeq").textValue()).as("s1 output").isEqualTo("" + s1);
    }
    private static JsonNode step(JsonNode detail, String id) {
        for (var row : detail.required("steps")) if (id.equals(row.required("stepId").textValue())) return row;
        throw new AssertionError("Missing step " + id);
    }
    private List<JsonNode> subscription(UserContext user, String step, long after, int count) {
        return live.follow(user, new WorkbenchTaskLive.Topic(task, step), after).filter(d -> !d.idle())
                .map(WorkbenchTaskLive.Delivery::envelope).take(count).collectList().block(Duration.ofSeconds(10));
    }
}
