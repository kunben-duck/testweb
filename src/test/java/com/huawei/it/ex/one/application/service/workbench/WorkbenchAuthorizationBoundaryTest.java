/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentRequest;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.integration.identity.VerifiedWorkbenchIdentity;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort.CreationScope;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort.MachineGrant;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.infrastructure.security.ApplicationAuthContextProvider;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.web.reactive.context.ReactiveWebApplicationContext;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
        config.setAgentSkillMappings(Map.of("tenant", Map.of("A", "skill")));
    }

    private WorkbenchTaskAccess access(WorkbenchIdentityTrust identity) {
        return new WorkbenchTaskAccess(config, json, new WorkbenchAgentSkills(config), Optional.of(port), identity);
    }
    private MachineGrant grant(String tenant, String app, Set<String> users) {
        return new MachineGrant(tenant, app, Set.of("A", "B"), users, Set.of("candidate"));
    }

    @Test
    void missingEnterpriseAdapterAndFixedDevelopmentIdentityCannotAuthorize() {
        var access = new WorkbenchTaskAccess(config, json, new WorkbenchAgentSkills(config));
        assertThatThrownBy(access::authenticate).hasMessage("SERVICE_IDENTITY_REQUIRED");
        StepVerifier.create(access.authenticateReactive()).expectErrorMessage("SERVICE_IDENTITY_REQUIRED").verify();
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
    void aGatewayPrincipalWithoutTenantAppOrAgentScopeCannotEnter() {
        var access = access(trust);
        when(port.machine()).thenReturn(Optional.of(grant(" ", "app", Set.of())));
        assertThatThrownBy(access::authenticate).hasMessage("SERVICE_IDENTITY_REQUIRED");
        when(port.machine()).thenReturn(Optional.of(grant("tenant", "", Set.of())));
        assertThatThrownBy(access::authenticate).hasMessage("TASK_ACCESS_DENIED");
        when(port.machine()).thenReturn(Optional.of(new MachineGrant("tenant", "app", null, null, Set.of("A"))));
        assertThatThrownBy(access::authenticate).hasMessage("TASK_ACCESS_DENIED");
    }

    @Test
    void callerSnapshotSeparatesDelegationRepresentationAndHandoff() {
        var mutable = new HashSet<>(Set.of("A", "B"));
        when(port.machine()).thenReturn(Optional.of(new MachineGrant("tenant", "app", mutable, Set.of("u"), Set.of("C"))));
        var caller = access(trust).authenticate();
        var actor = caller.asAgent("B");
        mutable.add("C");
        assertThat(caller.canRepresent("C")).isFalse();
        assertThat(actor.tenant()).isEqualTo("tenant");
        assertThat(actor.canRepresent("A")).isFalse();
        assertThat(actor.canRepresent("B")).isTrue();
        assertThatThrownBy(() -> actor.asAgent("A")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> actor.app("other")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> actor.user("other")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> actor.agent("C")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> actor.handoff("B")).hasMessage("TASK_ACCESS_DENIED");
        actor.handoff("C");
        actor.user("u");
    }

    @Test
    void syncChecksAndNarrowsActorBeforeEitherWritePath() {
        var changes = mock(WorkbenchTaskStateChanges.class);
        var outputs = mock(WorkbenchTaskOutputs.class);
        var ingress = new WorkbenchTaskIngress(changes, outputs, new StaticListableBeanFactory()
                .getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
        var caller = new WorkbenchTaskAccess.Caller(grant("tenant", "app", Set.of()));
        for (String kind : List.of("STATE_CHANGE", "OUTPUT_FRAMES")) {
            var forged = json.object().put("kind", kind).put("agentId", "C").put("tenantId", "tenant");
            assertThatThrownBy(() -> ingress.sync(caller, "T", forged)).hasMessage("TASK_ACCESS_DENIED");
        }
        verifyNoInteractions(changes, outputs);
        var batch = json.object().put("kind", "STATE_CHANGE").put("agentId", "B");
        when(changes.sync(any(), eq("T"), eq(batch))).thenAnswer(i -> {
            WorkbenchTaskAccess.Caller actor = i.getArgument(0);
            assertThat(actor.id()).isEqualTo("B");
            assertThat(actor.canRepresent("A")).isFalse();
            return batch;
        });
        assertThat(ingress.sync(caller, "T", batch)).isEqualTo(batch);
    }

    @Test
    void creationNeedsUserAndAppPermissionAtIssueAndMachineScopeAtRedemption() throws Exception {
        var access = access(trust);
        var caller = new WorkbenchTaskAccess.Caller(grant("tenant", "app", Set.of("user")));
        assertThat(access.issue(request)).isNull();
        when(port.creationApp(new CreationScope(user, "session", "run", "A", "skill"))).thenReturn(Optional.of("app"));
        String token = access.issue(request);
        var claims = access.verify(token, caller, "A", "user");
        assertThat(claims.path("session").asText()).isEqualTo("session");
        assertThat(claims.path("run").asText()).isEqualTo("run");
        assertThat(claims.path("skillId").asText()).isEqualTo("skill");
        for (var denied : List.of(grant("other", "app", Set.of("user")), grant("tenant", "other", Set.of("user")),
                grant("tenant", "app", Set.of()))) {
            assertThatThrownBy(() -> access.verify(token, new WorkbenchTaskAccess.Caller(denied), "A", "user"))
                    .hasMessage("TASK_ACCESS_DENIED");
        }
        assertThatThrownBy(() -> access.verify(token, caller, "B", "user")).hasMessage("TASK_ACCESS_DENIED");
        assertThatThrownBy(() -> access.verify(token + "x", caller, "A", "user")).hasMessage("TASK_ACCESS_DENIED");
        claims.put("expires", Instant.now().getEpochSecond() - 1);
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String data = encoder.encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(config.getSigningKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expired = data + "." + encoder.encodeToString(mac.doFinal(("create:" + data).getBytes(StandardCharsets.UTF_8)));
        assertThatThrownBy(() -> access.verify(expired, caller, "A", "user")).hasMessage("TASK_ACCESS_DENIED");
        config.setAgentSkillMappings(Map.of("tenant", Map.of("A", "remapped")));
        assertThatThrownBy(() -> access(trust).verify(token, caller, "A", "user")).hasMessage("TASK_ACCESS_DENIED");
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
