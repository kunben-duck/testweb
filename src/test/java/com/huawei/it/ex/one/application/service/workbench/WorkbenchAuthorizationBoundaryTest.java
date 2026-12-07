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
    private final DomainAgentRequest request = new DomainAgentRequest(user, "session", "run", "skill", "remote", "Q",
            List.of(), Map.of("agentId", "injected", "tenant", "untrusted"), RuntimeForwardHeaders.empty());

    @BeforeEach
    void configure() {
        config.setEnabled(true);
        config.setDefaultTenantId("tenant");
        config.setSigningKey("k".repeat(32));
        config.setAgentSkillMappings(Map.of("tenant", Map.of("A", "skill"), "other", Map.of("A", "skill")));
    }

    private WorkbenchTaskAccess access() {
        return new WorkbenchTaskAccess(config, json, new WorkbenchAgentSkills(config), Optional.of(port));
    }

    @Test
    void machineTenantUsesDeploymentConfigurationAndDoesNotAuthorizeChatCredentials() {
        var access = new WorkbenchTaskAccess(config, json, new WorkbenchAgentSkills(config));
        assertThat(access.machineTenant()).isEqualTo("tenant");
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
    void machineTenantIsValidatedAtConfigurationAndDisabledWorkbenchRejectsMachineWrites() {
        var access = access();
        for (var tenant : List.of("A", "aB0_.-".repeat(21) + "Z9")) {
            config.setDefaultTenantId(tenant);
            assertThat(access.machineTenant()).isEqualTo(tenant);
        }
        for (var tenant : List.of("", " ", "comma,joined", "a".repeat(129))) {
            assertThatThrownBy(() -> config.setDefaultTenantId(tenant)).isInstanceOf(IllegalArgumentException.class);
        }
        config.setEnabled(false);
        assertThatThrownBy(access::machineTenant).hasMessage("TASK_RESOURCE_NOT_FOUND");
        verifyNoInteractions(port);
    }

    @Test
    void bothSyncPathsUseTheDeploymentTenantAndTheDeclaredBusinessAgent() {
        var changes = mock(WorkbenchTaskStateChanges.class);
        var outputs = mock(WorkbenchTaskOutputs.class);
        var ingress = new WorkbenchTaskIngress(access(), changes, outputs, new StaticListableBeanFactory()
                .getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
        var tenant = config.getDefaultTenantId();
        var state = json.object().put("kind", "STATE_CHANGE").put("agentId", "B");
        var frames = json.object().put("kind", "OUTPUT_FRAMES").put("agentId", "C");
        when(changes.sync(tenant, "T", state)).thenReturn(state);
        when(outputs.append(tenant, "T", frames)).thenReturn(frames);
        assertThat(ingress.sync("T", state)).isEqualTo(state);
        assertThat(ingress.sync("T", frames)).isEqualTo(frames);
        verifyNoInteractions(port);
    }

    @Test
    void chatCredentialBindsTenantAppAgentAndUserAtRedemption() throws Exception {
        var access = access();
        var tenant = config.getDefaultTenantId();
        assertThat(access.issue(request)).isNull();
        when(port.creationApp(new CreationScope(user, "session", "run", "A", "skill"))).thenReturn(Optional.of("app"));
        String token = access.issue(request);
        var claims = access.verify(token, tenant, "app", "A", "user");
        assertThat(claims.path("session").asText()).isEqualTo("session");
        assertThat(claims.path("run").asText()).isEqualTo("run");
        assertThat(claims.path("skillId").asText()).isEqualTo("skill");
        var other = "other";
        assertThatThrownBy(() -> access.verify(token, other, "app", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> access.verify(token, tenant, "other", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> access.verify(token, tenant, "app", "B", "user")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> access.verify(token, tenant, "app", "A", "other")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> access.verify(token + "x", tenant, "app", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
        claims.put("expires", Instant.now().getEpochSecond() - 1);
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String data = encoder.encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(config.getSigningKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expired = data + "." + encoder.encodeToString(mac.doFinal(("create:" + data).getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> access.verify(expired, tenant, "app", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
        config.setAgentSkillMappings(Map.of("tenant", Map.of("A", "remapped")));
        assertThatThrownBy(() -> access().verify(token, tenant, "app", "A", "user")).hasMessage("TASK_ACCESS_DENIED");
    }

    @Test
    void chatRunCannotObtainACreationCredentialForAnotherDeploymentsTenant() {
        config.setDefaultTenantId("other");
        var access = access();
        assertThat(access.issue(request)).isNull();
        verifyNoInteractions(port);
    }

    @Test
    void foreignChatCredentialCannotCreateOrRecoverTheLegitimateCreationAck() {
        var access = access();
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
        when(store.creationReceipt(any())).thenReturn(null);
        when(store.lockSourceSession(any())).thenReturn("session");
        when(store.schema(any())).thenReturn(Map.of("schema_version", "1", "definition_json", "{}"));
        when(store.insertTask(any())).thenReturn(1);

        config.setDefaultTenantId("other");
        assertThatThrownBy(() -> create.create(body)).hasMessage("TASK_ACCESS_DENIED");
        config.setDefaultTenantId("tenant");
        assertThatThrownBy(() -> create.create(body.deepCopy().put("appId", "different"))).hasMessage("TASK_ACCESS_DENIED");
        verifyNoInteractions(store, signals);
        var accepted = create.create(body);
        assertThat(accepted.created()).isTrue();
        String id = accepted.response().required("taskId").textValue();
        assertThat(access.validReference(id, "run", "session", accepted.response().required("referenceToken").asText())).isTrue();
        ArgumentCaptor<Map<String, Object>> receipt = ArgumentCaptor.captor();
        verify(store).insertEvent(receipt.capture());
        verify(signals).changed(id, null);
        when(store.creationReceipt(any())).thenReturn(receipt.getValue());
        clearInvocations(store, signals);

        config.setDefaultTenantId("other");
        assertThatThrownBy(() -> create.create(body)).hasMessage("TASK_ACCESS_DENIED");
        config.setDefaultTenantId("tenant");
        verifyNoInteractions(store, signals);
        var replay = create.create(body);
        assertThat(replay.created()).isFalse();
        assertThat(replay.response().required("taskId").textValue()).isEqualTo(id);
        verifyNoInteractions(signals);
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
