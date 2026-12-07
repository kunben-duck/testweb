/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.regex.Pattern;

@Component
@ConfigurationProperties("financeex.workbench")
public class WorkbenchProperties {
    private static final Pattern TENANT_ID = Pattern.compile("[A-Za-z0-9_.-]{1,128}");
    private boolean enabled;
    private String defaultTenantId = "1111";
    private String signingKey;
    private Map<String, Map<String, String>> agentSkillMappings = Map.of();
    private int maxBatchBytes = 5 * 1024 * 1024;
    private int maxFrames = 128;
    private long maxOperationBytes = 16L * 1024 * 1024;
    public long getMaxOperationBytes() { return maxOperationBytes; }
    public void setMaxOperationBytes(long bytes) {
        if (bytes < 1 || bytes > 256L * 1024 * 1024) throw new IllegalArgumentException("invalid max-operation-bytes");
        maxOperationBytes = bytes;
    }
    private Duration replayRetention = Duration.ofHours(24);

    public String getDefaultTenantId() { return defaultTenantId; }
    public void setDefaultTenantId(String tenantId) {
        if (tenantId == null || !TENANT_ID.matcher(tenantId).matches()) {
            throw new IllegalArgumentException("Invalid financeex.workbench.default-tenant-id");
        }
        this.defaultTenantId = tenantId;
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getSigningKey() { return signingKey; }
    public void setSigningKey(String signingKey) { this.signingKey = signingKey; }
    public Map<String, Map<String, String>> getAgentSkillMappings() { return agentSkillMappings; }
    public void setAgentSkillMappings(Map<String, Map<String, String>> mappings) { this.agentSkillMappings = mappings; }
    public int getMaxBatchBytes() { return maxBatchBytes; }
    public void setMaxBatchBytes(int value) {
        if (value < 1 || value > 32 * 1024 * 1024) throw new IllegalArgumentException("invalid max-batch-bytes");
        maxBatchBytes = value;
    }
    public int getMaxFrames() { return maxFrames; }
    public void setMaxFrames(int value) {
        if (value < 1) throw new IllegalArgumentException("max-frames must be positive");
        maxFrames = value;
    }
    public Duration getReplayRetention() { return replayRetention; }
    public void setReplayRetention(Duration value) {
        if (value == null || value.isNegative() || value.isZero()) throw new IllegalArgumentException("replay-retention");
        replayRetention = value;
    }
}
