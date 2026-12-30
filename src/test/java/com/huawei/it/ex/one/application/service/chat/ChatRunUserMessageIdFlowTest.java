/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.huawei.it.ex.one.application.config.ChatRunOperationalProperties;
import com.huawei.it.ex.one.application.config.RunAdmissionProperties;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntime;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeCancelRequest;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeRequest;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.common.trace.TraceContext;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ActiveRunExistsException;
import com.huawei.it.ex.one.domain.chat.AttachmentRef;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.domain.chat.ChatMessage;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.ChatRunMode;
import com.huawei.it.ex.one.domain.chat.ChatRunStartResult;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.chat.MessageChannel;
import com.huawei.it.ex.one.domain.chat.MessageDeltaEvent;
import com.huawei.it.ex.one.domain.chat.RunStartedEvent;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

class ChatRunUserMessageIdFlowTest extends ChatFlowTestSupport {
    @ParameterizedTest
    @CsvSource({"NEXT,false,web,web", "NEXT,true,web,web", "EDIT_USER,false,web,web",
            "REGENERATE_ASSISTANT,false,web,web", "NEXT,false,web,mobile", "NEXT,true,web,mobile",
            "EDIT_USER,false,web,mobile", "REGENERATE_ASSISTANT,false,web,mobile",
            "NEXT,false,mobile,web", "EDIT_USER,false,mobile,web", "REGENERATE_ASSISTANT,false,mobile,web"})
    void startReturnsTrustedUserMessageBeforeRuntimeOutput(
            ChatRunMode mode, boolean attachmentOnly, String sourceChannel, String requestChannel) {
        InMemorySessionRepository sessions = new InMemorySessionRepository();
        InMemoryMessageRepository messages = new InMemoryMessageRepository();
        InMemoryRunRepository runs = new InMemoryRunRepository() {
            @Override
            public Optional<ChatRun> findActiveBySession(String tenantId, String userId, String sessionId) {
                return runs.values().stream()
                        .filter(run -> tenantId.equals(run.tenantId()) && userId.equals(run.userId()))
                        .filter(run -> sessionId.equals(run.sessionId()))
                        .filter(run -> run.status() == ChatRunStatus.RUNNING || run.status() == ChatRunStatus.CANCELLING)
                        .findFirst();
            }
        };
        InMemoryEventStore events = new InMemoryEventStore();
        UserContext user = new UserContext("tenant1", "user1", "User One");
        Instant now = Instant.now();
        sessions.save(new ChatSession("session1", "tenant1", "user1", "原会话", "ACTIVE", sourceChannel,
                "original-user", "original-assistant", null, null, 2L, null, now, now));
        messages.save(new ChatMessage("original-user", "tenant1", "user1", "session1",
                null, 1L, 0, 1, "user", "原问题", null, "original-run",
                "NORMAL", false, null, null, null, null, null, now).withChannel(sourceChannel));
        messages.save(new ChatMessage("original-assistant", "tenant1", "user1", "session1",
                "original-user", 2L, 1, 1, "assistant", "原答案", null, "original-run",
                "NORMAL", false, null, null, null, null, null, now).withChannel(sourceChannel));
        Sinks.Empty<Void> release = Sinks.empty();
        AgentRuntime runtime = new AgentRuntime() {
            @Override
            public Flux<ChatEvent> query(AgentRuntimeRequest request) {
                assertThat(request.metadata()).doesNotContainKey(MessageChannel.RUN_METADATA_KEY);
                return release.asMono().thenMany(Flux.just(
                        MessageDeltaEvent.of(request.runId(), request.sessionId(), "新答案")));
            }

            @Override
            public Mono<Void> cancel(AgentRuntimeCancelRequest request) {
                return Mono.empty();
            }
        };
        FinanceEXChatService service = financeServiceWithTerminalCommit(
                sessions, messages, runs, events, runtimeRouteService(), runtime);
        ChatCommand command = new ChatCommand("cmd1", null, null, "session1", null, requestChannel,
                attachmentOnly || mode == ChatRunMode.REGENERATE_ASSISTANT ? null : "新问题",
                attachmentOnly ? List.of(new AttachmentRef("doc1", null, null, null)) : List.of(),
                Map.of("userMessageId", "forged", MessageChannel.RUN_METADATA_KEY, "forged"), null, null, mode, null,
                mode == ChatRunMode.EDIT_USER ? "original-user" : null,
                mode == ChatRunMode.REGENERATE_ASSISTANT ? "original-assistant" : null);

        try {
            ChatRunStartResult result = service.startRun(user, command, RuntimeForwardHeaders.empty())
                    .block(Duration.ofSeconds(5));

            assertThat(result).isNotNull();
            ChatRun run = runs.findById(result.runId()).orElseThrow();
            assertThat(run.status()).isEqualTo(ChatRunStatus.RUNNING);
            assertThat(MessageChannel.fromRun(run)).isEqualTo(requestChannel);
            assertThat(result.userMessageId()).isNotBlank().isNotEqualTo("forged")
                    .isEqualTo(run.userMessageId());
            assertThat(events.events).singleElement().satisfies(event -> {
                assertThat(event.type()).isEqualTo("run.started");
                assertThat(event.sequence()).isEqualTo(result.firstSeq());
                assertThat(event.payload()).containsExactlyInAnyOrderEntriesOf(
                        Map.of("status", "STARTED", "userMessageId", result.userMessageId()));
            });
            assertThat(messages.messages).filteredOn(message -> result.userMessageId().equals(message.id()))
                    .singleElement().satisfies(message -> {
                        assertThat(message.role()).isEqualTo("user");
                        if (mode == ChatRunMode.REGENERATE_ASSISTANT) {
                            assertThat(message.id()).isEqualTo("original-user");
                            assertThat(message.runId()).isEqualTo("original-run");
                            assertThat(message.channel()).isEqualTo(sourceChannel);
                        } else {
                            assertThat(message.id()).isNotEqualTo("original-user");
                            assertThat(message.runId()).isEqualTo(result.runId());
                            assertThat(message.channel()).isEqualTo(requestChannel);
                            assertThat(message.metadataJson()).doesNotContain(MessageChannel.RUN_METADATA_KEY);
                        }
                    });
            assertThatThrownBy(() -> service.startRun(user, new ChatCommand(
                            "conflicting", null, null, "session1", null, sourceChannel,
                            "另一端同时提问", List.of(), Map.of()), RuntimeForwardHeaders.empty())
                    .block(Duration.ofSeconds(5))).isInstanceOf(ActiveRunExistsException.class);
            assertThat(runs.runs).hasSize(1);
        } finally {
            release.tryEmitEmpty();
        }
        awaitEvent(events, "run.completed");
        // The in-memory event store is visible before the terminal transaction saves the answer.
        await().atMost(Duration.ofSeconds(2)).until(() -> runs.runs.values().stream()
                .anyMatch(run -> run.status() == ChatRunStatus.COMPLETED));
        assertThat(sessions.findById("session1").orElseThrow().channel()).isEqualTo(sourceChannel);
        assertThat(messages.messages).filteredOn(message -> "assistant".equals(message.role())
                        && !"original-assistant".equals(message.id()))
                .singleElement().satisfies(message -> assertThat(message.channel()).isEqualTo(requestChannel));
    }

    @Test
    void failedFirstEventStillReturnsAdmittedUserWithoutChangingFailure() {
        InMemorySessionRepository sessions = new InMemorySessionRepository();
        InMemoryMessageRepository messages = new InMemoryMessageRepository();
        InMemoryRunRepository runs = new InMemoryRunRepository();
        InMemoryEventStore events = new InMemoryEventStore();
        FinanceEXChatService service = financeServiceWithTerminalCommit(
                sessions, messages, runs, events, runtimeRouteService(), noopRuntime(),
                new FailingExecutionRepository());

        ChatRunStartResult result = service.startRun(new UserContext("tenant1", "user1", "User One"),
                new ChatCommand("cmd1", null, null, null, null, "web", "问题", List.of(), Map.of()),
                RuntimeForwardHeaders.empty()).block(Duration.ofSeconds(5));

        assertThat(result).isNotNull();
        assertThat(result.userMessageId()).isNotBlank()
                .isEqualTo(runs.findById(result.runId()).orElseThrow().userMessageId());
        assertThat(events.events).singleElement().satisfies(event -> {
            assertThat(event.type()).isEqualTo("run.failed");
            assertThat(event.payload()).containsEntry("code", "RUN_EXECUTION_INIT_FAILED");
        });
    }

    @Test
    void legacyStartWithoutRecordedRunKeepsNullableAssociation() {
        ChatRunStartCoordinator coordinator = new ChatRunStartCoordinator(new FixedIdGenerator(),
                new RunAdmissionControlService(new RunAdmissionProperties()), new LocalChatRunExecutionRegistry(),
                new ChatRunOperationalProperties(), null);

        ChatRunStartResult result = coordinator.startStandard(new UserContext("tenant1", "user1", "User One"),
                TraceContext.empty(),
                new ChatCommand("cmd1", null, null, null, null, "web", "问题", List.of(), Map.of()),
                attempt -> Flux.just(RunStartedEvent.of(attempt.runId(), "session1")))
                .block(Duration.ofSeconds(5));

        assertThat(result).isNotNull();
        assertThat(result.userMessageId()).isNull();
        assertThat(RunStartedEvent.of(result.runId(), "session1").payload())
                .containsExactlyInAnyOrderEntriesOf(Map.of("status", "STARTED"));
    }
}
