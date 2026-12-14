/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;

@Component
@ConfigurationProperties("financeex.workbench.calendar")
public class WorkbenchCalendarProperties {
    private boolean enabled;
    private Map<String, String> appByTenant = Map.of();
    private int batchSize = 32;
    private int maxClaimAttempts = 3;
    private Duration scanInterval = Duration.ofSeconds(5);
    private Duration leaseDuration = Duration.ofMinutes(1);
    private Duration firstSendGrace = Duration.ofMinutes(15);
    private Duration resultTimeout = Duration.ofMinutes(5);

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean value) { enabled = value; }
    public Map<String, String> getAppByTenant() { return appByTenant; }
    public void setAppByTenant(Map<String, String> value) { appByTenant = Map.copyOf(value); }
    public int getBatchSize() { return batchSize; }
    public void setBatchSize(int value) {
        if (value < 1 || value > 200) throw new IllegalArgumentException("calendar.batch-size must be 1..200");
        batchSize = value;
    }
    public int getMaxClaimAttempts() { return maxClaimAttempts; }
    public void setMaxClaimAttempts(int value) {
        if (value < 1 || value > 10) throw new IllegalArgumentException("calendar.max-claim-attempts must be 1..10");
        maxClaimAttempts = value;
    }
    public Duration getScanInterval() { return scanInterval; }
    public void setScanInterval(Duration value) { scanInterval = positive(value); }
    public Duration getLeaseDuration() { return leaseDuration; }
    public void setLeaseDuration(Duration value) { leaseDuration = positive(value); }
    public Duration getFirstSendGrace() { return firstSendGrace; }
    public void setFirstSendGrace(Duration value) { firstSendGrace = positive(value); }
    public Duration getResultTimeout() { return resultTimeout; }
    public void setResultTimeout(Duration value) { resultTimeout = positive(value); }

    private static Duration positive(Duration value) {
        if (value == null || value.compareTo(Duration.ofMillis(1)) < 0 || value.compareTo(Duration.ofDays(30)) > 0) {
            throw new IllegalArgumentException("calendar duration must be between 1ms and 30d");
        }
        return value;
    }
}
