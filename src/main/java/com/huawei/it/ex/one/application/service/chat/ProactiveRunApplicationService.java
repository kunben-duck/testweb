/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.service.security.PermissionChecker;
import com.huawei.it.ex.one.common.trace.TraceContext;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatRunStartResult;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import org.springframework.stereotype.Service;

/** Start an isolated first question. No continuation or idempotency semantics on this entry. */
@Service
public class ProactiveRunApplicationService {
    private final ChatRunStartCoordinator starts;
    private final ChatRunExecutionCoordinator execution;
    private final PermissionChecker permissions;

    ProactiveRunApplicationService(ChatRunStartCoordinator starts, ChatRunExecutionCoordinator execution,
                                   PermissionChecker permissions) {
        this.starts = starts;
        this.execution = execution;
        this.permissions = permissions;
    }

    public Mono<ChatRunStartResult> start(UserContext user, TraceContext trace, ChatCommand command,
                                          RuntimeForwardHeaders headers, ProactiveRunContext origin) {
        permissions.checkChatPermission(user);
        TraceContext snapshot = trace == null ? TraceContext.empty() : trace;
        return starts.startProactive(user, snapshot, command, attempt -> execution.executeProactive(
                        new ChatRunExecutionCoordinator.Request(user, snapshot, command, headers, attempt), origin)
                .switchOnFirst((signal, events) -> {
                    if (signal.hasValue() && !"run.started".equals(signal.get().type())) {
                        return Flux.error(new IllegalStateException("主动首问未成功启动"));
                    }
                    return events;
                }));
    }
}
