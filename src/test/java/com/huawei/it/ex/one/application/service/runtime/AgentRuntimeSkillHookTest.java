/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.ResourceIsolationProperties;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntime;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeCancelRequest;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeInteraction;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeInteractionResponseRequest;
import com.huawei.it.ex.one.application.integration.agent.RuntimeSessionMode;
import com.huawei.it.ex.one.application.integration.hook.BeforeSkillInvokeHookEvent;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHookPublisher;
import com.huawei.it.ex.one.application.service.hook.RecordingChatFlowHook;
import com.huawei.it.ex.one.application.service.observation.TurnTraceCoordinator;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.domain.observation.TurnTraceContext;
import com.huawei.it.ex.one.domain.routing.RouteTarget;
import com.huawei.it.ex.one.domain.routing.RuntimeProfile;
import com.huawei.it.ex.one.domain.runtime.RuntimeBinding;
import com.huawei.it.ex.one.domain.runtime.RuntimeBindingStatus;
import com.huawei.it.ex.one.domain.runtime.RuntimeProfileMetadata;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

class AgentRuntimeSkillHookTest {
    private final UserContext user = new UserContext("tenant", "user", "user");
    private final AgentRuntime runtime = mock(AgentRuntime.class);
    private final AgentRuntimeInteraction interaction = mock(AgentRuntimeInteraction.class);
    private final WorkloadConcurrencyLimiter limiter = limiter();

    @ParameterizedTest
    @ValueSource(strings = {"relay", "domain-agent"})
    void captureRequiresPermitAndPrecedesSubscriptionButNotEachTransportRetry(String provider) {
        var publisher = mock(ChatFlowHookPublisher.class);
        var executor = executor(provider, publisher);
        var attempts = new AtomicInteger();
        Flux<ChatEvent> transport = Flux.defer(() -> {
            verify(publisher).beforeSkillInvoke(eq(provider), any());
            return attempts.incrementAndGet() == 1 ? Flux.error(new IllegalStateException("retry")) : Flux.empty();
        });
        when(runtime.query(any())).thenReturn(transport.retry(1));
        var query = executor.execute(query(RouteTarget.domainAgent("a", "intent-agent"), null));
        verifyNoInteractions(publisher);
        var occupying = ("relay".equals(provider) ? limiter.protectAgentRuntime(Flux.never())
                : limiter.protectDomainAgent(Flux.never())).subscribe();
        try {
            assertThatThrownBy(query::blockLast).hasMessageContaining("_BUSY");
            verifyNoInteractions(publisher);
        } finally {
            occupying.dispose();
        }
        query.blockLast();
        assertThat(attempts).hasValue(2);
        verify(publisher).beforeSkillInvoke(eq(provider), any());
    }

    @Test
    void questionnaireRequiresPermitAndCancelIsNotASkillCall() {
        var publisher = mock(ChatFlowHookPublisher.class);
        var executor = executor("relay", publisher);
        var response = executor.continueWithUserResponse(questionnaire(Map.of()));
        var occupying = limiter.protectAgentRuntime(Flux.never()).subscribe();
        try {
            assertThatThrownBy(response::blockLast).hasMessageContaining("AGENT_RUNTIME_BUSY");
        } finally {
            occupying.dispose();
        }
        var cancel = mock(AgentRuntimeCancelRequest.class);
        when(cancel.provider()).thenReturn("relay");
        when(cancel.turnTraceContext()).thenReturn(mock(TurnTraceContext.class));
        when(runtime.cancel(cancel)).thenReturn(Mono.empty());
        executor.cancel(cancel).block();
        verify(runtime).cancel(cancel);
        verifyNoInteractions(publisher);
        response.blockLast();
        verify(publisher).beforeSkillInvoke(any(), eq("interaction-continuation"), eq("msg"));
    }

    @Test
    void relayUsesActualBindingOrRouteAndIgnoresClientMetadataAndDisplaySkills() throws Exception {
        try (var hooks = new RecordingChatFlowHook()) {
            var executor = executor("relay", hooks.publisher);
            var route = RouteTarget.domainExpertRuntime("front-selected", 1, "selected", "cfo", "RE_cfo");
            var delegate = RouteTarget.agentRuntimeWithInvocationSkill("intent-agent", 1, "fallback", "NO_MATCH");
            executor.execute(query(route, null)).blockLast();
            executor.execute(query(delegate, profile("tax"))).blockLast();
            executor.execute(query(route, profile(null))).blockLast();
            executor.execute(query(delegate, null)).blockLast();
            assertExpert(hooks.next(BeforeSkillInvokeHookEvent.class), "cfo");
            assertExpert(hooks.next(BeforeSkillInvokeHookEvent.class), "tax");
            for (String source : List.of("front-selected", "intent-agent")) {
                var event = hooks.next(BeforeSkillInvokeHookEvent.class);
                assertThat(event.targetType()).isEqualTo("RELAY_DELEGATE");
                assertThat(event.roleName()).isNull();
                assertThat(event.skillId()).isNull();
                assertThat(event.routeSource()).isEqualTo(source);
                assertThat(event.context().turnTraceId()).isNull();
                assertThat(event.toString()).doesNotContain("NO_MATCH", "forged", "private", "RE_cfo");
            }
        }
    }

    @Test
    void relayQuestionnaireReadsNestedPrivateProfileAndInternalInteractionId() throws Exception {
        try (var hooks = new RecordingChatFlowHook()) {
            var executor = executor("relay", hooks.publisher);
            executor.continueWithUserResponse(questionnaire(profile("national-cfo"))).blockLast();
            executor.continueWithUserResponse(questionnaire(profile(null))).blockLast();
            var event = hooks.next(BeforeSkillInvokeHookEvent.class);
            assertExpert(event, "national-cfo");
            assertThat(event.invocationType()).isEqualTo("QUESTIONNAIRE_RESPONSE");
            assertThat(event.routeSource()).isEqualTo("interaction-continuation");
            assertThat(event.interactionId()).isEqualTo("interaction");
            assertThat(event.userMessageId()).isEqualTo("msg");
            assertThat(event.toString()).doesNotContain("approval", "private", "forged");
            var delegate = hooks.next(BeforeSkillInvokeHookEvent.class);
            assertThat(delegate.targetType()).isEqualTo("RELAY_DELEGATE");
            assertThat(delegate.invocationType()).isEqualTo("QUESTIONNAIRE_RESPONSE");
            assertThat(delegate.roleName()).isNull();
            assertThat(delegate.skillId()).isNull();
        }
    }

    @Test
    void existingTraceIsUsedOnlyForMatchingTenantOwnerSessionAndRun() throws Exception {
        try (var hooks = new RecordingChatFlowHook()) {
            var executor = executor("domain-agent", hooks.publisher);
            var turns = mock(TurnTraceCoordinator.class);
            executor.setObservationSupport(turns);
            when(turns.context("run")).thenReturn(trace("tenant", "user", "session", "run"),
                    trace("other", "user", "session", "run"), trace("tenant", "other", "session", "run"),
                    trace("tenant", "user", "other", "run"), trace("tenant", "user", "session", "other"));
            var input = query(RouteTarget.domainAgent("  skill-a  ", "intent-agent"), null);
            for (int i = 0; i < 5; i++) {
                executor.execute(input).blockLast();
                var event = hooks.next(BeforeSkillInvokeHookEvent.class);
                assertThat(event.context().turnTraceId()).isEqualTo(i == 0 ? "trace" : null);
                assertThat(event.skillId()).isEqualTo("skill-a");
                assertThat(event.roleName()).isNull();
                assertThat(event.userMessageId()).isEqualTo("msg");
            }
            verify(turns, times(5)).context("run");
        }
    }

    private AgentRuntimeExecutor executor(String provider, ChatFlowHookPublisher publisher) {
        when(runtime.provider()).thenReturn(provider);
        when(runtime.query(any())).thenReturn(Flux.empty());
        when(interaction.supportsWaitingUserResponse(provider)).thenReturn(true);
        when(interaction.continueWithUserResponse(any())).thenReturn(Flux.empty());
        var executor = new AgentRuntimeExecutor(runtime, interaction, limiter);
        executor.setFlowHooks(publisher);
        return executor;
    }

    private RuntimeExecutionContext query(RouteTarget route, Map<String, Object> metadata) {
        var command = new ChatCommand(null, null, null, "session", null, "web", "private", List.of(),
                Map.of("skillId", "forged", "relayRoleName", "forged", "traceId", "forged"));
        var binding = metadata == null ? null : new RuntimeBinding("binding", "tenant", "user", "session",
                "relay", "downstream", RuntimeBindingStatus.ACTIVE, "run", null, null, null, metadata);
        return new RuntimeExecutionContext(command, "run", null, null, route, user, binding,
                RuntimeSessionMode.RESUME, null, List.of(), "msg", null);
    }

    private RuntimeInteractionResponseContext questionnaire(Map<String, Object> profile) {
        return new RuntimeInteractionResponseContext(user, "session", "run", "relay", "downstream",
                "interaction", "CLARIFICATION", "approval", Map.of("label", "private", "skillId", "forged"),
                null, null, Map.of(AgentRuntimeInteractionResponseRequest.ASK_USER, true,
                RuntimeProfileMetadata.RUN_METADATA_KEY, profile), null, "interaction-continuation", "msg");
    }

    private static Map<String, Object> profile(String role) {
        var type = role == null ? RuntimeProfile.DELEGATE : RuntimeProfile.DOMAIN_EXPERT;
        return RuntimeProfileMetadata.bindingMetadata(type, "delegate", "expert", role);
    }

    private static void assertExpert(BeforeSkillInvokeHookEvent event, String name) {
        assertThat(event.targetType()).isEqualTo("RELAY_EXPERT");
        assertThat(event.skillId()).isNull();
        assertThat(event.roleName()).isEqualTo(name);
    }

    private static TurnTraceContext trace(String tenant, String user, String session, String run) {
        return new TurnTraceContext("trace", tenant, user, session, run, "msg", null, null, "NEXT", run, "msg",
                1, null, null, null, false, null, false, null, null, null);
    }

    private static WorkloadConcurrencyLimiter limiter() {
        var properties = new ResourceIsolationProperties();
        properties.setAgentRuntimeMaxConcurrent(1);
        properties.setDomainAgentMaxConcurrent(1);
        return new WorkloadConcurrencyLimiter(properties);
    }
}
