/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.AgentDataPersistenceProperties;
import com.huawei.it.ex.one.application.config.DomainAgentProperties;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.integration.domainagentconfig.DomainAgentSkillConfiguration;
import com.huawei.it.ex.one.application.service.agentdatapersistence.AgentDataPersistenceGate;
import com.huawei.it.ex.one.application.service.agentdatapersistence.AgentDataPersistencePolicy;
import com.huawei.it.ex.one.application.service.agentdatapersistence.AgentDataPersistencePolicyService;
import com.huawei.it.ex.one.application.service.agentdatapersistence.AgentDataPersistenceState;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Claim;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Result;
import com.huawei.it.ex.one.application.service.chat.WorkbenchCalendarChatLauncher;
import com.huawei.it.ex.one.application.service.domainagentconfig.DomainAgentSkillConfigurationService;
import com.huawei.it.ex.one.application.service.security.PermissionChecker;
import com.huawei.it.ex.one.domain.chat.ChatRunStartResult;
import com.huawei.it.ex.one.domain.routing.RouteTarget;

import reactor.core.publisher.Mono;

import org.junit.jupiter.api.Test;

import java.time.Instant;

class WorkbenchCalendarChatAdapterTest {
    private final Claim claim = new Claim("t", "app", "a", "trigger", "42", "skill", "question",
            "owner", 1, Instant.now().plusSeconds(120));
    private final WorkbenchCalendarChatStore store = mock(WorkbenchCalendarChatStore.class);
    private final WorkbenchCalendarChatLauncher launcher = mock(WorkbenchCalendarChatLauncher.class);
    private final PermissionChecker permissions = mock(PermissionChecker.class);

    @Test
    void dispatchesDirectlyToTheFrozenSkillAsTheArranger() {
        when(store.eligibility(claim)).thenReturn("READY", "ALREADY_ADMITTED");
        var adapter = new WorkbenchCalendarChatAdapter(store, launcher, permissions, true);
        when(launcher.startRun(any())).thenAnswer(call -> {
            WorkbenchCalendarInvocation invocation = call.getArgument(0);
            verify(permissions).checkChatPermission(invocation.user());
            assertThat(invocation.user().tenantId()).isEqualTo("t");
            assertThat(invocation.user().ownerUserId()).isEqualTo("42");
            var command = invocation.command();
            assertThat(command.targetType()).isEqualTo("DOMAIN_AGENT");
            assertThat(command.targetId()).isEqualTo("skill");
            assertThat(command.commandId()).isEqualTo("trigger");
            assertThat(command.appId()).isEqualTo("app");
            assertThat(command.message()).isEqualTo("question");
            return Mono.just(new ChatRunStartResult("run", "session", 1, Instant.now(), "topic", "message"));
        });
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.ADMITTED);
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.ALREADY_ADMITTED);
        verify(launcher).startRun(any());
    }

    @Test
    void localChatPermissionStillAppliesAndRechecksTheFenceOnDenial() {
        when(store.eligibility(claim)).thenReturn("READY");
        var adapter = new WorkbenchCalendarChatAdapter(store, launcher, permissions, true);
        doThrow(new SecurityException("revoked")).when(permissions).checkChatPermission(any());
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.CHAT_ACCESS_DENIED);
        when(store.eligibility(claim)).thenReturn("READY", "ALREADY_ADMITTED");
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.ALREADY_ADMITTED);
        verifyNoInteractions(launcher);
    }

    @Test
    void neverFallsBackToCacheOnlyHistoryAndDoesNotReenterAnExistingOrExpiredAdmission() {
        when(store.eligibility(claim)).thenReturn("READY", "READY", "VERIFYING", "MISSED", "STALE_CLAIM");
        var adapter = new WorkbenchCalendarChatAdapter(store, launcher, permissions, false);
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.HISTORY_REQUIRED);
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.VERIFYING);
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.MISSED);
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.STALE_CLAIM);
        verifyNoInteractions(permissions, launcher);
    }

    @Test
    void onlyScheduledChatSkipsSkillLookupAndPreservesTheExistingPolicy() {
        var props = new AgentDataPersistenceProperties();
        props.setEnabled(true);
        var skills = mock(DomainAgentSkillConfigurationService.class);
        var invocation = new WorkbenchCalendarInvocation(claim);
        var headers = new RuntimeForwardHeaders(null, Instant.now(), invocation);
        var target = RouteTarget.domainAgent("skill", "direct");
        var gate = new AgentDataPersistenceGate(new AgentDataPersistencePolicyService(props), skills,
                new DomainAgentProperties());
        var state = AgentDataPersistenceState.full().tighten(AgentDataPersistencePolicy.ASSISTANT_PLACEHOLDER);
        assertThat(gate.resolve(invocation.user(), target, state, headers).block()).isSameAs(state);
        assertThat(state.placeholderMode()).isTrue();
        verifyNoInteractions(skills);

        // 普通对话即使没有 Cookie 也应按技能配置执行留存策略。
        when(skills.resolve(any(), any(), any())).thenReturn(Mono.just(new DomainAgentSkillConfiguration("skill", false)));
        assertThat(gate.resolve(invocation.user(), target, null, RuntimeForwardHeaders.empty()).block().placeholderMode())
                .isTrue();
        verify(skills).resolve(invocation.user(), "skill", RuntimeForwardHeaders.empty());
    }
}
