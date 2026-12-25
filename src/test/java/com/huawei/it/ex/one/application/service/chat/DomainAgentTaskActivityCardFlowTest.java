/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.ChatWebSocketProperties;
import com.huawei.it.ex.one.application.config.DomainAgentProperties;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntime;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentClient;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentRequest;
import com.huawei.it.ex.one.application.integration.conversation.ChatLiveEventBus;
import com.huawei.it.ex.one.application.integration.identity.AuthContextProvider;
import com.huawei.it.ex.one.application.service.agentdatapersistence.AgentDataPersistencePolicy;
import com.huawei.it.ex.one.application.service.agentdatapersistence.AgentDataPersistenceState;
import com.huawei.it.ex.one.application.service.security.PermissionChecker;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.domain.chat.ChatStreamTopics;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.DomainAgentResponseNormalizer;
import com.huawei.it.ex.one.interfaces.chat.ChatEventTranslator;
import com.huawei.it.ex.one.interfaces.chat.ChatMessageVersionViewAssembler;
import com.huawei.it.ex.one.interfaces.chat.ChatSessionController;
import com.huawei.it.ex.one.interfaces.chat.ChatTurnStreamTranslator;
import com.huawei.it.ex.one.interfaces.chat.dto.ChatMessagePartDto;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

class DomainAgentTaskActivityCardFlowTest extends ChatFlowTestSupport {
    private final UserContext user = new UserContext("tenant1", "user1", "User One");
    private final InMemorySessionRepository sessions = new InMemorySessionRepository();
    private final InMemoryMessageRepository messages = new InMemoryMessageRepository();
    private final InMemoryRunRepository runs = new InMemoryRunRepository();
    private final InMemoryEventStore events = new InMemoryEventStore();
    private final ChatLiveEventBus bus = mock(ChatLiveEventBus.class);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @ParameterizedTest
    @CsvSource({"task,taskId,task_123", "activity,activityId,act_123", "task,id,task_123", "activity,id,act_123"})
    void standaloneCardIsPublishedAndCreatesAnAssistantHistoryEntry(String type, String idKey, String id) {
        var output = execute("""
                data: {"type":"%s","%s":"%s"}

                data: {"endFlag":true}

                """.formatted(type, idKey, id));
        assertThat(output).extracting(ChatEvent::type)
                .containsSubsequence("runtime.card", "message.completed", "run.completed")
                .doesNotContain("message.delta", "message.snapshot", "run.failed");
        var cards = cardsWithHistory(output, "");
        assertThat(cards).singleElement().satisfies(card -> assertThat(card.payload())
                .containsEntry("sourceType", type).containsEntry("cardType", type)
                .containsEntry(type + "Id", id).doesNotContainKey("id"));
    }

    @Test
    void textAndCardsKeepTheirOrderWithoutMixingIdentifiersIntoTheAnswer() {
        var output = execute("""
                data: {"content":"任务已创建"}

                data: {"type":"task","taskId":"task_123","data":{"taskId":"nested"},"id":"fallback","title":"计税任务"}

                data: {"content":"，日程已登记"}

                data: {"type":"activity","data":{"activityId":"act_123"},"id":"fallback","name":"申报日程"}

                data: {"endFlag":true}

                """);
        assertThat(output).extracting(ChatEvent::type)
                .containsSubsequence("message.delta", "runtime.card", "message.delta", "runtime.card",
                        "message.completed", "run.completed");
        var cards = cardsWithHistory(output, "任务已创建，日程已登记");
        assertThat(cards).extracting(card -> card.payload().get("cardType")).containsExactly("task", "activity");
        assertThat(cards.getFirst().payload()).containsEntry("taskId", "task_123");
        assertThat(cards.getLast().payload()).containsEntry("activityId", "act_123");
    }

    @Test
    void placeholderPolicyKeepsBothCardsLiveOnly() {
        var state = new AgentDataPersistenceState("回答已隐藏")
                .tighten(AgentDataPersistencePolicy.ASSISTANT_PLACEHOLDER);
        var assembly = new AssistantAssembly(state);
        var cards = new DomainAgentResponseNormalizer(mapper).normalize("run1", "session1", """
                data: {"type":"task","taskId":"task_1"}

                data: {"type":"activity","activityId":"act_1"}
                """);
        assertThat(cards).hasSize(2).allSatisfy(card -> {
            assertThat(card.type()).isEqualTo("runtime.card");
            assertThat(new AgentDataPersistenceEventPolicy().retention(card, state))
                    .isEqualTo(AgentDataPersistenceEventPolicy.EventRetention.LIVE_ONLY);
        });
        cards.forEach(assembly::observe);
        assertThat(assembly.parts()).isEmpty();
        assertThat(assembly.finalContent()).isEqualTo("回答已隐藏");
    }

    private List<ChatEvent> execute(String frames) {
        DomainAgentResponseNormalizer normalizer = new DomainAgentResponseNormalizer(mapper);
        DomainAgentClient client = mock(DomainAgentClient.class);
        when(client.query(any())).thenAnswer(invocation -> {
            DomainAgentRequest request = invocation.getArgument(0);
            return Flux.fromIterable(normalizer.normalize(request.runId(), request.sessionId(), frames));
        });
        FinanceEXChatService service = financeServiceWithDomainClientAndBindings(
                sessions, messages, runs, events,
                repeatedDomainAgentRouteService(new AtomicInteger(), "skill1"), client, mock(AgentRuntime.class),
                runtimeBindingRepository(), new DomainAgentProperties(), bus);
        return service.executeRun(user, new ChatCommand(
                        "cmd1", null, null, null, null, "web", "创建任务和日程", List.of(), Map.of()))
                .collectList().block(Duration.ofSeconds(10));
    }

    private List<ChatEvent> cardsWithHistory(List<ChatEvent> output, String expectedContent) {
        var cards = output.stream().filter(event -> "runtime.card".equals(event.type())).toList();
        assertThat(cards).isNotEmpty();
        var auth = mock(AuthContextProvider.class);
        when(auth.resolve()).thenReturn(user);
        var permissions = new PermissionChecker();
        var streams = new ChatStreamApplicationService(events, new LocalChatEventStreamRegistry(), bus, runs,
                permissions, sessions, new ChatWebSocketProperties());
        assertThat(streams.resumeRun(user, cards.getFirst().runId(), 0L)
                .filter(event -> "runtime.card".equals(event.type())).collectList().block(Duration.ofSeconds(5)))
                .containsExactlyElementsOf(cards);
        var controller = new ChatSessionController(
                new SessionApplicationService(sessions, messages, new SequentialIdGenerator(), permissions),
                mock(ChatFeedbackApplicationService.class), mock(ChatRunApplicationService.class),
                auth, permissions, new ChatMessageVersionViewAssembler());
        var page = controller.messages(cards.getFirst().sessionId(), null, null, 50).block(Duration.ofSeconds(5));
        assertThat(page).isNotNull();
        assertThat(page.items()).filteredOn(message -> "assistant".equals(message.role())).singleElement()
                .satisfies(message -> {
                    assertThat(message.content()).isEqualTo(expectedContent);
                    var parts = message.parts().stream().filter(part -> "CARD".equals(part.partType())).toList();
                    assertThat(parts).hasSameSizeAs(cards);
                    assertThat(parts).extracting(ChatMessagePartDto::partOrder).isSorted().doesNotHaveDuplicates();
                    for (int index = 0; index < cards.size(); index++) {
                        assertCard(cards.get(index), parts.get(index));
                    }
                });
        return cards;
    }

    private void assertCard(ChatEvent event, ChatMessagePartDto part) {
        verify(bus).publish(ChatStreamTopics.runTopic(event.runId()), event);
        assertThat(event.payload()).containsEntry("source", "domain-agent");
        var turn = new ChatTurnStreamTranslator().streamItem(new ChatEventTranslator().toDto(event));
        assertThat(mapper.valueToTree(turn).at("/payload/encodedItem/data/payload"))
                .isEqualTo(mapper.valueToTree(event.payload()));
        assertThat(part.sourceType()).isEqualTo(event.payload().get("sourceType"));
        assertThat(part.visible()).isTrue();
        assertThat(part.displayHint()).isEqualTo("inline");
        var id = event.payload().get(part.sourceType() + "Id");
        var label = event.payload().getOrDefault("title", event.payload().getOrDefault("name", id));
        assertThat(part.contentText()).isEqualTo(label);
        assertThat(part.payload()).containsAllEntriesOf(event.payload());
    }
}
