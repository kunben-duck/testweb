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

import java.time.Instant;
import java.util.List;
import java.util.Map;

class WorkbenchCardAnswerHistoryTest {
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
        controller.setWorkbenchCardAnswers(new WorkbenchCardAnswers(db, new WorkbenchTaskJson(new ObjectMapper())));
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
                "data_json", "{\"ref\":123}")));

        for (var item : List.of(controller.messages("s", null, null, 50).block().items().getLast(),
                controller.variants("s", "m").block().getFirst(),
                controller.messageTree("s").block().mapping().get("m").message())) {
            assertThat(item.runId()).isNull();
            var view = item.parts().getFirst();
            assertThat(view.visible()).isTrue();
            assertThat(view.channel()).isEqualTo("answer");
            assertThat(view.sourceType()).isEqualTo("diyCardScene");
            var scene = (JsonNode) view.payload().get("diyCardScene");
            assertThat(scene.at("/ref").asInt()).isEqualTo(123);
            assertThat(scene.has("data")).isFalse();
        }
        assertThat(controller.operationsMessages("s", null, null, 50).block().items().getLast().parts()
                .getFirst().payload()).isEmpty();
        assertThat(card.parts().getFirst().payload()).isEmpty();
        when(facade.listMessages(user, "s", null, null, 50)).thenReturn(new ChatMessagePage(List.of(ordinary), null));
        assertThat(controller.messages("s", null, null, 50).block().items()).hasSize(1);
        verify(db, times(3)).answerCards(any());
    }
}
