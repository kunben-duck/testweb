/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.huawei.it.ex.one.application.integration.agent.DomainAgentRequest;
import com.huawei.it.ex.one.application.integration.workbench.WorkbenchConversationRepository;
import com.huawei.it.ex.one.application.integration.workbench.WorkbenchConversationRepository.*;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatRunMode;
import com.huawei.it.ex.one.domain.chat.ChatRunStartResult;
import com.huawei.it.ex.one.domain.chat.ChatStreamTopics;
import com.huawei.it.ex.one.domain.chat.WorkbenchAction;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

@Service
@ConditionalOnProperty(prefix = "financeex.workbench", name = "enabled", havingValue = "true")
public class WorkbenchTaskChatBinding {
    private final WorkbenchTaskSessions links;
    private final WorkbenchTaskAccess access;
    private final WorkbenchConversationRepository store;
    private final WorkbenchAgentSkills skills;
    private final WorkbenchTaskJson json;
    private final WorkbenchConfirmation confirmations;

    public WorkbenchTaskChatBinding(WorkbenchTaskSessions links, WorkbenchTaskAccess access,
            WorkbenchConversationRepository store, WorkbenchAgentSkills skills, WorkbenchTaskJson json,
            WorkbenchConfirmation confirmations) {
        this.links = links;
        this.access = access;
        this.store = store;
        this.skills = skills;
        this.json = json;
        this.confirmations = confirmations;
    }

    @Transactional(readOnly = true)
    public String target(UserContext user, String sessionId) {
        Task task = links.linked(user, sessionId, false);
        return task == null ? null : skills.requireSkill(user.tenantId(), task.agentId());
    }

    /** The Run transaction holds the session row first, including on unbound sessions being converted to SOURCE. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void checkChatAdmission(UserContext user, String sessionId) {
        Task task = links.linked(user, sessionId, true);
        if (task != null) skills.requireSkill(user.tenantId(), task.agentId());
    }

    /** Check before taking a local Run permit, including when the original Run is still active. */
    @Transactional
    public ChatRunStartResult previous(UserContext user, ChatCommand command) {
        links.requireVerified();
        validateEnvelope(command);
        links.lockLive(user, command.sessionId());
        Task task = requireOwnedTask(user, command);
        Control prior = prior(user, command, task);
        if (prior == null) {
            validateNew(user, task, command.workbenchAction());
            verifyIntent(user, command, task.taskId(), Long.toString(task.assignmentVersion()), false);
            skills.requireSkill(user.tenantId(), task.agentId());
            return null;
        }
        verifyIntent(user, command, task.taskId(), json.read(prior.detail()).path("assignmentVersion").asText(), true);
        Start start = store.firstEvent(new RunKey(user.tenantId(), user.ownerUserId(), command.sessionId(), prior.runId()));
        if (start == null) throw WorkbenchTaskJson.conflict("CONTROL_ALREADY_ADMITTED");
        return new ChatRunStartResult(prior.runId(), command.sessionId(), start.sequence(), start.createdAt(),
                ChatStreamTopics.runTopic(prior.runId()), start.messageId());
    }

    /** Caller already owns the chat session row. A later failure to insert the Run rolls back this audit. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void admit(UserContext user, ChatCommand command, String runId) {
        links.requireVerified();
        validateEnvelope(command);
        Task task = requireOwnedTask(user, command);
        if (prior(user, command, task) != null) throw WorkbenchTaskJson.conflict("CONTROL_ALREADY_ADMITTED");
        WorkbenchAction action = command.workbenchAction();
        validateNew(user, task, action);
        String skill = skills.requireSkill(user.tenantId(), task.agentId());
        var expires = verifyIntent(user, command, task.taskId(), Long.toString(task.assignmentVersion()), false);
        var detail = json.object().put("expectedTaskVersion", action.expectedTaskVersion())
                .put("assignmentVersion", Long.toString(task.assignmentVersion()))
                .put("agentId", task.agentId()).put("skillId", skill)
                .put("sessionId", command.sessionId()).put("fingerprint", fingerprint(command));
        if (expires != null) detail.put("confirmed", true).put("confirmationExpiresAt", expires.toString());
        store.audit(new AuditWrite(WorkbenchTaskJson.newId("audit"), task.taskId(), user.ownerUserId(),
                "TASK", task.taskId(), action.action(), action.requestId(), runId, "REQUESTED", detail.toString(),
                java.time.Instant.now()));
    }

    private java.time.Instant verifyIntent(UserContext user, ChatCommand command, String taskId,
            String assignment, boolean historicalReceipt) {
        var action = command.workbenchAction();
        if (!action.destructive()) return null;
        return confirmations.verify(new WorkbenchConfirmation.Intent(user.tenantId(), user.ownerUserId(),
                command.sessionId(), taskId, action.action(), action.requestId(), action.expectedTaskVersion(),
                assignment), action.confirmationToken(), historicalReceipt);
    }

    private Task requireOwnedTask(UserContext user, ChatCommand command) {
        Task task = links.linked(user, command.sessionId(), true);
        if (task == null) throw WorkbenchTaskJson.missing();
        if (!user.ownerUserId().equals(task.ownerId())) throw WorkbenchTaskJson.denied();
        return task;
    }

    private Control prior(UserContext user, ChatCommand command, Task task) {
        var key = new OpenKey(user.tenantId(), user.ownerUserId(), task.taskId(), command.workbenchAction().requestId());
        Control prior = store.priorControl(key);
        if (prior != null && !fingerprint(command).equals(json.read(prior.detail()).path("fingerprint").textValue())) {
            throw WorkbenchTaskJson.conflict("CONTROL_KEY_CONFLICT");
        }
        return prior;
    }

    private void validateEnvelope(ChatCommand c) {
        boolean hasMessage = c.sessionId() != null && !c.sessionId().isBlank() && c.message() != null && !c.message().isBlank();
        boolean newTurn = c.runMode() == ChatRunMode.NEXT && c.parentMessageId() == null
                && c.editedMessageId() == null && c.regeneratedMessageId() == null;
        boolean customRoute = c.targetType() != null || c.targetId() != null || c.routeTrigger() != null
                || c.intentExpertScope() != null || c.intentAccessName() != null || c.agentMode() != null;
        boolean interaction = c.interactionId() != null || c.interactionAction() != null || c.approved() != null
                || c.scope() != null || !c.questionnaireAnswers().isEmpty();
        if (!hasMessage || !newTurn || customRoute || interaction || !c.attachments().isEmpty() || !c.metadata().isEmpty()) {
            throw WorkbenchTaskJson.bad("workbenchAction");
        }
        if (!c.workbenchAction().destructive() && c.workbenchAction().confirmationToken() != null)
            throw WorkbenchTaskJson.bad("confirmationToken");
    }

    private String fingerprint(ChatCommand command) {
        var body = json.object().put("message", command.message()).put("sessionId", command.sessionId())
                .put("channel", command.channel()).put("language", command.language())
                .put("conversationId", command.conversationId()).put("appId", command.appId())
                .put("appName", command.appName());
        body.set("action", json.tree(command.workbenchAction()));
        return json.hash(body);
    }

    private void validateNew(UserContext user, Task task, WorkbenchAction action) {
        if (!user.ownerUserId().equals(task.ownerId())) throw WorkbenchTaskJson.denied();
        if (!Long.toString(task.taskVersion()).equals(action.expectedTaskVersion())) {
            throw WorkbenchTaskJson.conflict("STALE_TASK_VERSION");
        }
        if (!WorkbenchAction.allowed(task.status(), true).contains(action.action())) throw WorkbenchTaskJson.denied();
    }

    @Transactional
    public void decorate(DomainAgentRequest request, Map<String, Object> wire) {
        WorkbenchAction.removeReserved(wire);
        UserContext user = request.user();
        if (user == null) return;
        links.lockLive(user, request.sessionId());
        Task task = links.linked(user, request.sessionId(), true);
        if (task == null) {
            if (!links.verified()) return;
            String context = access.issue(request);
            if (context != null) wire.put("taskCreationContext", context);
            return;
        }
        String skill = skills.requireSkill(user.tenantId(), task.agentId());
        if (!skill.equals(request.domainAgentId())) throw WorkbenchTaskJson.conflict("STALE_TASK_ROUTE");
        wire.put("taskId", task.taskId());
        wire.put("assignmentVersion", Long.toString(task.assignmentVersion()));
        var control = store.runControl(new RunKey(user.tenantId(), user.ownerUserId(), request.sessionId(), request.runId()));
        if (control == null) return; // Free text has no control capability, even when the speaker is the owner.
        var detail = json.read(control.detail());
        if (!task.taskId().equals(control.taskId()) || !request.sessionId().equals(detail.path("sessionId").textValue())
                || !Long.toString(task.assignmentVersion()).equals(detail.path("assignmentVersion").textValue())
                || !task.agentId().equals(detail.path("agentId").textValue()) || !skill.equals(detail.path("skillId").textValue())) {
            throw WorkbenchTaskJson.conflict("STALE_TASK_ROUTE");
        }
        var action = new WorkbenchAction(control.action(), control.requestId(),
                detail.path("expectedTaskVersion").textValue(), null);
        validateNew(user, task, action);
        if (action.destructive() && (!control.unexpired() || !detail.path("confirmed").booleanValue()
                || !detail.path("confirmationExpiresAt").isTextual()
                || confirmations.expired(java.time.Instant.parse(detail.path("confirmationExpiresAt").textValue()))))
            throw WorkbenchTaskJson.conflict("CONFIRMATION_EXPIRED");
        wire.put("workbenchAction", Map.of("action", action.action(), "requestId", action.requestId(),
                "expectedTaskVersion", action.expectedTaskVersion(), "taskId", task.taskId(),
                "actorUserId", user.ownerUserId(), "assignmentVersion", Long.toString(task.assignmentVersion())));
    }

    public boolean sourceMatches(String task, String run, String session) {
        return store.sourceMatches(new ReferenceKey(session, run, task)) == 1;
    }
}
