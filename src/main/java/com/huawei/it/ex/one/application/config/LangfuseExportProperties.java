/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.util.Set;

@ConfigurationProperties("financeex.observability.langfuse")
public class LangfuseExportProperties {
    private URI baseUrl;
    private String serviceName;
    private String projectId;
    private String secretKey;

    public URI getBaseUrl() { return baseUrl; }
    public void setBaseUrl(URI value) { baseUrl = value; }
    public String getServiceName() {
        return serviceName == null || serviceName.isBlank() ? "FinanceEXChatService" : serviceName.strip();
    }
    public void setServiceName(String value) { serviceName = value; }
    public String getProjectId() { return projectId; }
    public void setProjectId(String value) { projectId = value; }
    public String getSecretKey() { return secretKey; }
    public void setSecretKey(String value) { secretKey = value; }

    public URI tracesEndpoint() {
        if (baseUrl == null || baseUrl.getHost() == null || baseUrl.getUserInfo() != null
                || baseUrl.getQuery() != null || baseUrl.getFragment() != null) {
            throw new IllegalArgumentException("A valid Langfuse base URL is required");
        }
        boolean local = Set.of("localhost", "127.0.0.1", "[::1]").contains(baseUrl.getHost());
        if (!"https".equals(baseUrl.getScheme()) && !(local && "http".equals(baseUrl.getScheme()))) {
            throw new IllegalArgumentException("Langfuse credentials require HTTPS outside loopback");
        }
        if (!headerValue(projectId) || !headerValue(secretKey)) {
            throw new IllegalArgumentException("Langfuse project ID and secret key are required");
        }
        String base = baseUrl.toASCIIString();
        return URI.create(base + (base.endsWith("/") ? "" : "/") + "api/public/otel/v1/traces");
    }

    private static boolean headerValue(String value) {
        return value != null && !value.isEmpty() && value.chars().allMatch(c -> c >= '!' && c <= '~');
    }
}
