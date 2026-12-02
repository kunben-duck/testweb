/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentRequest;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.integration.identity.VerifiedWorkbenchIdentity;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort.CreationScope;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchTaskRepository;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.infrastructure.security.ApplicationAuthContextProvider;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
    private final UserContext user = new UserContext("tenant", "user", "User");
    private final WorkbenchIdentityTrust trust = new WorkbenchIdentityTrust((VerifiedWorkbenchIdentity) () -> user);
    private final DomainAgentRequest request = new DomainAgentRequest(user, "session", "run", "skill", "remote", "Q",
            List.of(), Map.of("agentId", "injected", "tenant", "untrusted"), RuntimeForwardHeaders.empty());

    @BeforeEach
    void configure() {
        config.setEnabled(true);
        config.setSigningKey("k".repeat(32));
        config.setAgentSkillMappings(Map.of("tenant", Map.of("A", "skill"), "other", Map.of("A", "skill")));
    }

    private WorkbenchTaskAccess access(WorkbenchIdentityTrust identity) {
        return new WorkbenchTaskAccess(config, json, new WorkbenchAgentSkills(config), Optional.of(port), identity);
    }

    @Test
    void tenantHeaderAloneAdmitsMachinesButDoesNotIssueChatCredentials() {
        var access = new WorkbenchTaskAccess(config, json, new WorkbenchAgentSkills(config));
        assertThat(access.authenticate(List.of("tenant")).tenant()).isEqualTo("tenant");
        assertThat(access.issue(request)).isNull();
        var fixed = new WorkbenchIdentityTrust(new ApplicationAuthContextProvider());
        assertThatThrownBy(fixed::requireUser).hasMessage("VERIFIED_USER_IDENTITY_REQUIRED");
        StepVerifier.create(fixed.requireUserReactive()).expectErrorMessage("VERIFIED_USER_IDENTITY_REQUIRED").verify();
        when(port.creationApp(new CreationScope(user, "session", "run", "A", "skill"))).thenReturn(Optional.of("app"));
        assertThat(access(fixed).issue(request)).isNull();
    }

    @Test
    void userCaptureRequiresVerifiedNonblankIdentityAndReactiveSubscriberContext() {
        assertThat(trust.requireUser()).isEqualTo(user);
        var current = new AtomicReference<>(user);
        var captured = new WorkbenchIdentityTrust((VerifiedWorkbenchIdentity) current::get).captureUser();
        current.set(null);
        StepVerifier.create(captured).expectNext(user).verifyComplete();
        var empty = new WorkbenchIdentityTrust((VerifiedWorkbenchIdentity) () -> new UserContext("tenant", " ", "x"));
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
    void tenantHeaderUsesTheFullBusinessIdRangeWithoutARegisteredCaller() {
        var access = access(trust);
        for (var tenant : List.of("A", "aB0_.-".repeat(21) + "Z9")) {
            assertThat(access.authenticate(List.of(tenant)).tenant()).isEqualTo(tenant);
        }
        verifyNoInteractions(port);
    }

    @Test
    void bothSyncPathsReceiveTheHeaderTenantAndTheDeclaredBusinessAgent() {
        var changes = mock(WorkbenchTaskStateChanges.class);
        var outputs = mock(WorkbenchTaskOutputs.class);
        var ingress = new WorkbenchTaskIngress(changes, outputs, new StaticListableBeanFactory()
                .getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
        var caller = access(trust).authenticate(List.of("tenant"));
        var state = json.object().put("kind", "STATE_CHANGE").put("agentId", "B");
        var frames = json.object().put("kind", "OUTPUT_FRAMES").put("agentId", "C");
        when(changes.sync(caller, "T", state)).thenReturn(state);
        when(outputs.append(caller, "T", frames)).thenReturn(frames);
        assertThat(ingress.sync(caller, "T", state)).isEqualTo(state);
        assertThat(ingress.sync(caller, "T", frames)).isEqualTo(frames);
        verifyNoInteractions(port);
    }

    @Test
    void chatCredentialBindsTenantAppAgentAndUserAtRedemption() throws Exception {
        var access = access(trust);
        var caller = access.authenticate(List.of("tenant"));
        assertThat(access.issue(request)).isNull();
        when(port.creationApp(new CreationScope(user, "session", "run", "A", "skill"))).thenReturn(Optional.of("app"));
        String token = access.issue(request);
        var claims = access.verify(token, caller, "app", "A", "user");
        assertThat(claims.path("session").asText()).isEqualTo("session");
        assertThat(claims.path("run").asText()).isEqualTo("run");
        assertThat(claims.path("skillId").asText()).isEqualTo("skill");
        var other = access.authenticate(List.of("other"));
        assertThatThrownBy(() -> access.verify(token, other, "app", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> access.verify(token, caller, "other", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> access.verify(token, caller, "app", "B", "user")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> access.verify(token, caller, "app", "A", "other")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> access.verify(token + "x", caller, "app", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
        claims.put("expires", Instant.now().getEpochSecond() - 1);
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String data = encoder.encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(config.getSigningKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expired = data + "." + encoder.encodeToString(mac.doFinal(("create:" + data).getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> access.verify(expired, caller, "app", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
        config.setAgentSkillMappings(Map.of("tenant", Map.of("A", "remapped")));
        assertThatThrownBy(() -> access(trust).verify(token, caller, "app", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
    }

    @Test
    void foreignChatCredentialCannotCreateOrRecoverTheLegitimateCreationAck() {
        var access = access(trust);
        when(port.creationApp(new CreationScope(user, "session", "run", "A", "skill"))).thenReturn(Optional.of("app"));
        var body = json.read("""
                {"channel":"CHAT","appId":"app","appName":"App","requestId":"request","locale":"en","title":"Review",
                 "status":"PENDING","agentExecutionStatus":"IDLE","owner":{"id":"user","name":"User"},
                 "creator":{"type":"USER","id":"user","name":"User"},"responsibleAgent":{"id":"A","name":"Agent"},
                 "executingAgents":[]}
                """).put("taskCreationContext", access.issue(request));
        var store = mock(WorkbenchTaskRepository.class);
        var signals = mock(WorkbenchTaskSignals.class);
        var create = new WorkbenchTaskCreation(store, access, new WorkbenchTaskExtensions(store, json),
                new WorkbenchTaskLedger(store, signals, json), json);
        var home = access.authenticate(List.of("tenant"));
        var other = access.authenticate(List.of("other"));
        when(store.creationReceipt(any())).thenReturn(null);
        when(store.lockSourceSession(any())).thenReturn("session");
        when(store.schema(any())).thenReturn(Map.of("schema_version", "1", "definition_json", "{}"));
        when(store.insertTask(any())).thenReturn(1);

        assertThatThrownBy(() -> create.create(other, body)).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> create.create(home, body.deepCopy().put("appId", "different"))).hasMessage("TASK_ACCESS_DENIED");
        verifyNoInteractions(store, signals);
        var accepted = create.create(home, body);
        assertThat(accepted.created()).isTrue();
        String id = accepted.response().required("taskId").textValue();
        assertThat(access.validReference(id, "run", "session", accepted.response().required("referenceToken").asText())).isTrue();
        ArgumentCaptor<Map<String, Object>> receipt = ArgumentCaptor.captor();
        verify(store).insertEvent(receipt.capture());
        verify(signals).changed(id, null);
        when(store.creationReceipt(any())).thenReturn(receipt.getValue());
        clearInvocations(store, signals);

        assertThatThrownBy(() -> create.create(other, body)).hasMessage("TASK_ACCESS_DENIED");
        verifyNoInteractions(store, signals);
        var replay = create.create(home, body);
        assertThat(replay.created()).isFalse();
        assertThat(replay.response().required("taskId").textValue()).isEqualTo(id);
        verifyNoInteractions(signals);
    }

    @Test
    void proofsCannotCrossPurposeRunSessionVersionOrDisabledBoundary() {
        var access = access(trust);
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
