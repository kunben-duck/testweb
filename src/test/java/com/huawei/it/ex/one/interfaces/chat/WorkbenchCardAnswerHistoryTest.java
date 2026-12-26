/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.facade.ChatSessionFacade;
import com.huawei.it.ex.one.application.service.chat.ChatFeedbackApplicationService;
import com.huawei.it.ex.one.application.service.chat.ChatRunApplicationService;
import com.huawei.it.ex.one.application.service.routing.IntentFeedbackHistoryService;
import com.huawei.it.ex.one.application.service.security.PermissionChecker;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchCardAnswerStore;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchCardAnswers;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatMessage;
import com.huawei.it.ex.one.domain.chat.ChatMessagePage;
import com.huawei.it.ex.one.domain.chat.ChatMessagePart;
import com.huawei.it.ex.one.domain.chat.ChatSession;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

class WorkbenchCardAnswerHistoryTest {
    @Test
    void chatCardUrlIsOptionalAndBindsFromEnvironmentOrFullPropertyName() throws IOException {
        var env = new MockEnvironment();
        new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                .forEach(env.getPropertySources()::addLast);
        assertThat(Binder.get(env).bind("financeex.workbench", WorkbenchProperties.class).get().getChatCardUrl())
                .isNullOrEmpty();
        env.setProperty("FINANCEEX_WORKBENCH_CHAT_CARD_URL", "https://example.org/env.js");
        assertThat(Binder.get(env).bind("financeex.workbench", WorkbenchProperties.class).get().getChatCardUrl())
                .isEqualTo("https://example.org/env.js");
        env.setProperty("financeex.workbench.chat-card-url", "https://example.org/property.js");
        assertThat(Binder.get(env).bind("financeex.workbench", WorkbenchProperties.class).get().getChatCardUrl())
                .isEqualTo("https://example.org/property.js");
    }

    @Test
    void handledSnapshotsAlwaysKeepDisplayDataAndDistinguishMissingEmptyAndPartialReceipts() {
        var db = mock(WorkbenchCardAnswerStore.class);
        var json = new WorkbenchTaskJson(new ObjectMapper());
        var answers = new WorkbenchCardAnswers(db, json, new WorkbenchProperties());
        var delivery = new HashMap<String, Object>(Map.of("tenant_id", "t", "user_id", "u", "session_id", "s"));
        var row = new HashMap<String, Object>(Map.of("card_status", "HANDLED", "result_summary", "Approved",
                "creation_date", Instant.EPOCH, "card_id", "invoice", "wait_event_id", "wait",
                "app_id", "tax", "card_type", "TAX_CONFIRM",
                "data_json", "{\"ref\":\"J17\",\"invoice\":{\"amount\":123,\"approved\":false}}"));
        when(db.answerCards(any())).thenReturn(List.of(row));

        var original = json.read((String) row.get("data_json"));
        var scene = json.read(answers.snapshot(delivery).payloadJson()).required("diyCardScene");
        assertThat(scene.required("displayData")).isEqualTo(original);
        assertThat(scene.has("data")).isFalse();
        assertThat(scene.has("resultData")).isFalse();
        assertThat(scene.required("resultSummary").textValue()).isEqualTo("Approved");
        row.put("result_data_json", "{}");
        assertThat(json.read(answers.snapshot(delivery).payloadJson()).at("/diyCardScene/resultData")).isEqualTo(original);
        row.put("result_data_json", "{\"invoice\":{\"approved\":true}}");
        var payload = json.read(answers.snapshot(delivery).payloadJson());
        assertThat(payload.at("/diyCardScene/displayData")).isEqualTo(original);
        assertThat(payload.at("/diyCardScene/resultData")).isEqualTo(json.read(
                "{\"ref\":\"J17\",\"invoice\":{\"amount\":123,\"approved\":true}}"));
        assertThat(payload.path("canHandle").booleanValue()).isFalse();
        assertThat(payload.path("resultSummary").textValue()).isEqualTo("Approved");
    }

    @Test
    void allAuthorizedStatesKeepTheConfiguredRendererSeparateFromStepAndBusinessUrls() {
        var db = mock(WorkbenchCardAnswerStore.class);
        var json = new WorkbenchTaskJson(new ObjectMapper());
        var config = new WorkbenchProperties();
        var answers = new WorkbenchCardAnswers(db, json, config);
        var delivery = new HashMap<String, Object>(Map.of("tenant_id", "t", "user_id", "u", "session_id", "s"));
        var row = new HashMap<String, Object>(Map.of("card_status", "PENDING", "card_url", "https://agent.example/step",
                "creation_date", Instant.EPOCH, "card_id", "invoice", "wait_event_id", "wait",
                "app_id", "tax", "card_type", "TAX_CONFIRM",
                "data_json", "{\"cardUrl\":\"https://agent.example/inner\"}", "result_data_json", "{}"));
        row.put("task_id", "task_1");
        row.put("step_id", "step_2");
        when(db.answerCards(any())).thenReturn(List.of(row));
        for (String url : List.of("", " ", "http://example.org/card", "https://example.org/card?token=blocked")) {
            config.setChatCardUrl(url);
            assertThat(json.read(answers.snapshot(delivery).payloadJson()).has("cardUrl")).isFalse();
        }
        config.setChatCardUrl("https://example.org/chat.js");
        for (String status : List.of("PENDING", "HANDLED", "WITHDRAWN", "CLOSED_UNCONFIRMED")) {
            row.put("card_status", status);
            var payload = json.read(answers.snapshot(delivery).payloadJson());
            var scene = payload.required("diyCardScene");
            boolean pending = "PENDING".equals(status);
            assertThat(payload.required("cardUrl").textValue()).isEqualTo(config.getChatCardUrl());
            assertThat(payload.required("cardType").textValue()).isEqualTo("diyCardScene");
            assertThat(scene.required("taskId").textValue()).isEqualTo("task_1");
            assertThat(scene.required("stepId").textValue()).isEqualTo("step_2");
            assertThat(scene.required("cardUrl").textValue()).isEqualTo("https://agent.example/step");
            assertThat(scene.required("cardType").textValue()).isEqualTo("TAX_CONFIRM");
            assertThat(scene.required("status").textValue()).isEqualTo(status);
            assertThat(scene.required("canHandle").booleanValue()).isEqualTo(pending);
            assertThat(scene.required(pending ? "data" : "displayData").required("cardUrl").textValue())
                    .isEqualTo("https://agent.example/inner");
            assertThat(scene.has("resultData")).isEqualTo("HANDLED".equals(status));
        }
    }

    @Test
    void privateHistoryResolvesReferencesInOneBatchAndDoesNotExposeThemToOperationsOrCache() {
        var user = new UserContext("t", "u", "u");
        var now = Instant.now();
        var session = new ChatSession("s", "t", "u", "title", "ACTIVE", "web", now, now);
        var facade = mock(ChatSessionFacade.class);
        var db = mock(WorkbenchCardAnswerStore.class);
        var history = mock(IntentFeedbackHistoryService.class);
        when(history.find(any(), any(), any())).thenReturn(Map.of());
        var controller = new ChatSessionController(facade, mock(ChatFeedbackApplicationService.class),
                mock(ChatRunApplicationService.class), () -> user, new PermissionChecker(),
                new ChatMessageVersionViewAssembler(), new IntentFeedbackViewAssembler(history));
        var config = new WorkbenchProperties();
        config.setChatCardUrl("https://example.org/chat.js");
        controller.setWorkbenchCardAnswers(new WorkbenchCardAnswers(db, new WorkbenchTaskJson(new ObjectMapper()), config));
        var ordinary = new ChatMessage("a", "t", "u", "s", null, 1L, 0, 0, "assistant",
                "answer", null, "r", "NORMAL", false, null, null, null, null, null, now);
        var draft = WorkbenchCardAnswers.reference();
        var part = new ChatMessagePart("p", "t", "u", "s", "m", null, "CARD", draft.sourceType(), null,
                draft.title(), draft.status(), draft.channel(), draft.displayHint(), false, draft.payload(), 0, now);
        var card = new ChatMessage("m", "t", "u", "s", "a", 2L, 1, 0, "assistant", "", null, null,
                "NORMAL", false, null, null, null, null, null, List.of(part), now);
        var page = new ChatMessagePage(List.of(ordinary, card), null);
        when(facade.listMessages(user, "s", null, null, 50)).thenReturn(page);
        when(facade.listVariants(user, "s", "m")).thenReturn(List.of(card));
        when(facade.listMessageTree(user, "s")).thenReturn(page.items());
        when(facade.getSession(user, "s")).thenReturn(session);
        when(facade.getSessionForOperations(user, "s")).thenReturn(session);
        when(db.answerCards(any())).thenReturn(List.of(Map.of("message_id", "m", "part_id", "p", "step_id", "step",
                "card_id", "invoice", "wait_event_id", "wait", "card_status", "PENDING", "creation_date", now,
                "app_id", "finance", "card_type", "decision", "data_json", "{\"ref\":123}")));

        for (var item : List.of(controller.messages("s", null, null, 50).block().items().getLast(),
                controller.variants("s", "m").block().getFirst(),
                controller.messageTree("s").block().mapping().get("m").message())) {
            assertThat(item.runId()).isNull();
            var view = item.parts().getFirst();
            assertThat(view.visible()).isTrue();
            assertThat(view.channel()).isEqualTo("answer");
            assertThat(view.sourceType()).isEqualTo("diyCardScene");
            assertThat(view.payload()).containsEntry("cardUrl", config.getChatCardUrl());
            var scene = (JsonNode) view.payload().get("diyCardScene");
            assertThat(scene.at("/data/ref").asInt()).isEqualTo(123);
            assertThat(scene.has("ref")).isFalse();
            assertThat(scene.required("cardId").textValue()).isEqualTo("invoice");
            assertThat(scene.required("waitEventId").textValue()).isEqualTo("wait");
            assertThat(scene.required("createdAt").textValue()).isEqualTo(now.toString());
        }
        assertThat(controller.operationsMessages("s", null, null, 50).block().items().getLast().parts()
                .getFirst().payload()).isEmpty();
        assertThat(card.parts().getFirst().payload()).isEmpty();
        when(facade.listMessages(user, "s", null, null, 50)).thenReturn(new ChatMessagePage(List.of(ordinary), null));
        assertThat(controller.messages("s", null, null, 50).block().items()).hasSize(1);
        verify(db, times(3)).answerCards(any());
    }
}
