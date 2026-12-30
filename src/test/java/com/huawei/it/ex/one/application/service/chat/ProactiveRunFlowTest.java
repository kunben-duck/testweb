/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.huawei.it.ex.one.application.config.DomainAgentProperties;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentCancelRequest;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentClient;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentRequest;
import com.huawei.it.ex.one.application.integration.agent.ProactiveDispatch;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.service.security.PermissionChecker;
import com.huawei.it.ex.one.common.trace.TraceContext;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;
import com.huawei.it.ex.one.domain.chat.MessageDeltaEvent;
import com.huawei.it.ex.one.domain.notification.UserNotification;
import com.huawei.it.ex.one.interfaces.chat.ChatRequestTranslator;
import com.huawei.it.ex.one.interfaces.chat.dto.ProactiveRunRequest;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

class ProactiveRunFlowTest extends ChatFlowTestSupport {
    private final AtomicReference<DomainAgentRequest> outbound = new AtomicReference<>();
    private final AtomicBoolean suppressed = new AtomicBoolean();
    private final Sinks.Empty<Void> release = Sinks.empty();
    private final List<UserNotification> notifications = new CopyOnWriteArrayList<>();
    private final InMemoryMessageRepository messages = new InMemoryMessageRepository();
    private final InMemoryRunRepository runs = new InMemoryRunRepository();
    private final InMemoryEventStore events = new InMemoryEventStore();
    private final List<String> revealed = new CopyOnWriteArrayList<>();
    private final InMemorySessionRepository sessions = new InMemorySessionRepository() {
        @Override
        public boolean reveal(String tenantId, String userId, String sessionId, long messageSeq) {
            return findByTenantIdAndUserIdAndId(tenantId, userId, sessionId).isPresent()
                    && messageSeq > 0 && !revealed.contains(sessionId) && revealed.add(sessionId);
        }
    };

    @Test
    void directFirstRunIsHiddenUntilSavedAndOnlyPrivateOriginIsPersisted() {
        ProactiveRunApplicationService service = service(client());
        var input = ProactiveRunRequest.parse(new ObjectMapper(), """
                {"tenantId":"t","globalUserId":"1234","skillId":"expense","query":"amount",
                 "appId":"finance","appName":"Finance","metadata":{"region":"east"},"employeeNumber":"0001"}
                """.getBytes(StandardCharsets.UTF_8));
        var command = new ChatRequestTranslator().toCommand(input.firstQuestion());
        var result = service.start(input.targetUser(), TraceContext.empty(), command,
                RuntimeForwardHeaders.empty(), input.origin()).block(Duration.ofSeconds(5));
        assertThat(result).isNotNull();
        try {
            await().until(() -> outbound.get() != null);
            assertThat(suppressed).isTrue();
            assertThat(outbound.get().domainAgentId()).isEqualTo("expense");
            assertThat(outbound.get().user().ownerUserId()).isEqualTo("1234");
            assertThat(outbound.get().metadata()).containsEntry("region", "east")
                    .doesNotContainKeys("_proactive", "employeeNumber");
            assertThat(sessions.sessions.get(result.sessionId()).appId()).isEqualTo("finance");
            assertThat(revealed).isEmpty();
            assertThat(notifications).isEmpty();
            assertThat(events.events.getFirst().type()).isEqualTo("run.started");
            assertThat(messages.messages.getFirst().metadataJson()).doesNotContain("_proactive", "0001");
        } finally {
            release.tryEmitEmpty();
        }
        await().until(() -> !notifications.isEmpty());
        assertThat(revealed).containsExactly(result.sessionId());
        var run = runs.findById(result.runId()).orElseThrow();
        assertThat(run.status()).isEqualTo(ChatRunStatus.COMPLETED);
        assertThat(run.metadata()).containsKey("_proactive");
        assertThat(run.assistantMessageId()).isEqualTo(messages.messages.getLast().id());
        assertThat(notifications).singleElement().satisfies(n -> {
            assertThat(n.type()).isEqualTo("session.proactive.visible");
            assertThat(n.data()).isEqualTo(Map.of("sessionId", run.sessionId(), "runId", run.id(), "status", "COMPLETED"));
        });
    }

    @Test
    void proactiveRateRejectionPrecedesSessionCreationAndDispatch() {
        var service = service(client());
        var starts = ReflectionTestUtils.getField(service, "starts");
        var admission = (RunAdmissionControlService) ReflectionTestUtils.getField(starts, "admissionControl");
        var input = ProactiveRunRequest.parse(new ObjectMapper(), """
                {"tenantId":"t","globalUserId":"1234","skillId":"expense","query":"amount"}
                """.getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < 10; i++) {
            admission.acquireProactive(input.targetUser()).close();
        }

        var command = new ChatRequestTranslator().toCommand(input.firstQuestion());
        assertThatThrownBy(() -> service.start(input.targetUser(), TraceContext.empty(), command,
                RuntimeForwardHeaders.empty(), input.origin()).block(Duration.ofSeconds(5)))
                .hasMessageStartingWith("RUN_RATE_LIMITED");
        assertThat(sessions.sessions).isEmpty();
        assertThat(runs.runs).isEmpty();
        assertThat(messages.messages).isEmpty();
        assertThat(events.events).isEmpty();
        assertThat(outbound.get()).isNull();
        assertThat(notifications).isEmpty();
        admission.acquire(input.targetUser()).close();
    }

    @Test
    void identicalSubmissionsAreIndependentAndRefusalHandsEachSessionToTheUser() {
        var service = service(refusingDomainAgentClient());
        var input = ProactiveRunRequest.parse(new ObjectMapper(), """
                {"tenantId":"t","globalUserId":"1234","skillId":"expense","query":"amount"}
                """.getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < 2; i++) {
            var result = service.start(input.targetUser(), TraceContext.empty(),
                    new ChatRequestTranslator().toCommand(input.firstQuestion()), RuntimeForwardHeaders.empty(),
                    input.origin()).block(Duration.ofSeconds(5));
            await().atMost(Duration.ofSeconds(3)).until(() -> notifications.stream()
                    .anyMatch(n -> result.runId().equals(n.data().get("runId"))));
            var run = runs.findById(result.runId()).orElseThrow();
            assertThat(run.status()).isEqualTo(ChatRunStatus.WAITING_USER);
            assertThat(run.assistantMessageId()).isNotBlank();
            assertThat(((Map<?, ?>) run.metadata().get("_proactive")).get("selectedSkillIsReject")).isEqualTo(true);
            assertThat(sessions.sessions.get(run.sessionId()).appId()).isNull();
        }
        assertThat(revealed).hasSize(2).doesNotHaveDuplicates();
        assertThat(notifications).hasSize(2);
    }

    private DomainAgentClient client() {
        return new DomainAgentClient() {
            @Override
            public Flux<ChatEvent> query(DomainAgentRequest request) {
                return Flux.deferContextual(ctx -> {
                    var dispatch = ProactiveDispatch.current(ctx, request.runId());
                    suppressed.set(dispatch != null);
                    if (dispatch != null) {
                        dispatch.submitted(request.domainAgentId(), true);
                    }
                    outbound.set(request);
                    return release.asMono().thenMany(Flux.just(
                            MessageDeltaEvent.of(request.runId(), request.sessionId(), "42")));
                });
            }

            @Override
            public Mono<Void> cancel(DomainAgentCancelRequest request) {
                return Mono.empty();
            }
        };
    }

    private ProactiveRunApplicationService service(DomainAgentClient client) {
        var service = financeServiceWithDomainClientAndBindings(sessions, messages, runs, events,
                runtimeRouteService(), client, noopRuntime(), runtimeBindingRepository(), new DomainAgentProperties());
        Object orchestrator = ReflectionTestUtils.getField(service, "orchestrator");
        Object refusal = ReflectionTestUtils.getField(service, "refusalCommitCoordinator");
        var terminal = (ChatRunTerminalCommitService) ReflectionTestUtils.getField(refusal, "terminalCommitService");
        terminal.setProactiveCompletion(new ProactiveRunCompletionService(sessions, messages,
                (recipient, n) -> notifications.add(n), Optional.empty(), Optional.empty()));
        return new ProactiveRunApplicationService(
                (ChatRunStartCoordinator) ReflectionTestUtils.getField(orchestrator, "runStartCoordinator"),
                (ChatRunExecutionCoordinator) ReflectionTestUtils.getField(orchestrator, "runExecutionCoordinator"),
                new PermissionChecker());
    }
}
