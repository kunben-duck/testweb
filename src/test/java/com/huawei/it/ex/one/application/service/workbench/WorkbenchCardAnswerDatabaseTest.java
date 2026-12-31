/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchMonthlyCloseFixture.LIN;
import static com.huawei.it.ex.one.application.service.workbench.WorkbenchMonthlyCloseFixture.ZHOU;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.ChatStreamProperties;
import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.integration.conversation.ChatInteractionRequestRepository;
import com.huawei.it.ex.one.application.integration.conversation.ChatRunRepository;
import com.huawei.it.ex.one.application.integration.conversation.SessionRepository;
import com.huawei.it.ex.one.application.integration.memory.ChatMessageRepository;
import com.huawei.it.ex.one.application.integration.notification.UserNotificationPublisher;
import com.huawei.it.ex.one.application.service.chat.SessionApplicationService;
import com.huawei.it.ex.one.application.service.chat.WorkbenchCardAnswerDelivery;
import com.huawei.it.ex.one.domain.chat.ChatMessage;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.notification.UserNotification;
import com.huawei.it.ex.one.domain.notification.UserNotificationRecipient;
import com.huawei.it.ex.one.infrastructure.memory.ChatMessageMapper;
import com.huawei.it.ex.one.infrastructure.memory.MyBatisChatMessageStore;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@EnabledIfSystemProperty(named = "workbench.monthly.postgres", matches = "true")
class WorkbenchCardAnswerDatabaseTest {
    private static final String CARD_URL = "https://finance.example/render/chat.js";
    private static final String AGENT_URL = "https://finance.example/render/step.js";
    private final List<ChatMessage> saved = new ArrayList<>();
    private final ChatRunRepository runs = mock(ChatRunRepository.class);
    private final UserNotificationPublisher notifications = mock(UserNotificationPublisher.class);
    private WorkbenchMonthlyCloseFixture fixture;
    private WorkbenchTaskIngress ingress;
    private WorkbenchCardAnswers cards;
    private WorkbenchCardAnswerDelivery worker;
    private MyBatisChatMessageStore chatStore;
    private String task;

    @Test
    void groupSummaryIsOneReadOnlyAnswerPerBoundMemberAndOnlyChangesNotify() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepare(f);
            f.app.getBean(WorkbenchProperties.class).setChatCardUrl(CARD_URL);
            var request = group("tax", "2", "6 项成功");
            var ack = ingress.sync(task, request);
            assertThat(ingress.sync(task, request)).isEqualTo(ack);
            worker.drain();
            assertThat(saved).extracting(ChatMessage::sessionId).containsExactlyInAnyOrder("source", "personal");
            var answer = personalSummary();
            assertGroupAnswer(answer, "正常计税", "6 项成功");
            verify(notifications).publish(eq(new UserNotificationRecipient("demo", "u-lin")), any());
            verify(notifications).publish(eq(new UserNotificationRecipient("demo", "u-zhou")), any());

            ingress.sync(task, group("same", "3", "6 项成功"));
            worker.drain();
            verify(notifications, times(2)).publish(any(), any());
            var revision = group("revision", "4", "复核通过");
            ((ObjectNode) revision.at("/changes/0/data")).remove(List.of("title", "sortOrder"));
            ingress.sync(task, revision);
            worker.drain();
            assertGroupAnswer(answer, "正常计税", "复核通过");
            var rename = group("rename", "5", "unused");
            ((ObjectNode) rename.at("/changes/0/data")).put("title", "正常计税复核").remove("summary");
            ingress.sync(task, rename);
            worker.drain();
            assertGroupAnswer(answer, "正常计税复核", "复核通过");
            assertThat(saved).hasSize(2);
            verify(notifications, times(6)).publish(any(), any());

            ingress.sync(task, group("clear", "6", null));
            worker.drain();
            assertThat(push(answer).data()).containsEntry("unavailable", true).doesNotContainKey("message");
            assertThat(cards.enrich(ZHOU, "personal", List.of(answer)).getFirst()).isSameAs(answer);
            assertThat(f.jdbc.queryForObject("SELECT count(*) FROM fin_ex_chat_message_part_t WHERE payload_json IS NOT NULL",
                    Integer.class)).isZero();
            ingress.sync(task, group("restore", "7", "最终结果"));
            worker.drain();
            assertGroupAnswer(answer, "正常计税", "最终结果");
            assertThat(saved).hasSize(2);
        }
    }

    @Test
    void groupSummaryTracksTheFirstActiveStepWhenStepsAreReorderedMovedOrRemoved() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepare(f);
            var initial = group("summary", "2", "review");
            for (String id : List.of("s4", "s3")) {
                initial.withArray("changes").addObject().put("type", "step.upsert").putObject("data")
                        .put("stepId", id).put("groupId", "tax").put("title", id).put("sortOrder", 3).put("status", "PENDING");
            }
            ingress.sync(task, initial);
            worker.drain();
            var answer = personalSummary();
            assertGroupAnswer(answer, "正常计税", "review", "s3");

            var change = f.request("03").put("eventId", "reorder").put("expectedTaskVersion", "3");
            change.putArray("changes").addObject().put("type", "step.updated").putObject("data")
                    .put("stepId", "s4").put("sortOrder", 2);
            ingress.sync(task, change);
            worker.drain();
            assertGroupAnswer(answer, "正常计税", "review", "s4");

            change.put("eventId", "move").put("expectedTaskVersion", "4");
            change.putArray("changes").addObject().put("type", "step.updated").putObject("data")
                    .put("stepId", "s4").put("groupId", "g1");
            ingress.sync(task, change);
            worker.drain();
            assertGroupAnswer(answer, "正常计税", "review", "s3");

            change.put("eventId", "remove").put("expectedTaskVersion", "5");
            change.putArray("changes").addObject().put("type", "step.removed").putObject("data").put("stepId", "s3");
            ingress.sync(task, change);
            worker.drain();
            assertGroupAnswer(answer, "正常计税", "review", null);
            assertThat(saved).hasSize(2);
            verify(notifications, times(8)).publish(any(), any());
        }
    }

    @Test
    void groupSummaryAndPendingCardShareDeliveryButUseSeparateAuthorizationAndRevocation() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepare(f);
            var batch = waitCard("wait-1", "2", "private");
            batch.withArray("changes").add(group("tax", "2", "group only").at("/changes/0"));
            ingress.sync(task, batch);
            worker.drain();
            var personal = saved.stream().filter(m -> m.sessionId().equals("personal")).toList();
            var mine = cards.enrich(ZHOU, "personal", personal);
            assertThat(mine).hasSize(2);
            assertThat(mine).extracting(m -> m.parts().getFirst().payload().get("canHandle"))
                    .containsExactlyInAnyOrder(true, false);
            var owner = saved.stream().filter(m -> m.sessionId().equals("source")).toList();
            assertThat(owner).hasSize(1);
            assertThat(cards.enrich(LIN, "source", owner).getFirst().parts().getFirst().payload().toString())
                    .contains("group only").doesNotContain("private");
            var answer = personalSummary();
            var revoke = group("revoke", "3", "updated");
            revoke.withArray("changes").addObject().put("type", "task.updated").putObject("data").putArray("participants");
            ingress.sync(task, revoke);
            assertThat(push(answer).data()).containsEntry("unavailable", true);
            worker.drain();
            assertThat(cards.enrich(ZHOU, "personal", personal)).allSatisfy(m ->
                    assertThat(m.parts().getFirst().visible()).isFalse());
            assertThat(cards.enrich(LIN, "source", owner).getFirst().parts().getFirst().payload().toString())
                    .contains("updated");
        }
    }

    @Test
    void taskUpdatesRefreshExistingSummariesAndConfirmationsWithoutReplacingCardStatus() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepare(f);
            f.jdbc.update("UPDATE fin_ex_wb_task_t SET started_at=now()-interval '1 hour' WHERE task_id=?", task);
            var batch = waitCard("wait-1", "2", "private");
            batch.withArray("changes").add(group("tax", "2", "summary").at("/changes/0"));
            ingress.sync(task, batch);
            worker.drain();
            var summary = personalSummary();
            var human = saved.stream().filter(m -> "workbench.human.reference".equals(m.parts().getFirst().sourceType()))
                    .findFirst().orElseThrow();
            var update = f.request("03").put("eventId", "pause").put("expectedTaskVersion", "3");
            update.putArray("changes").addObject().put("type", "task.updated").putObject("data")
                    .put("title", "月结复核").put("status", "PAUSED");
            ingress.sync(task, update);
            worker.drain();
            verify(notifications, times(6)).publish(any(), any());
            var queries = f.app.getBean(WorkbenchTaskQueries.class);
            var detail = queries.detail(ZHOU, task, null);
            assertThat(queries.list(ZHOU, Map.of(), 10).at("/items/0/elapsedSeconds").asLong()).isGreaterThanOrEqualTo(3599);
            assertThat(detail.at("/groups/1/elapsedSeconds")).isEqualTo(detail.required("elapsedSeconds"));
            assertThat(detail.at("/steps/0/elapsedSeconds").asLong()).isLessThan(3599);
            var pending = confirmations().at("/pending/0");
            assertThat(pending.required("status").asText()).isEqualTo("PENDING");
            assertThat(pending.has("elapsedSeconds")).isFalse();
            assertThat(((JsonNode) push(human).data().get("message")).at("/parts/0/payload/diyCardScene")).isEqualTo(pending);
            var scene = ((JsonNode) push(summary).data().get("message")).at("/parts/0/payload/diyCardScene");
            assertThat(scene.required("elapsedSeconds").asLong()).isGreaterThanOrEqualTo(3599);
            for (var card : List.of(pending, scene, detail.at("/groups/1"))) {
                assertThat(card.required("taskTitle").asText()).isEqualTo("月结复核");
                assertThat(card.required("taskStatus").asText()).isEqualTo("PAUSED");
                assertThat(card.required("responsibleAgent")).isEqualTo(detail.required("responsibleAgent"));
            }
            ingress.sync(task, update.put("eventId", "unchanged").put("expectedTaskVersion", "4"));
            assertThat(f.app.getBean(WorkbenchCardAnswerStore.class).dueAnswers(Map.of("now", Instant.now()))).isEmpty();
            update.put("eventId", "assign").put("expectedTaskVersion", "5");
            update.putArray("changes").addObject().put("type", "task.assigned").putObject("data")
                    .putObject("responsibleAgent").put("id", "recon-agent").put("name", "对账助手");
            ingress.sync(task, update);
            worker.drain();
            verify(notifications, times(9)).publish(any(), any());
            assertThat(saved).hasSize(3);
            var history = cards.enrich(ZHOU, "personal", List.of(summary, human));
            for (var message : history) {
                var card = (JsonNode) message.parts().getFirst().payload().get("diyCardScene");
                assertThat(card.at("/responsibleAgent/name").asText()).isEqualTo("对账助手");
                assertThat(card.has("elapsedSeconds")).isEqualTo(message.id().equals(summary.id()));
            }
        }
    }

    @Test
    void groupDeliveryWaitsForIdleAndRemovalInvalidatesTheExistingAnswer() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepare(f);
            var invalid = group("fail", "2", "rollback");
            invalid.withArray("changes").addObject().put("type", "unknown").putObject("data");
            assertThatThrownBy(() -> ingress.sync(task, invalid)).isInstanceOf(WorkbenchTaskFault.class);
            assertThat(f.jdbc.queryForList("SELECT * FROM fin_ex_wb_task_group_msg_t")).isEmpty();
            var start = group("start", "2", "first");
            start.withArray("changes").add(group("last", "2", "latest").at("/changes/0"));
            ingress.sync(task, start);
            when(runs.findActiveBySession(any(), any(), any())).thenReturn(Optional.of(mock(ChatRun.class)));
            worker.drain();
            assertThat(saved).isEmpty();
            when(runs.findActiveBySession(any(), any(), any())).thenReturn(Optional.empty());
            f.jdbc.update("UPDATE fin_ex_wb_task_group_msg_t SET deliver_after=now()");
            worker.drain();
            var answer = personalSummary();
            assertGroupAnswer(answer, "正常计税", "latest");
            var remove = group("remove", "3", null);
            remove.putArray("changes").addObject().put("type", "group.removed").putObject("data").put("groupId", "tax");
            ingress.sync(task, remove);
            worker.drain();
            assertThat(saved).hasSize(2);
            assertThat(push(answer).data()).containsEntry("unavailable", true);
            verify(notifications, times(4)).publish(any(), any());
        }
    }

    @Test
    void registrationsAcrossPagesAreAtomicAndDoNotCreateSessions() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepare(f);
            link("other", "u-zhou", "PERSONAL");
            link("unrelated", "non-member", "PERSONAL");
            var batch = f.request("03").put("eventId", "bulk").put("expectedTaskVersion", "2");
            var changes = batch.putArray("changes");
            for (int i = 0; i < 90; i++) {
                changes.addObject().put("type", "group.upsert").putObject("data").put("groupId", "bulk-" + i)
                        .put("title", "Tax").put("sortOrder", i + 10).put("summary", "Done");
            }
            String count = "SELECT count(*) FROM fin_ex_wb_task_group_msg_t";
            var tx = new TransactionTemplate(f.app.getBean(PlatformTransactionManager.class));
            tx.executeWithoutResult(status -> {
                ingress.sync(task, batch);
                assertThat(f.jdbc.queryForObject(count, Integer.class)).isEqualTo(270);
                status.setRollbackOnly();
            });
            assertThat(f.jdbc.queryForObject(count, Integer.class)).isZero();
            ingress.sync(task, batch);
            assertThat(f.jdbc.queryForObject(count, Integer.class)).isEqualTo(270);
            assertThat(f.jdbc.queryForObject(count + " WHERE session_id='unrelated'", Integer.class)).isZero();
            assertThat(f.jdbc.queryForObject("SELECT count(*) FROM fin_ex_chat_session_t", Integer.class)).isEqualTo(4);
        }
    }

    private ObjectNode group(String event, String version, String summary) {
        var request = fixture.request("03").put("eventId", event).put("expectedTaskVersion", version);
        request.putArray("changes").addObject().put("type", "group.upsert").putObject("data")
                .put("groupId", "tax").put("title", "正常计税").put("sortOrder", 3).put("summary", summary);
        return request;
    }

    private ChatMessage personalSummary() {
        return saved.stream().filter(m -> "personal".equals(m.sessionId()))
                .filter(m -> "workbench.group.reference".equals(m.parts().getFirst().sourceType())).findFirst().orElseThrow();
    }

    private void assertGroupAnswer(ChatMessage answer, String title, String summary) {
        assertGroupAnswer(answer, title, summary, null);
    }

    private void assertGroupAnswer(ChatMessage answer, String title, String summary, String stepId) {
        var raw = chatStore.findByOwnerAndId("demo", "u-zhou", answer.id()).orElseThrow();
        assertThat(raw.role()).isEqualTo("assistant");
        assertThat(raw.runId()).isNull();
        assertThat(raw.parts().getFirst().payload()).isEmpty();
        var part = cards.enrich(ZHOU, "personal", List.of(raw)).getFirst().parts().getFirst();
        assertThat(part.id()).isEqualTo(answer.parts().getFirst().id());
        assertThat(part.title()).isEqualTo(title);
        assertThat(part.sourceType()).isEqualTo("diyCardScene");
        assertThat(part.payload()).containsEntry("canHandle", false).doesNotContainKey("workbenchStatus");
        var codec = fixture.app.getBean(WorkbenchTaskJson.class);
        var expected = codec.object().put("type", "GROUP_SUMMARY").put("taskId", task).put("stepId", stepId).put("groupId", "tax")
                .put("title", title).put("summary", summary).put("taskTitle", fixture.request("01").path("title").asText())
                .put("taskStatus", "RUNNING");
        expected.putObject("responsibleAgent").put("name", "月结主责");
        var detail = fixture.app.getBean(WorkbenchTaskQueries.class).detail(ZHOU, task, null);
        var group = detail.at("/groups/1");
        assertThat(group.required("stepId")).isEqualTo(expected.required("stepId"));
        assertThat(group.required("elapsedSeconds")).isEqualTo(detail.required("elapsedSeconds"));
        var stored = codec.read(fixture.jdbc.queryForObject("SELECT payload_json FROM fin_ex_chat_message_part_t WHERE id=?",
                String.class, part.id()));
        var pushed = (JsonNode) push(answer).data().get("message");
        // The running task can cross a second boundary between persistence, history and push.
        for (var payload : List.of(stored, codec.tree(part.payload()), pushed.at("/parts/0/payload"))) {
            var scene = (ObjectNode) payload.required("diyCardScene");
            assertThat(scene.required("elapsedSeconds").asLong(-1)).isNotNegative();
            scene.remove("elapsedSeconds");
            assertThat(scene).isEqualTo(expected);
            assertThat(payload).isEqualTo(stored);
        }
        assertThat(stored.path("cardUrl").textValue()).isEqualTo(fixture.app.getBean(WorkbenchProperties.class).getChatCardUrl());
        assertThat(pushed.path("messageId").textValue()).isEqualTo(answer.id());
    }

    @Test
    void onePrivateAnswerMergesTheReceiptIntoTheLatestRevisionWithoutMovingTheLeaf() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepare(f);
            var initial = waitCard("wait-1", "2", "draft");
            var ack = ingress.sync(task, initial);
            assertThat(ingress.sync(task, initial)).isEqualTo(ack);
            assertThat(f.jdbc.queryForList("SELECT session_id FROM fin_ex_wb_task_card_msg_t", String.class))
                    .containsExactly("personal");
            when(runs.findActiveBySession(any(), any(), any())).thenReturn(Optional.of(mock(ChatRun.class)));
            worker.drain();
            assertThat(saved).isEmpty();
            when(runs.findActiveBySession(any(), any(), any())).thenReturn(Optional.empty());
            f.jdbc.update("UPDATE fin_ex_wb_task_card_msg_t SET deliver_after=now()");
            worker.drain();
            worker.drain();
            assertThat(saved).hasSize(1);
            var answer = saved.getFirst();
            assertThat(answer.role()).isEqualTo("assistant");
            assertThat(answer.runId()).isNull();
            assertThat(answer.parts().getFirst().visible()).isFalse();
            assertThat(answer.parts().getFirst().payload()).isEmpty();
            assertScene("PENDING", "{\"ref\":\"draft\"}");

            ingress.sync(task, waitCard("revise", "3", "latest"));
            worker.drain();
            assertScene("PENDING", "{\"ref\":\"latest\"}");
            var handled = f.request("07").put("eventId", "receipt").put("expectedTaskVersion", "4");
            handled.putArray("changes").addObject().put("type", "step.card_handled").putObject("data")
                    .put("stepId", "s1").put("cardId", "invoice").put("waitEventId", "wait-1")
                    .put("receiptId", "record").put("resultSummary", "approved")
                    .putObject("resultData").put("approved", true).putNull("remark").putArray("rows").add(1).add(2);
            ingress.sync(task, handled);
            worker.drain();
            assertThat(saved).containsExactly(answer);
            assertScene("HANDLED", "{\"ref\":\"latest\",\"approved\":true,\"remark\":null,\"rows\":[1,2]}");
            assertThat(f.jdbc.queryForObject("SELECT count(*) FROM fin_ex_chat_message_part_t", Integer.class)).isOne();
            verify(notifications, times(3)).publish(eq(new UserNotificationRecipient("demo", "u-zhou")),
                    eq(new UserNotification("session.card.updated", Map.of("sessionId", "personal", "messageId", answer.id()))));
            assertThat(cards.enrich(LIN, "source", saved).getFirst()).isSameAs(answer);
            f.jdbc.update("DELETE FROM fin_ex_wb_task_member_t WHERE task_id=? AND user_id='u-zhou'", task);
            assertThat(cards.enrich(ZHOU, "personal", saved).getFirst()).isSameAs(answer);
            assertThat(push().data()).containsEntry("unavailable", true).doesNotContainKey("message");
        }
    }

    @Test
    void partialReceiptMatchesStepHistoryBeforeAndAfterDeliveryAndForOldMessageSnapshots() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepare(f);
            var wait = waitCard("wait-1", "2", "J17");
            f.app.getBean(WorkbenchProperties.class).setChatCardUrl(CARD_URL);
            ((ObjectNode) wait.at("/changes/0/data/humanConfirmations/0"))
                    .put("cardUrl", AGENT_URL).put("title", "Invoice review");
            var original = (ObjectNode) wait.at("/changes/0/data/humanConfirmations/0/data");
            original.putObject("invoice").put("name", "VAT").put("status", "pending");
            original.put("remark", "draft").putArray("buttons").add("approve");
            ingress.sync(task, wait);
            worker.drain();
            assertScene("PENDING", original.toString(), CARD_URL);

            var handled = f.request("07").put("eventId", "receipt").put("expectedTaskVersion", "3");
            var receipt = handled.putArray("changes").addObject().put("type", "step.card_handled").putObject("data")
                    .put("stepId", "s1").put("cardId", "invoice").put("waitEventId", "wait-1")
                    .put("receiptId", "record").put("handledBy", "u-zhou").put("handledAt", "2026-12-25T10:30:00Z")
                    .put("resultSummary", "Approved").putObject("resultData");
            receipt.putObject("invoice").put("status", "approved");
            receipt.putNull("remark").putArray("buttons");
            ingress.sync(task, handled);

            var item = confirmations().at("/history/items/0");
            assertThat(item.required("cardUrl").textValue()).isEqualTo(AGENT_URL);
            assertThat(item.required("handledBy").textValue()).isEqualTo("u-zhou");
            assertThat(item.required("handledAt").textValue()).isEqualTo("2026-12-25T10:30:00Z");
            assertThat(item.required("resultSummary").textValue()).isEqualTo("Approved");
            assertThat(item.path("displayData")).isEqualTo(original);
            var merged = item.required("resultData");
            assertThat(merged).isEqualTo(f.app.getBean(WorkbenchTaskJson.class).read("""
                    {"ref":"J17","invoice":{"name":"VAT","status":"approved"},"remark":null,"buttons":[]}
                    """));
            assertReadOnlyScene(item);
            worker.drain();
            assertScene("HANDLED", merged.toString(), CARD_URL);
            // A pre-upgrade Part holds only the raw receipt, even though delivery has finished.
            var legacy = f.app.getBean(WorkbenchTaskJson.class).object().set("diyCardScene", receipt);
            f.jdbc.update("UPDATE fin_ex_chat_message_part_t SET payload_json=? WHERE id=?",
                    legacy.toString(), saved.getFirst().parts().getFirst().id());
            assertReadOnlyScene(item);
        }
    }

    private JsonNode confirmations() {
        var options = new WorkbenchTaskQueries.StepProcessOptions(null, 10, "humanConfirmations", null, 10);
        return fixture.app.getBean(WorkbenchTaskQueries.class).stepProcess(ZHOU, task, "s1", options)
                .required("humanConfirmations");
    }

    private void assertReadOnlyScene(JsonNode expected) {
        var part = cards.enrich(ZHOU, "personal", saved).getFirst().parts().getFirst();
        assertThat(part.payload()).containsEntry("workbenchStatus", "HANDLED")
                .containsEntry("cardUrl", CARD_URL)
                .containsEntry("canHandle", false).containsEntry("diyCardScene", expected);
        var message = (JsonNode) push().data().get("message");
        assertThat(message.at("/parts/0/payload/cardUrl").textValue()).isEqualTo(CARD_URL);
        assertThat(message.at("/parts/0/payload/diyCardScene")).isEqualTo(expected);
        assertThat(message.at("/parts/0/payload/canHandle").booleanValue()).isFalse();
    }

    @Test
    void privateAnswerUsesOnlyConfiguredRendererEvenWhenAgentSuppliesAnotherUrl() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepare(f);
            var initial = waitCard("wait-1", "2", "J17");
            ((ObjectNode) initial.at("/changes/0/data/humanConfirmations/0")).put("cardUrl", AGENT_URL);
            ingress.sync(task, initial);
            worker.drain();
            assertScene("PENDING", "{\"ref\":\"J17\"}");

            f.app.getBean(WorkbenchProperties.class).setChatCardUrl(CARD_URL);
            var revision = waitCard("change-url", "3", "J17");
            ((ObjectNode) revision.at("/changes/0/data/humanConfirmations/0")).put("cardUrl", AGENT_URL);
            ingress.sync(task, revision);
            worker.drain();
            assertScene("PENDING", "{\"ref\":\"J17\"}", CARD_URL);

            ingress.sync(task, waitCard("update", "4", "J18"));
            worker.drain();
            assertScene("PENDING", "{\"ref\":\"J18\"}", CARD_URL);
            assertThat(saved).hasSize(1);
            verify(notifications, times(3)).publish(any(), any());
        }
    }

    @Test
    void summaryOnlyReceiptNeverReopensThePreviousFormEvenBeforeTheDeliveryWorkerRuns() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepare(f);
            ingress.sync(task, waitCard("wait-1", "2", "editable"));
            worker.drain();
            assertScene("PENDING", "{\"ref\":\"editable\"}");
            var handled = f.request("07").put("eventId", "receipt").put("expectedTaskVersion", "3");
            handled.putArray("changes").addObject().put("type", "step.card_handled").putObject("data")
                    .put("stepId", "s1").put("cardId", "invoice").put("waitEventId", "wait-1")
                    .put("receiptId", "record").put("resultSummary", "approved");
            var ack = ingress.sync(task, handled);
            var before = ((JsonNode) push().data().get("message")).at("/parts/0/payload");
            assertThat(before.path("canHandle").booleanValue()).isFalse();
            assertThat(before.path("resultSummary").textValue()).isEqualTo("approved");
            assertThat(before.path("diyCardScene")).isEqualTo(confirmations().at("/history/items/0"));
            assertThat(before.at("/diyCardScene/displayData/ref").textValue()).isEqualTo("editable");
            assertThat(before.required("diyCardScene").has("resultData")).isFalse();
            worker.drain();
            assertThat(ingress.sync(task, handled)).isEqualTo(ack);
            worker.drain();
            assertThat(saved).hasSize(1);
            assertScene("HANDLED", "{\"ref\":\"editable\"}");
            verify(notifications, times(2)).publish(any(), any());
        }
    }

    @Test
    void earlyFrameNeedsItsActualWaitAndClosingItOnlyRefreshesTheSameAnswer() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepare(f);
            f.app.getBean(WorkbenchProperties.class).setChatCardUrl(CARD_URL);
            for (String id : List.of("04", "05", "06")) ingress.sync(task, f.request(id));
            worker.drain();
            assertThat(saved).isEmpty();
            ingress.sync(task, f.request("07"));
            worker.drain();
            assertThat(saved).hasSize(1);
            assertScene("PENDING", "{\"caseRef\":\"case-17\"}", CARD_URL);
            ingress.sync(task, f.request("10"));
            worker.drain();
            assertThat(saved).hasSize(1);
            assertScene("CLOSED_UNCONFIRMED", "{\"caseRef\":\"case-17\"}", CARD_URL);
        }
    }

    @Test
    void withdrawalKeepsTheLastAuthorizedCardReadOnlyInTheSameMessage() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepare(f);
            f.app.getBean(WorkbenchProperties.class).setChatCardUrl(CARD_URL);
            for (String id : List.of("04", "05", "07")) ingress.sync(task, f.request(id));
            worker.drain();
            assertScene("PENDING", "{\"caseRef\":\"case-17\"}", CARD_URL);
            var remove = f.request("06");
            remove.putArray("frames").addObject().put("type", "workbench.step_card")
                    .put("cardId", "transit-17").put("purpose", "HUMAN").put("action", "REMOVE");
            ingress.sync(task, remove);
            worker.drain();
            assertThat(saved).hasSize(1);
            assertScene("WITHDRAWN", "{\"caseRef\":\"case-17\"}", CARD_URL);
            verify(notifications, times(2)).publish(any(), any());
        }
    }

    @Test
    void receiptUpdatesOnlyItsOwnCardAndReusingItsIdInANewWaitCreatesAnotherAnswer() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepare(f);
            var initial = waitCard("wait-1", "2", "first");
            var other = waitCard("wait-1", "2", "other");
            ((ObjectNode) other.at("/changes/0/data/humanConfirmations/0")).put("cardId", "other");
            ((ObjectNode) initial.at("/changes/0/data")).withArray("humanConfirmations")
                    .add(other.at("/changes/0/data/humanConfirmations/0"));
            ingress.sync(task, initial);
            worker.drain();
            assertThat(saved).hasSize(2);
            var handled = f.request("07").put("eventId", "receipt").put("expectedTaskVersion", "3");
            handled.putArray("changes").addObject().put("type", "step.card_handled").putObject("data")
                    .put("stepId", "s1").put("cardId", "invoice").put("waitEventId", "wait-1").put("receiptId", "record");
            ingress.sync(task, handled);
            worker.drain();
            var pair = confirmations();
            assertThat(pair.at("/pending/0/cardId").textValue()).isEqualTo("other");
            assertThat(pair.at("/history/items/0/cardId").textValue()).isEqualTo("invoice");
            assertThat(cards.enrich(ZHOU, "personal", saved))
                    .extracting(m -> m.parts().getFirst().payload().get("diyCardScene"))
                    .containsExactlyInAnyOrder(pair.at("/history/items/0"), pair.at("/pending/0"));
            ingress.sync(task, f.request("10").put("expectedTaskVersion", "4"));
            ingress.sync(task, waitCard("wait-1", "5", "again").put("eventId", "wait-2"));
            worker.drain();
            assertThat(saved).hasSize(3);
            var latest = (JsonNode) push(saved.getLast()).data().get("message");
            assertThat(latest.at("/parts/0/payload/diyCardScene")).isEqualTo(confirmations().at("/pending/0"));
            assertThat(latest.at("/parts/0/payload/diyCardScene/waitEventId").asText()).isEqualTo("wait-2");
        }
    }

    @Test
    void rejectedBatchDoesNotLeaveAnAnswerAndChangingTheAudienceHidesOldContents() throws Exception {
        try (var pg = new WorkbenchMonthlyClosePostgresFixture(); var f = new WorkbenchMonthlyCloseFixture(pg.dataSource)) {
            prepare(f);
            var invalid = waitCard("wait-1", "2", "invalid");
            invalid.withArray("changes").addObject().put("type", "unknown").putObject("data");
            assertThatThrownBy(() -> ingress.sync(task, invalid)).isInstanceOf(WorkbenchTaskFault.class);
            assertThat(f.jdbc.queryForList("SELECT * FROM fin_ex_wb_task_card_msg_t")).isEmpty();
            ingress.sync(task, waitCard("wait-1", "2", "first"));
            worker.drain();
            var changed = waitCard("narrow", "3", "private");
            ((ObjectNode) changed.at("/changes/0/data/humanConfirmations/0")).putArray("visibleUserIds").add("u-lin");
            ingress.sync(task, changed);
            assertThat(cards.enrich(ZHOU, "personal", saved).getFirst()).isSameAs(saved.getFirst());
            assertThat(f.jdbc.queryForList("SELECT session_id FROM fin_ex_wb_task_card_msg_t", String.class))
                    .containsExactlyInAnyOrder("source", "personal");
        }
    }

    private void prepare(WorkbenchMonthlyCloseFixture f) throws Exception {
        fixture = f;
        var ddl = WorkbenchMonthlyClosePostgresFixture.resource("db/init-20260718.sql");
        f.jdbc.execute(ddl.substring(ddl.indexOf("CREATE TABLE IF NOT EXISTS fin_ex_chat_message_t ("),
                ddl.indexOf("CREATE TABLE IF NOT EXISTS fin_ex_message_feedback_t (")).replace("NVARCHAR2(", "VARCHAR("));
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(f.jdbc.getDataSource());
        factory.setMapperLocations(new ClassPathResource("mapper/memory/ChatMessageMapper.opengauss.xml"));
        var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(ChatMessageMapper.class);
        chatStore = new MyBatisChatMessageStore(mapper, f.app.getBean(ObjectMapper.class), new ChatStreamProperties());
        ingress = f.app.getBean(WorkbenchTaskIngress.class);
        cards = f.app.getBean(WorkbenchCardAnswers.class);
        task = f.app.getBean(WorkbenchTaskCreation.class).create(f.request("01")).response().path("taskId").asText();
        ingress.sync(task, f.request("03"));
        link("personal", "u-zhou", "PERSONAL");
        link("source", "u-lin", "SOURCE");
        var repo = mock(SessionRepository.class);
        when(repo.nextNodeOrder(any(), any(), any())).thenReturn(1L, 2L, 3L, 4L);
        Map.of("personal", "u-zhou", "source", "u-lin").forEach((id, user) -> {
            var session = mock(ChatSession.class);
            when(session.id()).thenReturn(id);
            when(session.status()).thenReturn("ACTIVE");
            when(session.tenantId()).thenReturn("demo");
            when(session.userId()).thenReturn(user);
            when(repo.lockAndFindForMessageMutation("demo", user, id)).thenReturn(session);
        });
        var messages = mock(ChatMessageRepository.class);
        when(messages.save(any())).thenAnswer(call -> {
            ChatMessage answer = call.getArgument(0);
            saved.add(answer);
            return chatStore.save(answer);
        });
        var chat = new SessionApplicationService(repo, messages, (type, context) -> WorkbenchTaskJson.newId(type),
                null, null, null, null, null, null, null);
        worker = new WorkbenchCardAnswerDelivery(f.app.getBean(WorkbenchCardAnswerStore.class), cards, chat, runs,
                mock(ChatInteractionRequestRepository.class), notifications, f.app.getBean(PlatformTransactionManager.class));
    }

    private void link(String session, String user, String relation) {
        fixture.jdbc.update("INSERT INTO fin_ex_chat_session_t VALUES (?,'demo',?,'ACTIVE')", session, user);
        fixture.jdbc.update("INSERT INTO fin_ex_wb_task_session_t VALUES (?,?,'demo',?,?,?,now(),now())",
                session, task, user, relation, session);
    }

    private ObjectNode waitCard(String event, String version, String text) {
        var wait = fixture.request("07").put("eventId", event).put("expectedTaskVersion", version);
        var data = (ObjectNode) wait.at("/changes/0/data");
        if (!event.equals("wait-1")) data.remove("status");
        var card = data.putArray("humanConfirmations").addObject().put("cardId", "invoice").put("cardType", "decision");
        card.putArray("visibleUserIds").add("u-zhou");
        card.putObject("data").put("ref", text);
        return wait;
    }

    private UserNotification push() {
        return push(saved.getFirst());
    }

    private UserNotification push(ChatMessage answer) {
        return cards.notification(ZHOU, new UserNotification(WorkbenchCardAnswers.UPDATED,
                Map.of("sessionId", "personal", "messageId", answer.id())));
    }

    private void assertScene(String status, String json) {
        assertScene(status, json, null);
    }

    private void assertScene(String status, String json, String cardUrl) {
        var codec = fixture.app.getBean(WorkbenchTaskJson.class);
        boolean pending = "PENDING".equals(status);
        var expected = confirmations().at(pending ? "/pending/0" : "/history/items/0");
        assertThat(expected.required("taskId").textValue()).isEqualTo(task);
        assertThat(expected.required("stepId").textValue()).isEqualTo("s1");
        assertThat(expected.required("taskTitle")).isEqualTo(fixture.request("01").required("title"));
        assertThat(expected.required("taskStatus").asText()).isEqualTo("RUNNING");
        assertThat(expected.required("responsibleAgent")).isEqualTo(codec.object().put("name", "月结主责"));
        assertThat(expected.has("elapsedSeconds")).isFalse();
        assertThat(expected.required("status").textValue()).isEqualTo(status);
        assertThat(expected.required("canHandle").booleanValue()).isEqualTo(pending);
        String historyField = expected.has("resultData") ? "resultData" : "displayData";
        assertThat(expected.required(pending ? "data" : historyField)).isEqualTo(codec.read(json));
        var stored = codec.read(fixture.jdbc.queryForObject(
                "SELECT payload_json FROM fin_ex_chat_message_part_t WHERE id=?", String.class, saved.getFirst().parts().getFirst().id()));
        assertThat(stored.path("diyCardScene")).isEqualTo(expected);
        assertThat(stored.required("canHandle")).isEqualTo(expected.required("canHandle"));
        assertThat(stored.path("resultSummary")).isEqualTo(expected.path("resultSummary"));
        assertThat(stored.has("cardUrl")).isEqualTo(cardUrl != null);
        assertThat(stored.path("cardUrl").textValue()).isEqualTo(cardUrl);
        assertThat(stored.path("workbenchStatus").asText()).isEqualTo(status);
        var raw = chatStore.findByOwnerAndId("demo", "u-zhou", saved.getFirst().id()).orElseThrow();
        assertThat(raw.parts().getFirst().payload()).isEmpty();
        var view = cards.enrich(ZHOU, "personal", List.of(raw)).getFirst();
        var part = view.parts().getFirst();
        assertThat(view.id()).isEqualTo(saved.getFirst().id());
        assertThat(part.id()).isEqualTo(saved.getFirst().parts().getFirst().id());
        assertThat(part.sourceType()).isEqualTo("diyCardScene");
        assertThat(codec.tree(part.payload())).isEqualTo(stored);
        var message = (JsonNode) push().data().get("message");
        assertThat(message.path("messageId").asText()).isEqualTo(view.id());
        assertThat(message.at("/parts/0/partId").asText()).isEqualTo(part.id());
        assertThat(message.at("/parts/0/payload")).isEqualTo(stored);
    }
}
