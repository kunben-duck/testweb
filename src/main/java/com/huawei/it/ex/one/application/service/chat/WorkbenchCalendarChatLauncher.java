/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatAdmission;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarInvocation;
import com.huawei.it.ex.one.common.trace.TraceContext;
import com.huawei.it.ex.one.domain.chat.ChatRunStartResult;
import com.huawei.it.ex.one.domain.memory.MemoryContext;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/** Separate internal entry; shares ordinary background execution, never exposed by the chat facade. */
@Service
@ConditionalOnProperty(prefix = "financeex.workbench", name = {"enabled", "calendar.enabled"}, havingValue = "true")
public class WorkbenchCalendarChatLauncher {
    private final ChatRunStartCoordinator starts;
    private final WorkbenchCalendarChatAdmission calendar;
    private final StandardRunAdmissionCoordinator admissions;
    private final ChatRunExecutionCoordinator executions;

    WorkbenchCalendarChatLauncher(ChatRunStartCoordinator starts, WorkbenchCalendarChatAdmission calendar,
            StandardRunAdmissionCoordinator admissions, ChatRunExecutionCoordinator executions) {
        this.starts = starts;
        this.calendar = calendar;
        this.admissions = admissions;
        this.executions = executions;
    }

    public Mono<ChatRunStartResult> startRun(WorkbenchCalendarInvocation invocation) {
        var user = invocation.user();
        var command = invocation.command();
        var headers = new RuntimeForwardHeaders(null, Instant.now(), invocation);
        var trace = TraceContext.empty();
        return starts.startStandard(user, trace, command, attempt -> Flux.defer(() -> {
            starts.ensureActive(attempt, "before-calendar-admission");
            var started = calendar.admit(invocation, attempt.runId());
            invocation.committed(started.session().id(), attempt.runId(), started.result().run().userMessageId());
            var target = new ExplicitRuntimeTarget(ExplicitRuntimeTarget.Type.DOMAIN_AGENT, started.command().targetId());
            // This is a fresh private session. Its offline grant authorizes only the frozen query.
            var prepared = new StandardRunInputPreparer.PreparedRun(user, trace, headers, started.command(),
                    started.session(), List.of(), List.of(), MemoryContext.empty(), attempt.runId(), target,
                    false, true, attempt);
            var admitted = admissions.completeAdmission(prepared, started.result());
            return executions.executePrepared(new ChatRunExecutionCoordinator.Request(
                    user, trace, started.command(), headers, attempt), prepared, admitted);
        }));
    }
}
