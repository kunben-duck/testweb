/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.config;

import jakarta.validation.constraints.AssertTrue;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/** 最近使用技能的独立排队和写入期限。 */
@Validated
@ConfigurationProperties(prefix = "financeex.skill-usage")
public class SkillUsageProperties {
    private Duration queueWaitTimeout = Duration.ofSeconds(5);
    private Duration transactionTimeout = Duration.ofSeconds(2);

    public Duration getQueueWaitTimeout() {
        return queueWaitTimeout;
    }

    public void setQueueWaitTimeout(Duration queueWaitTimeout) {
        this.queueWaitTimeout = queueWaitTimeout;
    }

    public Duration getTransactionTimeout() {
        return transactionTimeout;
    }

    public void setTransactionTimeout(Duration transactionTimeout) {
        this.transactionTimeout = transactionTimeout;
    }

    @AssertTrue(message = "financeex.skill-usage.queue-wait-timeout must be positive and representable in nanoseconds")
    public boolean isQueueWaitTimeoutValid() {
        return queueWaitTimeout != null && queueWaitTimeout.isPositive()
                && queueWaitTimeout.compareTo(Duration.ofNanos(Long.MAX_VALUE)) <= 0;
    }

    @AssertTrue(message = "financeex.skill-usage.transaction-timeout must be positive and fit in integer seconds")
    public boolean isTransactionTimeoutValid() {
        return transactionTimeout != null && transactionTimeout.isPositive()
                && transactionTimeout.compareTo(Duration.ofSeconds(Integer.MAX_VALUE)) <= 0;
    }
}
