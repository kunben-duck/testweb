/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.config.IntegrationAuthProperties;
import com.huawei.it.ex.one.application.integration.auth.AuthHeaderRequest;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;
import com.huawei.it.ex.one.application.service.auth.AuthHeaderProviderRegistry;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskLive;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskQueries;
import com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskSessions;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.infrastructure.DefaultPortImplementationConfiguration;
import com.huawei.it.ex.one.infrastructure.auth.SgovAuthHeaderProvider;
import com.huawei.it.ex.one.interfaces.workbench.WorkbenchTaskController;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import reactor.core.publisher.Mono;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

class DefaultTaskOwnerNameProviderTest {
    private static final UserContext VIEWER = new UserContext("tenant", "viewer", "Viewer");
    private final List<AuthHeaderRequest> authRequests = new CopyOnWriteArrayList<>();
    private final ObjectMapper json = new ObjectMapper();

    private AuthHeaderProviderRegistry registry() {
        var properties = new IntegrationAuthProperties();
        properties.setEnabled(true);
        var sgov = new SgovAuthHeaderProvider(properties, (request, app, secret) -> {
            authRequests.add(request);
            return Optional.of("Bearer test-intent-token");
        });
        return new AuthHeaderProviderRegistry(properties, List.of(sgov));
    }

    private record Sent(String method, String authorization, String cookie, JsonNode body) { }

    @Test
    void configuredProviderUsesIntentAuthorizationAndKeepsNamesBoundToOwners() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var received = new CopyOnWriteArrayList<Sent>();
        server.createContext("/directory", exchange -> {
            var headers = exchange.getRequestHeaders();
            JsonNode body = json.readTree(exchange.getRequestBody());
            received.add(new Sent(exchange.getRequestMethod(), headers.getFirst("Authorization"),
                    headers.getFirst("Cookie"), body));
            String response = """
                    {"code":200,"data":[
                      {"global_user_id":"102","employee_number":"30077553","full_name":"李四"},
                      {"global_user_id":999,"employee_number":"11111111","full_name":"其他用户"},
                      {"global_user_id":100000000000101,"employee_number":"00591213","full_name":"张三"}
                    ]}""";
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        var cache = mock(RedisTaskOwnerNameCache.class);
        when(cache.getAll("tenant", Set.of("100000000000101", "102", "103", "104")))
                .thenReturn(Map.of("104", "王五  00000004"));
        when(cache.getAll("tenant", Set.of("102"))).thenReturn(Map.of("102", "李四  30077553"));
        try {
            var user = mock(WorkbenchIdentityTrust.class);
            when(user.captureUser()).thenReturn(Mono.just(VIEWER));
            new ApplicationContextRunner().withUserConfiguration(DefaultPortImplementationConfiguration.class)
                    .withBean(WorkbenchIdentityTrust.class, () -> user)
                    .withBean(WorkbenchTaskQueries.class, this::queries)
                    .withBean(WorkbenchTaskSessions.class, () -> mock(WorkbenchTaskSessions.class))
                    .withBean(WorkbenchTaskLive.class, () -> mock(WorkbenchTaskLive.class))
                    .withBean(WorkbenchTaskController.class)
                    .withBean(RedisTaskOwnerNameCache.class, () -> cache)
                    .withBean(WebClient.Builder.class, () -> WebClient.builder().defaultCookie("test", "no")
                            .defaultHeader(HttpHeaders.COOKIE, "session=no"))
                    .withBean(AuthHeaderProviderRegistry.class, this::registry)
                    .withPropertyValues("financeex.workbench.enabled=true",
                            "financeex.workbench.owner-name-url=" + base + "/directory",
                            "financeex.workbench.owner-name-timeout-ms=5000")
                    .run(ctx -> {
                        var http = WebTestClient.bindToController(ctx.getBean(WorkbenchTaskController.class)).build();
                        http.get().uri("/v1/chat/tasks").exchange().expectStatus().isOk().expectBody()
                                .jsonPath("$.items[*].owner.name")
                                .isEqualTo(List.of("张三  00591213", "李四  30077553", "原名",
                                        "张三  00591213", "王五  00000004"));
                        http.get().uri("/v1/chat/tasks/T").exchange().expectStatus().isOk().expectBody()
                                .jsonPath("$.owner.id").isEqualTo("102")
                                .jsonPath("$.owner.name").isEqualTo("李四  30077553");
                    });
        } finally {
            server.stop(0);
        }
        var expected = new AuthHeaderRequest("tenant", "viewer", "intent-service",
                "task-owner-name", base, "/directory", null);
        verify(cache).getAll("tenant", Set.of("100000000000101", "102", "103", "104"));
        verify(cache).getAll("tenant", Set.of("102"));
        verify(cache).putAll("tenant", Map.of("100000000000101", "张三  00591213", "102", "李四  30077553"));
        verifyNoMoreInteractions(cache);
        assertThat(authRequests).containsExactly(expected);
        assertThat(received).extracting(r -> r.body().path("globalUserId").textValue())
                .containsExactly("100000000000101,102,103");
        assertThat(received).allSatisfy(r -> {
            assertThat(r.method()).isEqualTo("POST");
            assertThat(r.authorization()).isEqualTo("Bearer test-intent-token");
            assertThat(r.cookie()).isNull();
            assertThat(r.body().size()).isEqualTo(3);
            assertThat(r.body().path("lang").textValue()).isEqualTo("zh_CN");
            assertThat(r.body().path("pageSize").textValue()).isEqualTo("200");
        });
    }

    private WorkbenchTaskQueries queries() {
        var queries = mock(WorkbenchTaskQueries.class);
        var page = json.createObjectNode();
        var items = page.putArray("items");
        for (String id : List.of("100000000000101", "102", "103", "100000000000101", "104")) {
            items.addObject().putObject("owner").put("id", id).put("name", "原名");
        }
        var detail = json.createObjectNode();
        detail.putObject("owner").put("id", "102").put("name", "原名");
        when(queries.list(eq(VIEWER), anyMap(), eq(50))).thenReturn(page);
        when(queries.detail(VIEWER, "T", null)).thenReturn(detail);
        return queries;
    }

    @Test
    void directoryFailureOnlyFallsBackForUncachedOwners() {
        var cache = mock(RedisTaskOwnerNameCache.class);
        when(cache.getAll(eq("tenant"), anySet())).thenReturn(Map.of("101", "张三  00591213"));
        var client = WebClient.builder().exchangeFunction(request -> Mono.error(new IllegalStateException("offline")));
        var provider = new DefaultTaskOwnerNameProvider(client, registry(), "https://example.invalid",
                Duration.ofSeconds(1), cache);
        var lookup = provider.forQuery(VIEWER, Set.of("101", "102"));
        assertThat(lookup.resolveName("101", "原名")).isEqualTo("张三  00591213");
        assertThat(lookup.resolveName("102", "原名")).isEqualTo("原名");
        verify(cache).getAll("tenant", Set.of("101", "102"));
        verifyNoMoreInteractions(cache);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "invalid-json",
            "{\"code\":500,\"data\":[{\"global_user_id\":101,\"full_name\":\"错\",\"employee_number\":\"01\"}]}",
            "{\"code\":200,\"data\":[{\"global_user_id\":101,\"full_name\":\"张三\"}]}",
            "{\"code\":200,\"data\":[{\"global_user_id\":101,\"employee_number\":\"01\",\"full_name\":\" \"}]}",
            "{\"code\":200,\"data\":[{\"full_name\":\"错\",\"employee_number\":\"01\"}]}",
            "{\"code\":200,\"data\":[{\"full_name\":\"错\",\"employee_number\":\"01\",\"global_user_id\":103}]}",
            "{\"code\":200,\"data\":[{\"global_user_id\":101,\"full_name\":\"错\",\"employee_number\":\"01\"},{\"global_user_id\":101}]}"
    })
    void invalidOrAmbiguousRowsKeepTheStoredName(String payload) {
        var client = WebClient.builder().exchangeFunction(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE).body(payload).build()));
        var provider = new DefaultTaskOwnerNameProvider(client, registry(), "https://example.invalid", Duration.ofSeconds(1));
        assertThat(provider.resolveName("101", "原名")).isEqualTo("原名");
    }

    @Test
    void neverCallsTheDirectoryWithoutAuthorization() {
        var calls = new AtomicInteger();
        var client = WebClient.builder().exchangeFunction(request -> {
            calls.incrementAndGet();
            return Mono.empty();
        });
        var auth = new AuthHeaderProviderRegistry(new IntegrationAuthProperties(), List.of());
        var provider = new DefaultTaskOwnerNameProvider(client, auth, "https://example.invalid", Duration.ofSeconds(1));
        assertThat(provider.resolveName("101", "原名")).isEqualTo("原名");
        assertThat(calls).hasValue(0);
    }

    @Test
    void boundsTheWholePageWhenTheDirectoryDoesNotRespond() {
        var calls = new AtomicInteger();
        var client = WebClient.builder().exchangeFunction(request -> {
            calls.incrementAndGet();
            return Mono.never();
        });
        var provider = new DefaultTaskOwnerNameProvider(client, registry(), "https://example.invalid", Duration.ofMillis(200));
        var lookup = provider.forQuery(VIEWER, Set.of("101", "102", "103", "104", "105"));
        assertThat(lookup.resolveName("105", "原名")).isEqualTo("原名");
        assertThat(calls).hasValue(1);
    }
}
