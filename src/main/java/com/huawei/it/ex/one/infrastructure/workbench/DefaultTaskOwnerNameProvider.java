/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.workbench;

import com.huawei.it.ex.one.application.integration.auth.AuthHeaderRequest;
import com.huawei.it.ex.one.application.integration.workbench.TaskOwnerNameProvider;
import com.huawei.it.ex.one.application.service.auth.AuthHeaderProviderRegistry;
import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;
import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.databind.JsonNode;

import reactor.core.publisher.Mono;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 任务查询结束后按负责人全局 ID 查询姓名，鉴权使用当前查询人的意图服务凭据。 */
public class DefaultTaskOwnerNameProvider implements TaskOwnerNameProvider {
    private static final AppLogger LOG = AppLoggerFactory.getLogger(DefaultTaskOwnerNameProvider.class);
    private static final TaskOwnerNameProvider ORIGINAL = (id, original) -> original;

    private final WebClient client;
    private final AuthHeaderProviderRegistry authHeaders;
    private final URI endpoint;
    private final Duration timeout;
    private final RedisTaskOwnerNameCache cache;

    public DefaultTaskOwnerNameProvider(WebClient.Builder builder, AuthHeaderProviderRegistry authHeaders,
                                        String url, Duration timeout) {
        this(builder, authHeaders, url, timeout, null);
    }

    public DefaultTaskOwnerNameProvider(WebClient.Builder builder, AuthHeaderProviderRegistry authHeaders,
                                        String url, Duration timeout, RedisTaskOwnerNameCache cache) {
        this.endpoint = URI.create(url);
        if (!("https".equalsIgnoreCase(endpoint.getScheme()) || "http".equalsIgnoreCase(endpoint.getScheme()))
                || endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getFragment() != null) {
            throw new IllegalArgumentException("Invalid financeex.workbench.owner-name-url");
        }
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("financeex.workbench.owner-name-timeout-ms must be positive");
        }
        this.timeout = timeout;
        this.authHeaders = authHeaders;
        this.cache = cache;
        this.client = builder.clone().defaultCookies(Map::clear)
                .defaultHeaders(headers -> headers.remove(HttpHeaders.COOKIE)).build();
    }

    @Override
    public String resolveName(String ownerId, String originalName) {
        if (ownerId == null || ownerId.isBlank()) return originalName;
        return forQuery(null, Set.of(ownerId)).resolveName(ownerId, originalName);
    }

    @Override
    public TaskOwnerNameProvider forQuery(UserContext viewer, Set<String> ownerIds) {
        // 任务列表每页最多 200 条，按首次出现的顺序合并成一次查询。
        var ids = ownerIds.stream().filter(id -> id != null && !id.isBlank() && !id.contains(","))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (ids.isEmpty()) return ORIGINAL;
        String tenant = viewer == null ? null : viewer.tenantId();
        var names = new HashMap<String, String>();
        if (cache != null) names.putAll(cache.getAll(tenant, ids));
        var missing = new LinkedHashSet<>(ids);
        missing.removeAll(names.keySet());
        if (missing.isEmpty()) return names::getOrDefault;
        try {
            String token = authorization(viewer);
            if (token == null || token.isBlank()) {
                LOG.warn("Task owner lookup skipped because Authorization is unavailable");
                return names::getOrDefault;
            }
            var fresh = lookup(missing, token);
            names.putAll(fresh);
            if (cache != null && !fresh.isEmpty()) cache.putAll(tenant, fresh);
        } catch (RuntimeException failure) {
            LOG.warn("Task owner lookup unavailable. type={}", failure.getClass().getSimpleName());
        }
        return names::getOrDefault;
    }

    private String authorization(UserContext viewer) {
        var request = new AuthHeaderRequest(viewer == null ? null : viewer.tenantId(),
                viewer == null ? null : viewer.ownerUserId(), "intent-service", "task-owner-name",
                endpoint.getScheme() + "://" + endpoint.getRawAuthority(), endpoint.getRawPath(), null);
        return authHeaders.headers(request).entrySet().stream()
                .filter(header -> HttpHeaders.AUTHORIZATION.equalsIgnoreCase(header.getKey()))
                .map(Map.Entry::getValue).findFirst().orElse(null);
    }

    private Map<String, String> lookup(Set<String> ids, String token) {
        JsonNode body = client.post().uri(endpoint).contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                .headers(headers -> headers.set(HttpHeaders.AUTHORIZATION, token))
                .bodyValue(Map.of("lang", "zh_CN", "pageSize", "200", "globalUserId", String.join(",", ids)))
                .exchangeToMono(response -> response.statusCode().is2xxSuccessful()
                        ? response.bodyToMono(JsonNode.class) : response.createException().flatMap(Mono::error))
                .block(timeout);
        if (body == null || body.path("code").asInt() != 200 || !body.path("data").isArray()) {
            return Map.of();
        }
        var names = new HashMap<String, String>();
        var seen = new HashSet<String>();
        for (var person : body.path("data")) {
            JsonNode globalId = person.path("global_user_id");
            if (!globalId.isIntegralNumber() && !globalId.isTextual()) continue;
            String id = globalId.asText();
            if (!ids.contains(id)) continue;
            if (!seen.add(id)) {
                // 同一 ID 的多条人员记录无法唯一确认，保留任务各自的原名。
                names.remove(id);
                continue;
            }
            String name = displayName(person);
            if (name != null) names.put(id, name);
        }
        return names;
    }

    private static String displayName(JsonNode person) {
        String name = person.path("full_name").textValue();
        String number = person.path("employee_number").textValue();
        if (name == null || name.isBlank() || number == null || number.isBlank()) return null;
        return name.strip() + "  " + number.strip();
    }
}
