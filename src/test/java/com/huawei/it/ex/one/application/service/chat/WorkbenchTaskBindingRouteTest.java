/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.integration.runtime.RuntimeBindingCache;
import com.huawei.it.ex.one.application.integration.runtime.RuntimeBindingRepository;
import com.huawei.it.ex.one.application.service.runtime.RuntimeBindingApplicationService;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskChatBinding;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskFault;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatSession;
import com.huawei.it.ex.one.domain.runtime.RuntimeBinding;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

class WorkbenchTaskBindingRouteTest {
    @Test
    void onlyMappedSkillCanBeSavedAsExplicitDomainBinding() {
        var bridge = mock(WorkbenchTaskChatBinding.class);
        var repo = mock(RuntimeBindingRepository.class);
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
        var bindings = new RuntimeBindingApplicationService(repo, mock(RuntimeBindingCache.class),
                (type, context) -> "binding", Duration.ZERO, "relay");
        var route = new RouteResolutionCoordinator(bindings, null, null);
        route.setWorkbenchTaskBinding(bridge);
        var user = new UserContext("t", "u", "User");
        var session = mock(ChatSession.class);
        when(session.id()).thenReturn("S");
        when(bridge.target(user, "S")).thenReturn("skill-close-001")
                .thenThrow(new WorkbenchTaskFault(503, "WORKBENCH_AGENT_SKILL_UNMAPPED"));
        var binding = new AtomicReference<RuntimeBinding>();
        var prepare = new RouteResolutionCoordinator.InitialRoutePreparation(user, session, "run", null, null,
                new ExplicitRuntimeTarget(ExplicitRuntimeTarget.Type.DOMAIN_AGENT, "untrusted"), false,
                new AtomicReference<>(), binding, new AtomicReference<>(), null, null, new RuntimeBindingDispatchLifecycle());
        route.prepareInitial(prepare);
        assertThat(binding.get().provider()).isEqualTo("domain-agent");
        assertThat(binding.get().metadata()).containsEntry("domainAgentId", "skill-close-001");
        assertThatThrownBy(() -> route.prepareInitial(prepare)).hasMessage("WORKBENCH_AGENT_SKILL_UNMAPPED");
        verify(repo, times(1)).save(any());
    }
}
