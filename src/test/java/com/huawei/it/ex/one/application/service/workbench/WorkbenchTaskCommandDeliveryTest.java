/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.huawei.it.ex.one.application.config.DomainAgentProperties;
import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentRequest;
import com.huawei.it.ex.one.application.integration.agent.RuntimeForwardHeaders;
import com.huawei.it.ex.one.application.integration.workbench.WorkbenchConversationRepository;
import com.huawei.it.ex.one.application.integration.workbench.WorkbenchConversationRepository.*;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.ConfiguredDomainAgentClient;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.DomainAgentChatRequestMapper;
import com.huawei.it.ex.one.infrastructure.runtime.domainagent.DomainAgentResponseNormalizer;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class WorkbenchTaskCommandDeliveryTest {
    final ObjectMapper mapper = new ObjectMapper();
    final WorkbenchTaskJson json = new WorkbenchTaskJson(mapper);
    final UserContext user = new UserContext("t", "owner", "Owner");
    final WorkbenchTaskSessions links = mock(WorkbenchTaskSessions.class);
    final WorkbenchConversationRepository store = mock(WorkbenchConversationRepository.class);

    @Test
    void controlTravelsOnRealChatStreamWithRealSessionAndUserMessage() {
        var wire = new AtomicReference<String>();
        var cookie = new AtomicReference<String>();
        var server = HttpServer.create().host("127.0.0.1").port(0).route(routes -> routes.post("/chat",
                (request, response) -> request.receive().aggregate().asString().flatMap(text -> {
                    wire.set(text);
                    cookie.set(request.requestHeaders().get("Cookie"));
                    return response.header("Content-Type", "application/x-ndjson")
                            .sendString(Mono.just("{\"endFlag\":true}\n")).then();
                }))).bindNow();
        try {
            var client = client(server.port());
            client.query(request()).collectList().block(Duration.ofSeconds(5));
            var sent = json.read(wire.get());
            assertThat(sent.path("workbenchAction").path("requestId").asText()).isEqualTo("key");
            assertThat(sent.path("workbenchAction").path("actorUserId").asText()).isEqualTo("owner");
            assertThat(sent.path("sessionId").asText()).isEqualTo("remote-session");
            assertThat(sent.path("messageId").asText()).isEqualTo("user-message");
            assertThat(sent.path("skillId").asText()).isEqualTo("skill");
            assertThat(cookie.get()).isEqualTo("session=test");
            assertThat(wire.get()).doesNotContain("rogue", "confirmationToken", "workbenchCommand", "session=test");
            var pending = client.query(request());
            when(links.linked(user, "S", true)).thenThrow(WorkbenchTaskJson.missing());
            assertThatThrownBy(() -> pending.collectList().block(Duration.ofSeconds(5))).hasMessage("TASK_RESOURCE_NOT_FOUND");
        } finally { server.disposeNow(); }
    }

    @Test
    void uncertainResponseDoesNotResendControl() {
        var count = new AtomicInteger();
        var server = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) ->
                request.receive().then(Mono.fromRunnable(() -> {
                    count.incrementAndGet();
                    response.withConnection(connection -> connection.dispose());
                }))).bindNow();
        try {
            var client = client(server.port());
            assertThatThrownBy(() -> client.query(request()).collectList().block(Duration.ofSeconds(5)))
                    .isInstanceOf(RuntimeException.class);
            assertThat(count.get()).isOne();
        } finally { server.disposeNow(); }
    }

    private ConfiguredDomainAgentClient client(int port) {
        var config = new DomainAgentProperties();
        config.setEnabled(true);
        config.setBaseUrl("http://127.0.0.1:" + port);
        config.setChatPath("/chat");
        var settings = new WorkbenchProperties();
        settings.setAgentSkillMappings(Map.of("t", Map.of("A", "skill")));
        when(links.linked(user, "S", true)).thenReturn(new Task("T", "owner", "A", "PENDING", 1, 1));
        when(store.runControl(new RunKey("t", "owner", "S", "run"))).thenReturn(new Control(
                "run", "T", "START", "key",
                "{\"agentId\":\"A\",\"skillId\":\"skill\",\"sessionId\":\"S\",\"assignmentVersion\":\"1\",\"expectedTaskVersion\":\"1\"}", true));
        var bridge = new WorkbenchTaskChatBinding(links, null, store, new WorkbenchAgentSkills(settings), json, null);
        var wire = new DomainAgentChatRequestMapper(config);
        ReflectionTestUtils.setField(wire, "workbenchTaskBinding", bridge);
        return new ConfiguredDomainAgentClient(WebClient.builder(), config, wire, new DomainAgentResponseNormalizer(mapper));
    }

    private DomainAgentRequest request() {
        return new DomainAgentRequest(user, "S", "run", "skill", "remote-session", "start", "user-message",
                List.of(), Map.of("workbenchAction", "rogue", "confirmationToken", "rogue", "workbenchCommand", "rogue"),
                RuntimeForwardHeaders.fromCookieHeader("session=test", 100));
    }
}
