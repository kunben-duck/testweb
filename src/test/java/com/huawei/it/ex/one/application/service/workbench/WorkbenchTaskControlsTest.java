/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentRequest;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.integration.workbench.WorkbenchConversationRepository;
import com.huawei.it.ex.one.application.integration.workbench.WorkbenchConversationRepository.*;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.WorkbenchAction;
import com.huawei.it.ex.one.interfaces.chat.ChatRequestTranslator;
import com.huawei.it.ex.one.interfaces.chat.dto.CreateChatRunRequest;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

class WorkbenchTaskControlsTest {
    final UserContext user = new UserContext("t", "u", "Owner");
    final WorkbenchTaskSessions links = mock(WorkbenchTaskSessions.class);
    final WorkbenchConversationRepository db = mock(WorkbenchConversationRepository.class);
    final ObjectMapper mapper = new ObjectMapper();
    final WorkbenchTaskJson json = new WorkbenchTaskJson(mapper);
    final WorkbenchProperties config = new WorkbenchProperties();
    final Instant now = Instant.parse("2026-11-30T01:00:00Z");
    WorkbenchConfirmation proofs;
    WorkbenchTaskChatBinding binding;
    final Task task = new Task("T", "u", "A", "COMPLETED", 3, 2);
    final WorkbenchConfirmation.Intent intent = new WorkbenchConfirmation.Intent("t", "u", "S", "T", "DELETE", "key", "3", "2");

    @BeforeEach
    void setup() {
        config.setAgentSkillMappings(Map.of("t", Map.of("A", "skill")));
        config.setSigningKey("a".repeat(32));
        proofs = new WorkbenchConfirmation(config, json, Clock.fixed(now, ZoneOffset.UTC));
        binding = new WorkbenchTaskChatBinding(links, null, db, new WorkbenchAgentSkills(config), json, proofs);
        when(links.linked(user, "S", true)).thenReturn(task);
    }

    @Test
    void destructiveActionRequiresSingleIntentProofAndActorStillOwningTask() {
        String valid = proofs.issueAfterConfirmation(intent);
        assertThatThrownBy(() -> binding.admit(user, command(null, "delete"), "run")).hasMessage("INVALID_CONTROL_CONFIRMATION");
        String altered = valid.substring(0, valid.indexOf('.') + 1) + "a".repeat(43);
        assertThatThrownBy(() -> binding.admit(user, command(altered, "delete"), "run")).hasMessage("INVALID_CONTROL_CONFIRMATION");
        var expired = new WorkbenchConfirmation(config, json, Clock.fixed(now.minusSeconds(300), ZoneOffset.UTC));
        assertThatThrownBy(() -> binding.admit(user, command(expired.issueAfterConfirmation(intent), "delete"), "run"))
                .hasMessage("INVALID_CONTROL_CONFIRMATION");
        when(links.linked(user, "S", true)).thenReturn(new Task("T", "other", "A", "COMPLETED", 3, 2));
        assertThatThrownBy(() -> binding.admit(user, command(valid, "delete"), "run")).hasMessage("TASK_ACCESS_DENIED");
        verify(db, never()).audit(any());
    }

    @Test
    void clientBooleanOrVersionNumberCannotStandInForSignedIntentOrWireVersion() {
        var translator = new ChatRequestTranslator();
        for (String fields : List.of("\"expectedTaskVersion\":3", "\"expectedTaskVersion\":\"3\",\"confirmed\":true",
                "\"expectedTaskVersion\":\"3\",\"actorUserId\":\"u\"")) {
            var raw = json.read("{\"sessionId\":\"S\",\"message\":\"confirm\",\"workbenchAction\":{"
                    + "\"action\":\"DELETE\",\"requestId\":\"key\"," + fields + "}}");
            assertThatThrownBy(() -> translator.toCommand(mapper.convertValue(raw, CreateChatRunRequest.class)))
                    .hasMessage("INVALID_workbenchAction");
        }
        var ordinary = translator.toCommand(mapper.convertValue(json.read("""
                {"sessionId":"S","message":"delete now","metadata":{"taskId":"T","workbenchAction":{"action":"DELETE"}}}
                """), CreateChatRunRequest.class));
        assertThat(ordinary.workbenchAction()).isNull();
        assertThat(ordinary.metadata()).isEmpty();
    }

    @Test
    void ownerReceiptSurvivesStatusChangeButDifferentMessageOrSessionCannotReuseKey() {
        String valid = proofs.issueAfterConfirmation(intent);
        var cmd = command(valid, "delete");
        binding.admit(user, cmd, "run");
        var audit = audit();
        assertThat(audit.detail()).doesNotContain(valid, "\"delete\"").contains("\"confirmed\":true", now.plusSeconds(300).toString());
        var row = control(audit);
        when(db.priorControl(any())).thenReturn(row);
        when(db.firstEvent(new RunKey("t", "u", "S", "run"))).thenReturn(new Start(9, now, "message"));
        when(links.linked(user, "S", true)).thenReturn(new Task("T", "u", "A", "TERMINATED", 4, 2));
        assertThat(binding.previous(user, cmd).firstSeq()).isEqualTo(9);
        assertThatThrownBy(() -> binding.previous(user, command(valid, "changed"))).hasMessage("CONTROL_KEY_CONFLICT");
        // A different private session for this same owner is still a different control request.
        var raw = mapper.createObjectNode().put("sessionId", "other").put("message", "delete");
        raw.putObject("workbenchAction").put("action", "DELETE").put("requestId", "key")
                .put("expectedTaskVersion", "3").put("confirmationToken", valid);
        var crossSession = new ChatRequestTranslator().toCommand(mapper.convertValue(raw, CreateChatRunRequest.class));
        when(links.linked(user, "other", true)).thenReturn(task);
        assertThatThrownBy(() -> binding.previous(user, crossSession)).hasMessage("CONTROL_KEY_CONFLICT");
        verify(db, times(1)).audit(any());
    }

    @Test
    void onlyAdmittedRunCanCarryControlAndAllAuthorityIsRecheckedAtSend() {
        var wire = new HashMap<String,Object>(Map.of("workbenchAction", "fake", "workbenchCommand", "bad",
                "taskCreationContext", "token", "taskActionContext", "fake"));
        binding.decorate(request("skill"), wire);
        assertThat(wire).doesNotContainKeys("workbenchAction", "workbenchCommand", "taskCreationContext", "taskActionContext");
        var cmd = command(proofs.issueAfterConfirmation(intent), "delete");
        binding.admit(user, cmd, "run");
        Control prior = control(audit());
        when(db.runControl(new RunKey("t", "u", "S", "run"))).thenReturn(prior);
        binding.decorate(request("skill"), wire);
        assertThat((Map<?,?>)wire.get("workbenchAction")).isEqualTo(Map.of("taskId", "T", "action", "DELETE",
                "actorUserId", "u", "requestId", "key", "expectedTaskVersion", "3", "assignmentVersion", "2"));
        assertThatThrownBy(() -> binding.decorate(request("other"), wire)).hasMessage("STALE_TASK_ROUTE");
        when(links.linked(user, "S", true)).thenReturn(new Task("T", "u", "A", "COMPLETED", 3, 3));
        assertThatThrownBy(() -> binding.decorate(request("skill"), wire)).hasMessage("STALE_TASK_ROUTE");
        when(links.linked(user, "S", true)).thenReturn(new Task("T", "u", "A", "COMPLETED", 4, 2));
        assertThatThrownBy(() -> binding.decorate(request("skill"), wire)).hasMessage("STALE_TASK_VERSION");
    }

    @Test
    void sqlScopeAndActionMatrixDoNotGrantControlInFreeTextOrWaitingState() {
        assertThat(WorkbenchAction.allowed("WAITING_HUMAN", true)).containsExactly("TERMINATE");
        assertThat(WorkbenchAction.allowed("FAILED", true)).containsExactly("TERMINATE");
        assertThat(WorkbenchAction.allowed("COMPLETED", false)).isEmpty();
        when(links.linked(user, "S", true)).thenReturn(new Task("T", "u", "unmapped", "COMPLETED", 3, 2));
        assertThatThrownBy(() -> binding.admit(user, command(proofs.issueAfterConfirmation(intent), "delete"), "run"))
                .hasMessage("WORKBENCH_AGENT_SKILL_UNMAPPED");
        verify(db, never()).audit(any());
    }

    private AuditWrite audit() {
        var capture = ArgumentCaptor.forClass(AuditWrite.class);
        verify(db).audit(capture.capture());
        return capture.getValue();
    }
    private Control control(AuditWrite a) {
        return new Control(a.runId(), a.taskId(), a.action(), a.requestId(), a.detail(), true);
    }
    private DomainAgentRequest request(String skill) {
        return new DomainAgentRequest(user, "S", "run", skill, "remote", "delete", List.of(), Map.of(), RuntimeForwardHeaders.empty());
    }
    private ChatCommand command(String token, String message) {
        var action = mapper.createObjectNode().put("action", "DELETE").put("requestId", "key").put("expectedTaskVersion", "3");
        if (token != null) action.put("confirmationToken", token);
        var dto = mapper.createObjectNode().put("sessionId", "S").put("message", message);
        dto.set("workbenchAction", action);
        return new ChatRequestTranslator().toCommand(mapper.convertValue(dto, CreateChatRunRequest.class));
    }
}
