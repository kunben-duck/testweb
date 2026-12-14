/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.huawei.it.ex.one.application.config.DomainAgentProperties;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatAdapter;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatAdmission;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Claim;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Result;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatStore;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarDelegationPort;
import com.huawei.it.ex.one.application.service.security.PermissionChecker;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskChatBinding;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatMessage;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.ConfiguredDomainAgentClient;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.DomainAgentChatRequestMapper;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.DomainAgentResponseNormalizer;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class WorkbenchCalendarChatFlowTest extends ChatFlowTestSupport {
    @Test
    void delayedSseContinuesAfterAdmissionAndOnlyTheArrangerOwnsTheActualQuestionAndAnswer() throws Exception {
        var sessions = new InMemorySessionRepository();
        var messages = new InMemoryMessageRepository();
        var runs = new InMemoryRunRepository();
        var events = new InMemoryEventStore();
        var json = new ObjectMapper();
        var releaseAnswer = Sinks.one();
        var body = new AtomicReference<String>();
        var capturedHeaders = new AtomicReference<HttpHeaders>();
        var calls = new AtomicInteger();
        var builder = WebClient.builder().defaultCookie("browser-session", "must-not-forward")
                .defaultHeader(HttpHeaders.COOKIE, "browser-session=must-not-forward").exchangeFunction(request -> {
            calls.incrementAndGet();
            assertThat(request.cookies()).isEmpty();
            capturedHeaders.set(request.headers());
            var http = new MockClientHttpRequest(request.method(), request.url());
            return request.writeTo(http, ExchangeStrategies.withDefaults()).then(Mono.defer(http::getBodyAsString))
                    .doOnNext(body::set).then(releaseAnswer.asMono()).thenReturn(ClientResponse.create(HttpStatus.OK)
                            .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                            .body("data: {\"content\":\"Real \"}\n\ndata: {\"content\":\"answer.\",\"endFlag\":true}\n\n").build());
        });
        var props = new DomainAgentProperties();
        props.setEnabled(true);
        props.setBaseUrl("https://domain.invalid");
        var wireMapper = new DomainAgentChatRequestMapper(props);
        ReflectionTestUtils.invokeMethod(wireMapper, "setWorkbenchTaskBinding", mock(WorkbenchTaskChatBinding.class));
        var client = new ConfiguredDomainAgentClient(builder, props, wireMapper, new DomainAgentResponseNormalizer(json));
        var service = financeServiceWithDomainClientAndBindings(sessions, messages, runs, events, runtimeRouteService(),
                client, noopRuntime(), runtimeBindingRepository(), props);
        var store = new ReferenceStore();
        var adapter = new WorkbenchCalendarChatAdapter(store, c -> {
            assertThat(store.run.get()).isNull();
            return new WorkbenchCalendarDelegationPort.Grant(new UserContext("t", "arranger", "User"), "app",
                    "skill", WorkbenchCalendarDelegationPort.PURPOSE, true, true, true, Instant.now().plusSeconds(120), "short-lived");
        }, launcher(service, store), new PermissionChecker(), true);
        var claim = new Claim("t", "app", "a", "trg_01234567890123456789012345678901", "arranger", "ref", "skill",
                "  actual question\n", "worker", 1, Instant.now().plusSeconds(60));
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.ADMITTED);
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.ALREADY_ADMITTED);
        releaseAnswer.tryEmitEmpty();
        awaitEvent(events, "run.completed");

        assertThat(calls).hasValue(1);
        assertThat(capturedHeaders.get().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer short-lived");
        assertThat(capturedHeaders.get()).doesNotContainKey(HttpHeaders.COOKIE);
        var wire = json.readTree(body.get());
        assertThat(wire.path("query").asText()).isEqualTo(claim.taskDetail());
        assertThat(wire.path("skillId").asText()).isEqualTo(claim.dispatchSkillId());
        assertThat(wire.path("scheduleTrigger")).isEqualTo(json.valueToTree(Map.of("activityId","a","triggerId",claim.triggerId())));
        assertThat(wire.path("chatSessionId").asText()).isEqualTo(store.session.get());
        assertThat(wire.path("runId").asText()).isEqualTo(store.run.get());
        assertThat(wire.path("messageId").asText()).isEqualTo(messages.messages.getFirst().id());
        assertThat(body.get()).doesNotContain("short-lived", "delegationRef", "leaseOwner");
        assertThat(sessions.sessions).hasSize(1);
        assertThat(runs.runs).hasSize(1);
        assertThat(sessions.findByTenantIdAndUserIdAndId("t", "reader", store.session.get())).isEmpty();
        assertThat(messages.messages).extracting(ChatMessage::userId).containsOnly("arranger");
        assertThat(messages.messages).extracting(ChatMessage::content).containsExactly(claim.taskDetail(), "Real answer.");
        assertThat(messages.parts).isNotEmpty();
        assertThat(messages.messages.toString()).doesNotContain("short-lived");
    }

    @Test
    void externalCommandCannotInjectTriggerButCalendarSelectionIsUnaffected() {
        assertThatThrownBy(() -> new ChatCommand("c", "t", "u", null, null, null, "q", null,
                Map.of("scheduleTrigger", Map.of("activityId", "forged")))).isInstanceOf(IllegalArgumentException.class);
        var command = new ChatCommand("c", "t", "u", null, null, null, "q", null, Map.of("calendarId", "card"));
        assertThat(command.metadata()).containsEntry("calendarId", "card");
    }

    private static WorkbenchCalendarChatLauncher launcher(FinanceEXChatService service, WorkbenchCalendarChatStore store) {
        // The standard test fixture holds the same coordinators Spring injects into the calendar entry.
        var orchestration = ReflectionTestUtils.getField(service, "orchestrator");
        var starts = (ChatRunStartCoordinator) ReflectionTestUtils.getField(orchestration, "runStartCoordinator");
        var runs = (ChatRunExecutionCoordinator) ReflectionTestUtils.getField(orchestration, "runExecutionCoordinator");
        var completion = (StandardRunAdmissionCoordinator) ReflectionTestUtils.getField(runs, "admissionCoordinator");
        var coordinator = ReflectionTestUtils.getField(service, "admissionCoordinator");
        var sessions = (SessionApplicationService) ReflectionTestUtils.getField(coordinator, "sessionService");
        var commit = (ChatRunAdmissionCommitService) ReflectionTestUtils.getField(coordinator, "commitService");
        return new WorkbenchCalendarChatLauncher(starts, new WorkbenchCalendarChatAdmission(store, sessions, commit),
                completion, runs);
    }

    private static class ReferenceStore implements WorkbenchCalendarChatStore {
        final AtomicReference<String> session = new AtomicReference<>();
        final AtomicReference<String> run = new AtomicReference<>();
        @Override public String eligibility(Claim c) { return run.get() == null ? "READY" : "ALREADY_ADMITTED"; }
        @Override public int attach(Claim c, String sessionId, String runId) {
            if (!run.compareAndSet(null, runId)) return 0;
            session.set(sessionId);
            return 1;
        }
    }
}
