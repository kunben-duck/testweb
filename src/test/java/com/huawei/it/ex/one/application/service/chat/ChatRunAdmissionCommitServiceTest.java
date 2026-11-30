/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.facade.ResolvedChatAttachments;
import com.huawei.it.ex.one.application.integration.agent.IntentExpertContext;
import com.huawei.it.ex.one.application.service.runtime.RuntimeBindingApplicationService;
import com.huawei.it.ex.one.application.service.runtime.RuntimeBindingApplicationService.AdmissionCancellation;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.AttachmentRef;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatInteractionRequest;
import com.huawei.it.ex.one.domain.chat.ChatInteractionType;
import com.huawei.it.ex.one.domain.chat.ChatMessage;
import com.huawei.it.ex.one.domain.chat.ChatRun;
import com.huawei.it.ex.one.domain.chat.ChatRunMessagePlan;
import com.huawei.it.ex.one.domain.chat.ChatRunMode;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.chat.IntentExpertScope;
import com.huawei.it.ex.one.domain.runtime.RuntimeBinding;
import com.huawei.it.ex.one.domain.runtime.RuntimeBindingStatus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;

class ChatRunAdmissionCommitServiceTest {
    private static final UserContext USER = new UserContext("tenant1", "user1", "User One");
    private static final IntentExpertScope EXPERT_A =
            new IntentExpertScope("expert-a", "专家A", "expert_a_entry");
    private static final IntentExpertScope EXPERT_B =
            new IntentExpertScope("expert-b", "专家B", "expert_b_entry");

    @Test
    void failedActualRunAdmissionRollsBackTheControlTransactionAfterLockingSessionFirst() {
        Fixture f = fixture();
        var wb = mock(com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskChatBinding.class);
        f.service().setWorkbench(wb);
        var session = session(null);
        when(f.sessionService().lockAndReloadForMessageMutation("tenant1", "user1", session)).thenReturn(session);
        var command = mock(ChatCommand.class);
        var action = new com.huawei.it.ex.one.domain.chat.WorkbenchAction("START", "key", "1", null);
        when(command.workbenchAction()).thenReturn(action);
        when(f.runService().insertRunning(any())).thenThrow(new IllegalStateException("active run"));
        var tx = mock(org.springframework.transaction.PlatformTransactionManager.class);
        var status = new org.springframework.transaction.support.SimpleTransactionStatus();
        when(tx.getTransaction(any())).thenReturn(status);
        var advice = new org.springframework.transaction.interceptor.TransactionInterceptor();
        advice.setTransactionManager(tx);
        var attributes = new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource();
        attributes.setEmbeddedValueResolver(value -> "10");
        advice.setTransactionAttributeSource(attributes);
        var factory = new org.springframework.aop.framework.ProxyFactory(f.service());
        factory.addAdvice(advice);
        var service = (ChatRunAdmissionCommitService) factory.getProxy();
        assertThatThrownBy(() -> service.commit(USER, command, session, "run1", List.of())).hasMessage("active run");
        var order = org.mockito.Mockito.inOrder(tx, f.sessionService(), wb, f.runService());
        order.verify(tx).getTransaction(any());
        order.verify(f.sessionService()).lockAndReloadForMessageMutation("tenant1", "user1", session);
        order.verify(wb).admit(USER, command, "run1");
        order.verify(f.runService()).insertRunning(any());
        order.verify(tx).rollback(status);
        verify(tx, never()).commit(any());
    }

    @Test
    void standardAdmissionUsesScopeFromLockedSessionSnapshot() {
        Fixture fixture = fixture();
        ChatSession stale = session(EXPERT_A);
        ChatSession current = session(EXPERT_B);
        ChatCommand command = command(null, null, null);
        when(fixture.sessionService().lockAndReloadForMessageMutation(
                USER.tenantId(), USER.ownerUserId(), stale)).thenReturn(current);

        ChatRunAdmissionCommitService.AdmissionResult result = fixture.service().commit(
                USER, command, stale, "run1", List.of());

        ArgumentCaptor<CreateChatRunContext> context = ArgumentCaptor.forClass(CreateChatRunContext.class);
        verify(fixture.runService()).insertRunning(context.capture());
        assertThat(IntentExpertContext.fromMetadata(context.getValue().metadata())).contains(EXPERT_B);
        assertThat(result.intentExpertScope()).isEqualTo(EXPERT_B);
        verify(fixture.sessionService()).prepareRunMessage(
                USER, command, current, "run1", List.of());
    }

    @Test
    void explicitTargetAlwaysUsesDirectAdmissionWithoutPreloadedScope() {
        SessionApplicationService sessionService = mock(SessionApplicationService.class);
        ChatRunApplicationService runService = mock(ChatRunApplicationService.class);
        ChatInteractionApplicationService interactionService = mock(ChatInteractionApplicationService.class);
        ChatRunAdmissionCommitService commitService = mock(ChatRunAdmissionCommitService.class);
        ChatRunAdmissionCoordinator coordinator = new ChatRunAdmissionCoordinator(
                sessionService, runService, interactionService);
        coordinator.setCommitService(commitService);
        ChatRunAdmissionCommitService.AdmissionResult expected =
                new ChatRunAdmissionCommitService.AdmissionResult(mock(ChatRunMessagePlan.class), mock(ChatRun.class));
        when(commitService.commitDirectRuntime(any())).thenReturn(expected);

        ChatRunAdmissionCommitService.AdmissionResult actual = coordinator.admitStandard(
                new ChatRunAdmissionCoordinator.StandardAdmission(
                        USER,
                        command("DOMAIN_AGENT", "skill-b", null),
                        session(null),
                        "run1",
                        List.of(),
                        new ExplicitRuntimeTarget(ExplicitRuntimeTarget.Type.DOMAIN_AGENT, "skill-b"),
                        false));

        assertThat(actual).isSameAs(expected);
        verify(commitService).commitDirectRuntime(any());
        verify(commitService, never()).commit(any(), any(), any(), any(), any());
    }

    @Test
    void intentClarificationUsesScopeFromLockedSessionSnapshot() {
        Fixture fixture = fixture();
        ChatSession stale = session(EXPERT_A);
        ChatSession current = session(EXPERT_B);
        ChatInteractionRequest interaction = mock(ChatInteractionRequest.class);
        when(interaction.interactionType()).thenReturn(ChatInteractionType.INTENT_CLARIFICATION);
        when(interaction.id()).thenReturn("interaction1");
        when(interaction.assistantMessageId()).thenReturn("assistant1");
        when(fixture.sessionService().lockAndReloadForMessageMutation(
                USER.tenantId(), USER.ownerUserId(), stale)).thenReturn(current);
        ChatRunMessagePlan clarificationPlan = messagePlan();
        Map<String, Object> messageMetadata = Map.of("bizContext", Map.of("pageId", "summary"));
        when(fixture.sessionService().prepareIntentClarificationAnswer(
                eq(USER), eq(current), eq("run1"), eq("assistant1"), eq("answer"), eq(List.of()),
                eq(messageMetadata), eq("mobile")))
                .thenReturn(clarificationPlan);
        when(fixture.runService().insertInteractionRunning(any(), eq("interaction1")))
                .thenReturn(mock(ChatRun.class));
        when(fixture.interactionService().markAnsweredForRun(interaction, "run1")).thenReturn(1);

        ChatRunAdmissionCommitService.AdmissionResult result = fixture.service().commitIntentClarification(
                new ChatRunAdmissionCommitService.IntentClarificationAdmissionCommand(
                        USER, stale, "run1", interaction, "answer", List.of(), Map.of(), messageMetadata, "mobile"));

        ArgumentCaptor<CreateChatRunContext> context = ArgumentCaptor.forClass(CreateChatRunContext.class);
        verify(fixture.runService()).insertInteractionRunning(context.capture(), eq("interaction1"));
        assertThat(IntentExpertContext.fromMetadata(context.getValue().metadata())).contains(EXPERT_B);
        assertThat(context.getValue().channel()).isEqualTo("mobile");
        assertThat(result.intentExpertScope()).isEqualTo(EXPERT_B);
    }

    @Test
    void authorizedClarificationRequiresSameExpertEvenAfterInitialConsent() {
        ChatInteractionRequest interaction = mock(ChatInteractionRequest.class);
        when(interaction.id()).thenReturn("interaction1");
        when(interaction.requestPayload()).thenReturn(Map.of("domainAgentRerouteContext",
                IntentExpertContext.withScope(Map.of("confirmationInteractionId", "consent1"), EXPERT_A)));

        RouteSwitchRerouteContext.validateContinuationScope(interaction, EXPERT_A);
        assertThatThrownBy(() -> RouteSwitchRerouteContext.validateContinuationScope(interaction, EXPERT_B))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> RouteSwitchRerouteContext.validateContinuationScope(interaction, null))
                .isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void authorizedClarificationRejectsScopeChangeBeforeMessageMutation(boolean reuseAssistant) {
        Fixture fixture = fixture();
        ChatSession stale = session(EXPERT_A);
        ChatSession current = session(EXPERT_B);
        ChatInteractionRequest interaction = mock(ChatInteractionRequest.class);
        when(interaction.interactionType()).thenReturn(ChatInteractionType.INTENT_CLARIFICATION);
        when(interaction.id()).thenReturn("interaction1");
        when(interaction.assistantMessageId()).thenReturn("assistant1");
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("domainAgentRerouteContext", IntentExpertContext.withScope(
                Map.of("confirmationInteractionId", "consent1"), EXPERT_A));
        if (reuseAssistant) {
            payload.put("clarificationType", "AMBIGUOUS_ROUTE");
        }
        when(interaction.requestPayload()).thenReturn(payload);
        when(fixture.sessionService().lockAndReloadForMessageMutation(
                USER.tenantId(), USER.ownerUserId(), stale)).thenReturn(current);
        ChatRunAdmissionCommitService.IntentClarificationAdmissionCommand command =
                new ChatRunAdmissionCommitService.IntentClarificationAdmissionCommand(
                        USER, stale, "run1", interaction, "answer", List.of(), Map.of());

        assertThatThrownBy(() -> {
            if (reuseAssistant) {
                fixture.service().commitReusableIntentClarification(command);
            } else {
                fixture.service().commitIntentClarification(command);
            }
        }).isInstanceOf(IllegalStateException.class);
        verify(fixture.sessionService(), never()).prepareIntentClarificationAnswer(
                any(), any(), any(), any(), any(), any(), any());
        verify(fixture.sessionService(), never()).prepareReusableIntentClarification(
                any(), any(), any(), any(), any());
        verify(fixture.runService(), never()).insertInteractionRunning(any(), any());
    }

    @Test
    void intentExpertSwitchKeepsCancelledBindingsOutOfUnstartedCompensation() {
        Fixture fixture = fixture();
        ChatSession stale = session(EXPERT_A);
        ChatSession current = session(EXPERT_A);
        ChatCommand command = command("INTENT_EXPERT", "expert-b", EXPERT_B);
        AdmissionCancellation cancellation = cancellation();
        when(fixture.sessionService().lockAndReloadForMessageMutation(
                USER.tenantId(), USER.ownerUserId(), stale)).thenReturn(current);
        when(fixture.bindingService().cancelActiveForAdmissionWithSnapshots(
                USER.tenantId(), USER.ownerUserId(), current.id())).thenReturn(List.of(cancellation));

        ChatRunAdmissionCommitService.AdmissionResult result = fixture.service().commitIntentExpert(
                new ChatRunAdmissionCommitService.DirectRuntimeAdmissionCommand(
                        USER, command, stale, "run1", List.of(),
                        new ExplicitRuntimeTarget(ExplicitRuntimeTarget.Type.INTENT_EXPERT, "expert-b")));

        assertThat(result.cancelledBindings()).containsExactly(cancellation.cancelled());
        assertThat(result.restorableAdmissionCancellations()).isEmpty();
        ArgumentCaptor<String> metadata = ArgumentCaptor.forClass(String.class);
        verify(fixture.sessionService()).updateMetadataWithoutTouch(eq(current), metadata.capture());
        assertThat(IntentExpertContext.fromSessionMetadata(metadata.getValue())).contains(EXPERT_B);
    }

    @Test
    void directTargetClearsFreshScopeWithoutRestoringItsOldBinding() {
        Fixture fixture = fixture();
        ChatSession stale = session(null);
        ChatSession current = session(EXPERT_B);
        ChatCommand command = command("DOMAIN_AGENT", "skill-b", null);
        AdmissionCancellation cancellation = cancellation();
        when(fixture.sessionService().lockAndReloadForMessageMutation(
                USER.tenantId(), USER.ownerUserId(), stale)).thenReturn(current);
        when(fixture.bindingService().cancelActiveForAdmissionWithSnapshots(
                USER.tenantId(), USER.ownerUserId(), current.id())).thenReturn(List.of(cancellation));

        ChatRunAdmissionCommitService.AdmissionResult result = fixture.service().commitDirectRuntime(
                new ChatRunAdmissionCommitService.DirectRuntimeAdmissionCommand(
                        USER, command, stale, "run1", List.of(),
                        new ExplicitRuntimeTarget(ExplicitRuntimeTarget.Type.DOMAIN_AGENT, "skill-b")));

        assertThat(result.cancelledBindings()).containsExactly(cancellation.cancelled());
        assertThat(result.restorableAdmissionCancellations()).isEmpty();
        ArgumentCaptor<String> metadata = ArgumentCaptor.forClass(String.class);
        verify(fixture.sessionService()).updateMetadataWithoutTouch(eq(current), metadata.capture());
        assertThat(IntentExpertContext.fromSessionMetadata(metadata.getValue())).isEmpty();
    }

    @Test
    void unscopedDirectTargetRetainsExistingAdmissionCompensation() {
        Fixture fixture = fixture();
        ChatSession session = session(null);
        ChatCommand command = command("DOMAIN_AGENT", "skill-b", null);
        AdmissionCancellation cancellation = cancellation();
        when(fixture.sessionService().lockAndReloadForMessageMutation(
                USER.tenantId(), USER.ownerUserId(), session)).thenReturn(session);
        when(fixture.bindingService().cancelActiveForAdmissionWithSnapshots(
                USER.tenantId(), USER.ownerUserId(), session.id())).thenReturn(List.of(cancellation));

        ChatRunAdmissionCommitService.AdmissionResult result = fixture.service().commitDirectRuntime(
                new ChatRunAdmissionCommitService.DirectRuntimeAdmissionCommand(
                        USER, command, session, "run1", List.of(),
                        new ExplicitRuntimeTarget(ExplicitRuntimeTarget.Type.DOMAIN_AGENT, "skill-b")));

        assertThat(result.cancelledBindingsForCacheSync()).containsExactly(cancellation);
        assertThat(result.restorableAdmissionCancellations()).containsExactly(cancellation);
    }

    @Test
    void explicitExpertWithOpenInteractionStillCancelsAllActiveBindings() {
        Fixture fixture = fixture();
        ChatSession current = session(null);
        AdmissionCancellation cancellation = cancellation();
        when(fixture.sessionService().lockAndReloadForMessageMutation(
                USER.tenantId(), USER.ownerUserId(), current)).thenReturn(current);
        when(fixture.interactionService().cancelOpenBySessionAndCount(USER, current.id())).thenReturn(1);
        when(fixture.bindingService().cancelActiveForAdmissionWithSnapshots(
                USER.tenantId(), USER.ownerUserId(), current.id())).thenReturn(List.of(cancellation));

        ChatRunAdmissionCommitService.AdmissionResult result = fixture.service().commitDirectRuntime(
                new ChatRunAdmissionCommitService.DirectRuntimeAdmissionCommand(
                        USER, command("DOMAIN_EXPERT", "financial-analysis", null), current, "run1", List.of(),
                        new ExplicitRuntimeTarget(ExplicitRuntimeTarget.Type.DOMAIN_EXPERT, "financial-analysis")));

        assertThat(result.cancelledBindings()).containsExactly(cancellation.cancelled());
        verify(fixture.bindingService(), never())
                .cancelActiveForAdmissionExceptPinnedDomainExpertWithSnapshots(any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void candidateExpertPreservesReusableBindingWithOrWithoutAttachments(boolean withAttachments) {
        Fixture fixture = fixture();
        ChatSession current = session(null);
        ChatCommand command = candidateExpertCommand(withAttachments);
        CandidateSwitchRunSource source = candidateSource(fixture, current);
        AdmissionCancellation cancellation = cancellation();
        when(fixture.bindingService().cancelActiveForAdmissionExceptPinnedDomainExpertWithSnapshots(
                USER.tenantId(), USER.ownerUserId(), current.id(), "analysis"))
                .thenReturn(List.of(cancellation));

        var result = fixture.service().commitCandidateSwitch(
                new ChatRunAdmissionCommitService.CandidateSwitchAdmissionCommand(USER, command, "run1", source));

        verify(fixture.bindingService()).cancelActiveForAdmissionExceptPinnedDomainExpertWithSnapshots(
                USER.tenantId(), USER.ownerUserId(), current.id(), "analysis");
        verify(fixture.bindingService(), never()).cancelActiveForAdmissionWithSnapshots(any(), any(), any());
        assertThat(result.restorableAdmissionCancellations()).containsExactly(cancellation);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void candidateExpertWithOpenInteractionCancelsAllBindingsEvenWithAttachments(boolean withAttachments) {
        Fixture fixture = fixture();
        ChatSession current = session(null);
        CandidateSwitchRunSource source = candidateSource(fixture, current);
        when(fixture.interactionService().cancelOpenBySessionAndCount(USER, current.id())).thenReturn(1);

        fixture.service().commitCandidateSwitch(new ChatRunAdmissionCommitService.CandidateSwitchAdmissionCommand(
                USER, candidateExpertCommand(withAttachments), "run1", source));

        verify(fixture.bindingService()).cancelActiveForAdmissionWithSnapshots(
                USER.tenantId(), USER.ownerUserId(), current.id());
        verify(fixture.bindingService(), never())
                .cancelActiveForAdmissionExceptPinnedDomainExpertWithSnapshots(any(), any(), any(), any());
    }

    private CandidateSwitchRunSource candidateSource(Fixture fixture, ChatSession session) {
        ChatRunMessagePlan plan = messagePlan();
        when(fixture.sessionService().lockAndReloadForMessageMutation(
                USER.tenantId(), USER.ownerUserId(), session)).thenReturn(session);
        when(fixture.sessionService().prepareCandidateSwitchPlan(
                USER, session, "run-old", "msg1", "assistant-old", null)).thenReturn(plan);
        return new CandidateSwitchRunSource("run-old", ChatRunStatus.COMPLETED, session, plan.userMessage(),
                "assistant-old", null, ResolvedChatAttachments.empty(), CandidateSwitchRouteTrace.empty());
    }

    private ChatCommand candidateExpertCommand(boolean withAttachments) {
        return new ChatCommand("candidate", USER.tenantId(), USER.ownerUserId(), "session1", null, "web", "query",
                withAttachments ? List.of(new AttachmentRef("doc1", "a.txt", "text/plain", 1L)) : List.of(),
                Map.of(), "DOMAIN_EXPERT", "analysis", ChatRunMode.REGENERATE_ASSISTANT, null, null, "assistant-old");
    }

    private Fixture fixture() {
        SessionApplicationService sessionService = mock(SessionApplicationService.class);
        ChatRunApplicationService runService = mock(ChatRunApplicationService.class);
        ChatInteractionApplicationService interactionService = mock(ChatInteractionApplicationService.class);
        RuntimeBindingApplicationService bindingService = mock(RuntimeBindingApplicationService.class);
        ChatRunMessagePlan messagePlan = messagePlan();
        ChatRun run = mock(ChatRun.class);
        when(sessionService.prepareRunMessage(any(), any(), any(), any(), any()))
                .thenReturn(messagePlan);
        when(runService.insertRunning(any())).thenReturn(run);
        return new Fixture(
                new ChatRunAdmissionCommitService(
                        sessionService, runService, interactionService, bindingService),
                sessionService,
                runService,
                interactionService,
                bindingService);
    }

    private ChatRunMessagePlan messagePlan() {
        ChatMessage userMessage = mock(ChatMessage.class);
        when(userMessage.id()).thenReturn("msg1");
        return new ChatRunMessagePlan(ChatRunMode.NEXT, null, userMessage, null);
    }

    private ChatCommand command(String targetType, String targetId, IntentExpertScope scope) {
        return new ChatCommand(
                "cmd1", USER.tenantId(), USER.ownerUserId(), "session1", null, "web", "query",
                List.of(), Map.of(), targetType, targetId, ChatRunMode.NEXT, null, null, null)
                .withIntentExpertScope(scope);
    }

    private ChatSession session(IntentExpertScope scope) {
        Instant now = Instant.parse("2026-09-05T00:00:00Z");
        return new ChatSession(
                "session1", USER.tenantId(), USER.ownerUserId(), "title", "ACTIVE", "web",
                null, "session1", null, null, 0L,
                IntentExpertContext.replaceSessionMetadata(null, scope), now, now);
    }

    private AdmissionCancellation cancellation() {
        Instant now = Instant.parse("2026-09-05T00:00:00Z");
        RuntimeBinding previous = new RuntimeBinding(
                "binding-a", USER.tenantId(), USER.ownerUserId(), "session1", "domain-agent",
                "leaf-a", "runtime-a", RuntimeBindingStatus.ACTIVE, "run-old", null,
                now, now, Map.of());
        return new AdmissionCancellation(previous, previous.withStatus(RuntimeBindingStatus.CANCELLED));
    }

    private record Fixture(
            ChatRunAdmissionCommitService service,
            SessionApplicationService sessionService,
            ChatRunApplicationService runService,
            ChatInteractionApplicationService interactionService,
            RuntimeBindingApplicationService bindingService
    ) {
    }
}
