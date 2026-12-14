/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.AgentDataPersistenceProperties;
import com.huawei.it.ex.one.application.config.DomainAgentProperties;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.integration.domainagentconfig.DomainAgentSkillConfiguration;
import com.huawei.it.ex.one.application.service.agentdatapersistence.AgentDataPersistenceGate;
import com.huawei.it.ex.one.application.service.agentdatapersistence.AgentDataPersistencePolicyService;
import com.huawei.it.ex.one.application.service.auth.AuthHeaderProviderRegistry;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Claim;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Result;
import com.huawei.it.ex.one.application.service.chat.WorkbenchCalendarChatLauncher;
import com.huawei.it.ex.one.application.service.domainagentconfig.DomainAgentSkillConfigurationService;
import com.huawei.it.ex.one.application.service.security.PermissionChecker;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.routing.RouteTarget;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

class WorkbenchCalendarDelegationTest {
    private final Claim claim = new Claim("t", "app", "a", "trigger", "42", "protected-ref", "skill", "question",
            "owner", 1, Instant.now().plusSeconds(120));
    private final WorkbenchCalendarChatStore store = mock(WorkbenchCalendarChatStore.class);
    private final WorkbenchCalendarChatLauncher launcher = mock(WorkbenchCalendarChatLauncher.class);
    private final WorkbenchCalendarDelegationPort broker = mock(WorkbenchCalendarDelegationPort.class);
    private final PermissionChecker permissions = mock(PermissionChecker.class);

    @Test
    void rejectsMissingRevokedOrUnavailableAuthorityBeforeAdmissionAndRechecksTheFence() {
        when(store.eligibility(claim)).thenReturn("READY");
        var adapter = new WorkbenchCalendarChatAdapter(store, broker, launcher, permissions, true);
        when(broker.exchange(claim)).thenReturn(null).thenThrow(new IllegalStateException("broker unavailable"))
                .thenReturn(grant());
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.AUTH_REQUIRED);
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.AUTH_REQUIRED);
        doThrow(new SecurityException("revoked")).when(permissions).checkChatPermission(any());
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.AUTH_REQUIRED);
        when(store.eligibility(claim)).thenReturn("READY", "ALREADY_ADMITTED");
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.ALREADY_ADMITTED);
        verifyNoInteractions(launcher);
    }

    @Test
    void neverFallsBackToCacheOnlyHistoryAndDoesNotReenterAnExistingOrExpiredAdmission() {
        when(store.eligibility(claim)).thenReturn("READY", "READY", "VERIFYING", "MISSED", "STALE_CLAIM");
        var adapter = new WorkbenchCalendarChatAdapter(store, broker, launcher, permissions, false);
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.AUTH_REQUIRED);
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.VERIFYING);
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.MISSED);
        assertThat(adapter.dispatch(claim)).isEqualTo(Result.STALE_CLAIM);
        verifyNoInteractions(broker, permissions, launcher);
    }

    @Test
    void exchangesOnlyTheProtectedReferenceAndValidatesTheAuthenticatedBrokerReply() throws Exception {
        var sent = new AtomicReference<String>();
        var reply = new AtomicReference<>(reply());
        var client = WebClient.builder().exchangeFunction(req -> {
            assertThat(req.headers().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo("Service secret");
            assertThat(req.headers()).doesNotContainKey(HttpHeaders.COOKIE);
            var http = new MockClientHttpRequest(req.method(), req.url());
            return req.writeTo(http, ExchangeStrategies.withDefaults()).then(Mono.defer(http::getBodyAsString))
                    .doOnNext(sent::set).thenReturn(ClientResponse.create(HttpStatus.OK)
                            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE).body(reply.get()).build());
        }).build();
        var service = mock(AuthHeaderProviderRegistry.class);
        when(service.headers(any())).thenReturn(Map.of(HttpHeaders.AUTHORIZATION, "Service secret"));
        var exchange = new WorkbenchCalendarHttpDelegation("https://broker.invalid/exchange", service, client);
        var result = exchange.exchange(claim);
        assertThat(result).isNotNull();
        assertThat(result.user().ownerUserId()).isEqualTo("42");
        assertThat(result.toString()).doesNotContain(result.bearer());
        assertThat(new ObjectMapper().findAndRegisterModules().writeValueAsString(result)).doesNotContain("private-token");
        assertThat(sent.get()).contains("protected-ref", "WORKBENCH_CALENDAR_TASK_CREATE")
                .doesNotContain("question", "private-token", "Service secret");
        var json = new ObjectMapper();
        for (String field : List.of("user", "appId", "skillId", "purpose", "triggerDeduplication",
                "scheduledTaskCreation", "historyAllowed", "bearer", "expiresAt")) {
            var invalid = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(reply());
            invalid.remove(field);
            reply.set(json.writeValueAsString(invalid));
            assertThat(exchange.exchange(claim)).as("missing %s", field).isNull();
        }
        reply.set(reply().replace("\"globalUserId\":42", "\"globalUserId\":43"));
        assertThat(exchange.exchange(claim)).isNull();
        reply.set(reply().replace("\"t\"", "\"wrong-tenant\""));
        assertThat(exchange.exchange(claim)).isNull();
        verifyNoInteractions(launcher);
    }

    @Test
    void brokerCannotOverrideTheSkillsOwnNoStorePolicy() {
        var props = new AgentDataPersistenceProperties();
        props.setEnabled(true);
        var skills = mock(DomainAgentSkillConfigurationService.class);
        var delegated = new WorkbenchCalendarInvocation(claim, grant());
        var headers = new RuntimeForwardHeaders(null, Instant.now(), delegated);
        var target = RouteTarget.domainAgent("skill", "direct");
        when(skills.resolve(any(), any(), any())).thenReturn(Mono.just(new DomainAgentSkillConfiguration("skill", false)));
        var gate = new AgentDataPersistenceGate(new AgentDataPersistencePolicyService(props), skills, new DomainAgentProperties());
        assertThatThrownBy(() -> gate.resolve(delegated.user(), target, null, headers).block())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("retained answer history");
        assertThat(gate.resolve(delegated.user(), target, null, RuntimeForwardHeaders.empty()).block().placeholderMode())
                .isTrue();
    }

    @Test
    void bearerIsOneUseOnlyAndCannotBeCombinedWithACookie() {
        var delegated = new WorkbenchCalendarInvocation(claim, grant());
        assertThatThrownBy(() -> new RuntimeForwardHeaders("browser", Instant.now(), delegated))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(delegated::takeBearer).isInstanceOf(IllegalStateException.class);
        delegated.committed("session", "run", "message");
        assertThat(delegated.takeBearer()).isEqualTo("private-token");
        assertThatThrownBy(delegated::takeBearer).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void noAnonymousExchangeAndNoBrowserCookie() {
        var service = mock(AuthHeaderProviderRegistry.class);
        var client = WebClient.builder().exchangeFunction(req -> { throw new AssertionError("unexpected request"); }).build();
        when(service.headers(any())).thenReturn(Map.of()).thenReturn(Map.of("cookie", "browser"));
        var exchange = new WorkbenchCalendarHttpDelegation("https://broker.invalid/exchange", service, client);
        assertThat(exchange.exchange(claim)).isNull();
        assertThat(exchange.exchange(claim)).isNull();
        assertThat(new WorkbenchCalendarHttpDelegation("http://broker.invalid", service, client).exchange(claim)).isNull();
    }

    private static String reply() {
        return """
                {"user":{"tenantId":"t","userId":"enterprise","globalUserId":42},"appId":"app","skillId":"skill",
                 "purpose":"WORKBENCH_CALENDAR_TASK_CREATE","historyAllowed":true,"scheduledTaskCreation":true,
                 "triggerDeduplication":true,"expiresAt":"%s","bearer":"private-token"}
                """.formatted(Instant.now().plusSeconds(90));
    }

    private static WorkbenchCalendarDelegationPort.Grant grant() {
        return new WorkbenchCalendarDelegationPort.Grant(new UserContext("t", "42", "user"), "app", "skill",
                WorkbenchCalendarDelegationPort.PURPOSE, true, true, true, Instant.now().plusSeconds(90), "private-token");
    }
}
