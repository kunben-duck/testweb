/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import com.huawei.it.ex.one.application.integration.auth.AuthHeaderRequest;
import com.huawei.it.ex.one.application.service.auth.AuthHeaderProviderRegistry;

import reactor.core.publisher.Mono;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.URI;
import java.time.Duration;
import java.util.Map;

/** Backend-to-backend exchange. No configured trusted broker or service authentication means no dispatch. */
@Component
@ConditionalOnProperty(prefix = "financeex.workbench", name = {"enabled", "calendar.enabled"}, havingValue = "true")
public class WorkbenchCalendarHttpDelegation implements WorkbenchCalendarDelegationPort {
    private final String endpoint;
    private final AuthHeaderProviderRegistry serviceAuth;
    private final WebClient client;

    @Autowired
    public WorkbenchCalendarHttpDelegation(
            @Value("${financeex.workbench.calendar.delegation-exchange-url:}") String endpoint,
            AuthHeaderProviderRegistry serviceAuth) {
        this(endpoint, serviceAuth, WebClient.builder()
                .codecs(c -> c.defaultCodecs().maxInMemorySize(32768)).build());
    }

    WorkbenchCalendarHttpDelegation(String endpoint, AuthHeaderProviderRegistry serviceAuth, WebClient client) {
        this.endpoint = endpoint;
        this.serviceAuth = serviceAuth;
        this.client = client;
    }

    @Override
    public Grant exchange(WorkbenchCalendarChatPort.Claim c) {
        if (endpoint == null || endpoint.isBlank()) return null;
        try {
            URI uri = URI.create(endpoint);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getFragment() != null || uri.getQuery() != null) return null;
            var headers = serviceAuth.headers(new AuthHeaderRequest(c.tenantId(), null, "calendar-delegation",
                    "exchange", endpoint, uri.getPath(), null));
            if (headers == null || headers.isEmpty() || headers.keySet().stream().anyMatch(HttpHeaders.COOKIE::equalsIgnoreCase)) {
                return null;
            }
            var body = Map.of("delegationRef", c.delegationRef(), "tenantId", c.tenantId(), "appId", c.appId(),
                    "arrangerUserId", c.arrangerUserId(), "skillId", c.dispatchSkillId(), "purpose", PURPOSE,
                    "activityId", c.activityId(), "triggerId", c.triggerId());
            return client.post().uri(uri).headers(h -> headers.forEach(h::set)).contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON).bodyValue(body)
                    .exchangeToMono(r -> r.statusCode().value() == 200 ? r.bodyToMono(Grant.class)
                            : r.releaseBody().then(Mono.empty()))
                    .filter(grant -> grant.permits(c)).block(Duration.ofSeconds(5));
        } catch (RuntimeException unavailable) {
            // HTTP and codec exceptions may contain a credential or broker response. Fail closed without logging it.
            return null;
        }
    }
}
