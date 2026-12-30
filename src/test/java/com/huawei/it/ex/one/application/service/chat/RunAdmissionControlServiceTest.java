/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.huawei.it.ex.one.application.config.RunAdmissionProperties;
import com.huawei.it.ex.one.domain.auth.UserContext;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;

class RunAdmissionControlServiceTest {
    private final UserContext target = enterpriseUser("tenant1", "raw", 1001L);
    private final UserContext other = enterpriseUser("tenant1", "raw", 1002L);
    private final UserContext anotherTenant = enterpriseUser("tenant2", "raw", 1001L);

    @Test
    void defaultWindowsAreIndependentInBothDirections() {
        var clock = new MutableClock(Instant.EPOCH);
        var service = new RunAdmissionControlService(new RunAdmissionProperties(), clock);
        for (int i = 0; i < 10; i++) {
            service.acquireProactive(target).close();
        }
        assertThatThrownBy(() -> service.acquireProactive(enterpriseUser("tenant1", "alias", 1001L)))
                .hasMessageStartingWith("RUN_RATE_LIMITED");
        for (int i = 0; i < 60; i++) {
            service.acquire(target).close();
            service.acquire(other).close();
        }
        assertThatThrownBy(() -> service.acquire(target)).hasMessageStartingWith("RUN_RATE_LIMITED");
        assertThatThrownBy(() -> service.acquire(other)).hasMessageStartingWith("RUN_RATE_LIMITED");
        service.acquireProactive(other).close();
        service.acquireProactive(anotherTenant).close();

        clock.advance(Duration.ofSeconds(61));
        service.cleanupExpiredUserWindows();
        service.acquireProactive(target).close();
        service.acquire(target).close();
    }

    @Test
    void allTenantsShareEightProactiveSlotsButOrdinaryRunsDoNotUseThem() {
        var properties = new RunAdmissionProperties();
        properties.setProactiveMaxRunsPerUserPerMinute(1);
        var service = new RunAdmissionControlService(properties);
        var permits = java.util.stream.LongStream.range(0, 8)
                .mapToObj(i -> service.acquireProactive(enterpriseUser("tenant" + i, "raw", 2000L + i)))
                .toList();
        try {
            assertThatThrownBy(() -> service.acquireProactive(target))
                    .hasMessageStartingWith("PROACTIVE_RUN_CONCURRENCY_EXCEEDED");
            service.acquire(target).close();
        } finally {
            permits.forEach(RunAdmissionControlService.Permit::close);
        }
        // 拒绝不扣目标用户的频率额度。
        service.acquireProactive(target).close();
    }

    @Test
    void eitherKindOfRejectionReturnsEveryAcquiredSlot() {
        var properties = new RunAdmissionProperties();
        properties.setProactiveMaxRunsPerUserPerMinute(1);
        properties.setProactiveMaxConcurrent(1);
        properties.setMaxConcurrentRunsPerTenant(1);
        var service = new RunAdmissionControlService(properties);
        try (var ordinary = service.acquire(other)) {
            assertThatThrownBy(() -> service.acquireProactive(target))
                    .hasMessageStartingWith("TENANT_RUN_CONCURRENCY_EXCEEDED");
            service.acquireProactive(anotherTenant).close();
        }
        try (var proactive = service.acquireProactive(target)) {
            assertThatThrownBy(() -> service.acquire(other)).hasMessageStartingWith("TENANT_RUN_CONCURRENCY_EXCEEDED");
            assertThatThrownBy(() -> service.acquireProactive(anotherTenant))
                    .hasMessageStartingWith("PROACTIVE_RUN_CONCURRENCY_EXCEEDED");
        }
        assertThatThrownBy(() -> service.acquireProactive(target)).hasMessageStartingWith("RUN_RATE_LIMITED");
        service.acquireProactive(other).close();
    }

    @Test
    void disabledAdmissionBypassesBothProactiveLimitsAndTenantCap() {
        var properties = new RunAdmissionProperties();
        properties.setEnabled(false);
        var service = new RunAdmissionControlService(properties);
        for (int i = 0; i < 201; i++) {
            assertThat(service.acquireProactive(target)).isSameAs(RunAdmissionControlService.Permit.NOOP);
            assertThat(service.acquire(target)).isSameAs(RunAdmissionControlService.Permit.NOOP);
        }
    }

    @Test
    void rateWindowIsCleanedAfterItExpires() {
        RunAdmissionProperties properties = new RunAdmissionProperties();
        properties.setMaxRunsPerUserPerMinute(1);
        MutableClock clock = new MutableClock(Instant.parse("2026-05-20T00:00:00Z"));
        RunAdmissionControlService service = new RunAdmissionControlService(properties, clock);
        UserContext user = new UserContext("tenant1", "user1", "User One");

        service.acquire(user).close();
        assertThatThrownBy(() -> service.acquire(user))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RUN_RATE_LIMITED");

        clock.advance(Duration.ofMinutes(2));
        service.cleanupExpiredUserWindows();

        service.acquire(user).close();
    }

    @Test
    void rateLimitUsesGlobalUserIdAsOwnerWhenPresent() {
        RunAdmissionProperties properties = new RunAdmissionProperties();
        properties.setMaxRunsPerUserPerMinute(1);
        RunAdmissionControlService service = new RunAdmissionControlService(
                properties, new MutableClock(Instant.parse("2026-05-20T00:00:00Z")));
        UserContext first = enterpriseUser("tenant1", "same-raw-user", 1001L);
        UserContext second = enterpriseUser("tenant1", "same-raw-user", 1002L);

        service.acquire(first).close();

        service.acquire(second).close();
    }

    private UserContext enterpriseUser(String tenantId, String userId, Long globalUserId) {
        return new UserContext(tenantId, userId, "User One", "account-" + userId,
                "001", "用户一", "INTERNAL", "uuid-" + userId,
                "user-one", "User One", "用户一", globalUserId);
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
