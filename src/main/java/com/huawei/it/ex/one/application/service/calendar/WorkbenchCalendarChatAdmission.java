/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import com.huawei.it.ex.one.application.service.chat.ChatRunAdmissionCommitService;
import com.huawei.it.ex.one.application.service.chat.SessionApplicationService;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatSession;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** The winning reference, new private session, user message and Run share this database transaction. */
@Service
@ConditionalOnProperty(prefix = "financeex.workbench", name = {"enabled", "calendar.enabled"}, havingValue = "true")
public class WorkbenchCalendarChatAdmission {
    private final WorkbenchCalendarChatStore mapper;
    private final SessionApplicationService sessions;
    private final ChatRunAdmissionCommitService admission;

    public WorkbenchCalendarChatAdmission(WorkbenchCalendarChatStore mapper, SessionApplicationService sessions,
                                          ChatRunAdmissionCommitService admission) {
        this.mapper = mapper;
        this.sessions = sessions;
        this.admission = admission;
    }

    @Transactional(timeoutString = "${financeex.chat-run.external-terminal-transaction-timeout-seconds:10}")
    public Started admit(WorkbenchCalendarInvocation invocation, String runId) {
        var claim = invocation.claim();
        if (!invocation.grant().permits(claim) || !"READY".equals(mapper.eligibility(claim))) {
            throw new IllegalStateException("Calendar admission is no longer authorized");
        }
        ChatSession session = sessions.loadOrCreate(claim.command(null));
        ChatCommand command = claim.command(session.id());
        var result = admission.commitDirectDomainAgent(invocation.grant().user(), command, session, runId, List.of());
        if (mapper.attach(claim, session.id(), runId) != 1) {
            // A competing owner, deadline, or committed task won. Roll back even the new session.
            throw new IllegalStateException("Lost calendar admission fence");
        }
        return new Started(session, command, result);
    }

    public record Started(ChatSession session, ChatCommand command, ChatRunAdmissionCommitService.AdmissionResult result) {}
}
