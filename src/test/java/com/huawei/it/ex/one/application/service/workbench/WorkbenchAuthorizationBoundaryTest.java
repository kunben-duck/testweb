/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentRequest;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.integration.identity.VerifiedWorkbenchIdentity;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort.CreationScope;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.application.integration.notification.UserNotificationPublisher;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchTaskRepository;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.notification.UserNotification;
import com.huawei.it.ex.one.domain.notification.UserNotificationRecipient;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.web.reactive.context.ReactiveWebApplicationContext;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

class WorkbenchAuthorizationBoundaryTest {
    private final WorkbenchProperties config = new WorkbenchProperties();
    private final WorkbenchTaskJson json = new WorkbenchTaskJson(new ObjectMapper());
    private final WorkbenchAuthorizationPort port = mock(WorkbenchAuthorizationPort.class);
    private final UserNotificationPublisher notifications = mock(UserNotificationPublisher.class);
    private final UserContext user = new UserContext("tenant", "user", "User");
    private final DomainAgentRequest request = new DomainAgentRequest(user, "session", "run", "skill", "remote", "Q",
            List.of(), Map.of("agentId", "injected", "tenant", "untrusted"), RuntimeForwardHeaders.empty());

    @BeforeEach
    void configure() {
        config.setEnabled(true);
        config.setSigningKey("k".repeat(32));
        config.setAgentSkillMappings(Map.of("tenant", Map.of("A", "skill"), "other", Map.of("A", "skill")));
    }

    private WorkbenchTaskAccess access() {
        return new WorkbenchTaskAccess(config, json, new WorkbenchAgentSkills(config), Optional.of(port));
    }

    @Test
    void missingCreationAuthorizationPreventsIssuingChatCredentials() {
        var access = new WorkbenchTaskAccess(config, json, new WorkbenchAgentSkills(config));
        assertThat(access.issue(request)).isNull();
        verifyNoInteractions(port);
    }

    @Test
    void userCaptureRequiresNonblankIdentityAndPreservesReactiveSubscriberContext() {
        var current = new AtomicReference<>(user);
        var captured = new WorkbenchIdentityTrust(current::get).captureUser();
        var webflux = new WorkbenchIdentityTrust(current::get, mock(ReactiveWebApplicationContext.class)).captureUser();
        current.set(null);
        StepVerifier.create(captured).expectNext(user).verifyComplete();
        StepVerifier.create(webflux).expectNext(user).verifyComplete();
        var empty = new WorkbenchIdentityTrust(() -> new UserContext("tenant", " ", "x"));
        assertThatThrownBy(empty::requireUser).hasMessage("VERIFIED_USER_IDENTITY_REQUIRED");
        var reactive = new WorkbenchIdentityTrust(new VerifiedWorkbenchIdentity() {
            public UserContext resolve() { throw new AssertionError("not a servlet request"); }
            public Mono<UserContext> resolveReactive() {
                return Mono.deferContextual(ctx -> Mono.justOrEmpty(ctx.<UserContext>getOrEmpty(UserContext.class)));
            }
        }, mock(ReactiveWebApplicationContext.class)).captureUser();
        StepVerifier.create(reactive).expectErrorMessage("VERIFIED_USER_IDENTITY_REQUIRED").verify();
        StepVerifier.create(reactive.contextWrite(ctx -> ctx.put(UserContext.class, user))).expectNext(user).verifyComplete();
    }

    @Test
    void disabledWorkbenchRejectsMachineWritesBeforeUsingTheirPayloads() {
        config.setEnabled(false);
        var access = access();
        var store = mock(WorkbenchTaskRepository.class);
        var changes = mock(WorkbenchTaskStateChanges.class);
        var outputs = mock(WorkbenchTaskOutputs.class);
        var create = new WorkbenchTaskCreation(store, access, mock(WorkbenchTaskExtensions.class),
                mock(WorkbenchTaskLedger.class), json, notifications);
        var ingress = new WorkbenchTaskIngress(access, changes, outputs, new StaticListableBeanFactory()
                .getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
        assertThatThrownBy(() -> create.create(json.object())).hasMessage("TASK_RESOURCE_NOT_FOUND");
        assertThatThrownBy(() -> ingress.sync("T", json.object())).hasMessage("TASK_RESOURCE_NOT_FOUND");
        assertThat(access.issue(request)).isNull();
        verifyNoInteractions(store, changes, outputs, port, notifications);
    }

    @Test
    void bothSyncPathsPassTheTaskIdAndDeclaredBusinessAgent() {
        var changes = mock(WorkbenchTaskStateChanges.class);
        var outputs = mock(WorkbenchTaskOutputs.class);
        var ingress = new WorkbenchTaskIngress(access(), changes, outputs, new StaticListableBeanFactory()
                .getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
        var state = json.object().put("kind", "STATE_CHANGE").put("agentId", "B");
        var frames = json.object().put("kind", "OUTPUT_FRAMES").put("agentId", "C");
        when(changes.sync("T", state)).thenReturn(state);
        when(outputs.append("T", frames)).thenReturn(frames);
        assertThat(ingress.sync("T", state)).isEqualTo(state);
        assertThat(ingress.sync("T", frames)).isEqualTo(frames);
        verifyNoInteractions(port);
    }

    @Test
    void chatCredentialBindsTenantAppAgentAndUserAtRedemption() throws Exception {
        var access = access();
        assertThat(access.issue(request)).isNull();
        when(port.creationApp(new CreationScope(user, "session", "run", "A", "skill"))).thenReturn(Optional.of("app"));
        String token = access.issue(request);
        var claims = access.verify(token, "app", "A", "user");
        assertThat(claims.path("session").asText()).isEqualTo("session");
        assertThat(claims.path("run").asText()).isEqualTo("run");
        assertThat(claims.path("skillId").asText()).isEqualTo("skill");
        assertThat(claims.path("tenant").asText()).isEqualTo(user.tenantId());
        assertThatThrownBy(() -> access.verify(token, "other", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> access.verify(token, "app", "B", "user")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> access.verify(token, "app", "A", "other")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> access.verify(token + "x", "app", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String forgedPayload = encoder.encodeToString(claims.deepCopy().put("tenant", "other").toString()
                .getBytes(StandardCharsets.UTF_8));
        String forgedToken = forgedPayload + token.substring(token.indexOf('.'));
        assertThatThrownBy(() -> access.verify(forgedToken, "app", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
        claims.put("expires", Instant.now().getEpochSecond() - 1);
        String data = encoder.encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(config.getSigningKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expired = data + "." + encoder.encodeToString(mac.doFinal(("create:" + data).getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> access.verify(expired, "app", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
        config.setAgentSkillMappings(Map.of("tenant", Map.of("A", "remapped")));
        assertThatThrownBy(() -> access().verify(token, "app", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
    }

    @Test
    void chatSigningUsesTheTenantFromEachUserContext() {
        var tenants = List.of("tenant", "企业/财务");
        config.setAgentSkillMappings(Map.of("tenant", Map.of("A", "skill"), "企业/财务", Map.of("A", "skill")));
        var access = access();
        for (String tenant : tenants) {
            var sdkUser = new UserContext(tenant, "user", "User");
            var run = new DomainAgentRequest(sdkUser, "session", "run", "skill", "remote", "Q",
                    List.of(), Map.of("tenant", "untrusted"), RuntimeForwardHeaders.empty());
            when(port.creationApp(new CreationScope(sdkUser, "session", "run", "A", "skill")))
                    .thenReturn(Optional.of("app"));
            var claims = access.verify(access.issue(run), "app", "A", "user");
            assertThat(claims.required("tenant").textValue()).isEqualTo(tenant);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void directChatCreationUsesTheOwnedSessionAndOnlySignsForItsActiveRunWhenConfigured(boolean signing) {
        if (!signing) config.setSigningKey("");
        var access = access();
        var body = json.read("""
                {"channel":"CHAT","appId":"app","appName":"App","requestId":"request","locale":"en","title":"Review",
                 "status":"PENDING","agentExecutionStatus":"IDLE","owner":{"id":"user","name":"User"},
                 "creator":{"type":"USER","id":"user","name":"User"},"responsibleAgent":{"id":"A","name":"Agent"},
                 "participants":[{"id":"user","name":"User"},{"id":"reviewer","name":"Reviewer"}],"executingAgents":[]}
                """);
        var store = mock(WorkbenchTaskRepository.class);
        var create = new WorkbenchTaskCreation(store, access, new WorkbenchTaskExtensions(store, json, config),
                new WorkbenchTaskLedger(store, mock(WorkbenchTaskSignals.class), json), json,
                notifications);
        assertThatThrownBy(() -> create.create(body)).hasMessage("INVALID_sessionId");
        body.put("sessionId", "session");
        assertThatThrownBy(() -> create.create(body.deepCopy().put("channel", "AGENT"))).hasMessage("INVALID_sessionId");
        var wrongCreator = body.deepCopy();
        wrongCreator.withObject("/creator").put("id", "other-user");
        assertThatThrownBy(() -> create.create(wrongCreator)).hasMessage("TASK_ACCESS_DENIED");
        verifyNoInteractions(store, port, notifications);

        when(store.creationReceipt(any())).thenReturn(null);
        when(store.schema(any())).thenReturn(null);
        when(store.lockSourceSession(any())).thenReturn(Map.of("tenant_id", user.tenantId(), "user_id", "user"));
        when(store.activeSourceRun(anyString())).thenReturn("active-run");
        when(store.insertTask(any())).thenReturn(1);
        var result = create.create(body);
        assertThat(result.created()).isTrue();
        String taskId = result.response().required("taskId").asText();
        if (signing) {
            String receipt = result.response().required("referenceToken").textValue();
            assertThat(access.validReference(taskId, "active-run", "session", receipt)).isTrue();
            assertThat(access.validReference(taskId, "different-run", "session", receipt)).isFalse();
            assertThat(access.validReference(taskId, "active-run", "different-session", receipt)).isFalse();
        } else {
            assertThat(result.response().has("referenceToken")).isFalse();
            verify(store, never()).activeSourceRun(anyString());
        }
        ArgumentCaptor<Map<String, Object>> source = ArgumentCaptor.captor();
        verify(store).insertSource(source.capture());
        assertThat(source.getValue()).containsEntry("task_id", taskId)
                .containsEntry("tenant_id", user.tenantId()).containsEntry("user_id", "user")
                .containsEntry("session_id", "session").containsEntry("relation_type", "SOURCE");
        verifySourceSessionIsOnlySentToOwner(taskId);
        verifyNoInteractions(port);
    }

    @Test
    void chatCreationAndReplayUseOnlyTheScopeOfTheVerifiedCredential() {
        var access = access();
        when(port.creationApp(new CreationScope(user, "session", "run", "A", "skill"))).thenReturn(Optional.of("app"));
        var body = json.read("""
                {"channel":"CHAT","appId":"app","appName":"App","requestId":"request","locale":"en","title":"Review",
                 "status":"PENDING","agentExecutionStatus":"IDLE","owner":{"id":"user","name":"User"},
                 "creator":{"type":"USER","id":"user","name":"User"},"responsibleAgent":{"id":"A","name":"Agent"},
                 "participants":[{"id":"user","name":"User"},{"id":"reviewer","name":"Reviewer"}],"executingAgents":[]}
                """).put("taskCreationContext", access.issue(request));
        var store = mock(WorkbenchTaskRepository.class);
        var signals = mock(WorkbenchTaskSignals.class);
        var create = new WorkbenchTaskCreation(store, access, new WorkbenchTaskExtensions(store, json, config),
                new WorkbenchTaskLedger(store, signals, json), json, notifications);
        when(store.creationReceipt(any())).thenReturn(null);
        when(store.lockSourceSession(any())).thenReturn(Map.of("tenant_id", user.tenantId(), "user_id", "user"));
        when(store.schema(any())).thenReturn(Map.of("schema_version", "1", "definition_json", "{}"));
        when(store.insertTask(any())).thenReturn(1);

        assertThatThrownBy(() -> create.create(body.deepCopy().put("appId", "different"))).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> create.create(body.deepCopy().put("tenantId", "other")))
                .isInstanceOfSatisfying(WorkbenchTaskFault.class, fault -> {
                    assertThat(fault.status()).isEqualTo(403);
                    assertThat(fault.getMessage()).isEqualTo("TASK_ACCESS_DENIED");
                });
        verifyNoInteractions(store, signals, notifications);
        body.remove(List.of("owner", "creator"));
        var accepted = create.create(body.deepCopy().put("tenantId", user.tenantId()));
        assertThat(accepted.created()).isTrue();
        String id = accepted.response().required("taskId").textValue();
        assertThat(access.validReference(id, "run", "session", accepted.response().required("referenceToken").asText())).isTrue();
        ArgumentCaptor<Map<String, Object>> receipt = ArgumentCaptor.captor();
        ArgumentCaptor<Map<String, Object>> newTask = ArgumentCaptor.captor();
        verify(store).insertTask(newTask.capture());
        assertThat(newTask.getValue()).containsEntry("tenant_id", user.tenantId())
                .containsEntry("owner_id", "user").containsEntry("creator_id", "user")
                .containsEntry("owner_name", "user").containsEntry("creator_name", "user");
        verify(store).insertEvent(receipt.capture());
        verify(signals).changed(id, null);
        verifySourceSessionIsOnlySentToOwner(id);
        when(store.creationReceipt(any())).thenReturn(receipt.getValue());
        clearInvocations(store, signals);

        assertThatThrownBy(() -> create.create(body.deepCopy().put("taskCreationContext", "invalid")))
                .hasMessage("TASK_ACCESS_DENIED");
        verifyNoInteractions(store, signals);
        var replay = create.create(body);
        assertThat(replay.created()).isFalse();
        assertThat(replay.response().required("taskId").textValue()).isEqualTo(id);
        verifyNoInteractions(signals);
        verifyNoMoreInteractions(notifications);
    }

    private void verifySourceSessionIsOnlySentToOwner(String taskId) {
        verify(notifications).publish(new UserNotificationRecipient(user.tenantId(), user.ownerUserId()),
                new UserNotification("task.created", Map.of("taskId", taskId, "sessionId", "session")));
        verify(notifications).publish(new UserNotificationRecipient(user.tenantId(), "reviewer"),
                new UserNotification("task.created", Map.of("taskId", taskId)));
        verifyNoMoreInteractions(notifications);
    }

    @Test
    void proofsCannotCrossPurposeRunSessionVersionOrDisabledBoundary() {
        var access = access();
        String task = WorkbenchTaskJson.newId("task");
        String ref = access.receipt(task, "a:b", "c");
        String action = access.actionProof(task, "a:b", "c", 1);
        assertThat(access.validReference(task, "a:b", "c", ref)).isTrue();
        assertThat(access.validReference(task, "a", "b:c", ref)).isFalse();
        assertThat(access.validAction(task, "a:b", "c", 1, action)).isTrue();
        assertThat(access.validAction(task, "a:b", "c", 2, action)).isFalse();
        assertThat(access.validAction(task, "a:b", "c", 1, ref)).isFalse();
        assertThat(access.validReference(task, "a:b", "c", action)).isFalse();
        config.setEnabled(false);
        assertThat(access.validReference(task, "a:b", "c", ref)).isFalse();
        assertThat(access.actionProof(task, "a:b", "c", 1)).isNull();
    }
}
