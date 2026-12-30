/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.huawei.it.ex.one.application.config.ChatRunOperationalProperties;
import com.huawei.it.ex.one.application.config.RunAdmissionProperties;
import com.huawei.it.ex.one.common.trace.TraceContext;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.domain.chat.ChatCommand;
import com.huawei.it.ex.one.domain.chat.ChatEvent;
import com.huawei.it.ex.one.domain.chat.RunAsyncRunningEvent;
import com.huawei.it.ex.one.domain.chat.RunStartedEvent;

import reactor.core.publisher.Flux;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

class ProactiveRunAdmissionTest {
    private final UserContext user = new UserContext("t", "101", "user");
    private final ChatCommand command = new ChatCommand("cmd", null, null, null, null, "web", "query",
            List.of(), Map.of());
    private final LocalChatRunExecutionRegistry registry = new LocalChatRunExecutionRegistry();
    private final ChatRunOperationalProperties settings = new ChatRunOperationalProperties();
    private final FirstEventTimeoutCompensator compensator = mock(FirstEventTimeoutCompensator.class);
    private final RunAdmissionProperties limits = new RunAdmissionProperties();
    private final AtomicInteger ids = new AtomicInteger();

    private ChatRunStartCoordinator coordinator(RunAdmissionControlService admission) {
        return new ChatRunStartCoordinator((type, context) -> type + ids.incrementAndGet(), admission,
                registry, settings, compensator);
    }

    @Test
    void acceptedProactiveRunHoldsSlotUntilCancellationAndDoesNotChargeUserContinuation() {
        limits.setProactiveMaxConcurrent(1);
        limits.setMaxRunsPerUserPerMinute(2);
        var admission = new RunAdmissionControlService(limits);
        var starts = coordinator(admission);
        var accepted = starts.startProactive(user, TraceContext.empty(), command, attempt ->
                Flux.<ChatEvent>just(RunStartedEvent.of(attempt.runId(), "s")).concatWith(Flux.never()))
                .block(Duration.ofSeconds(3));
        try {
            assertThatThrownBy(() -> admission.acquireProactive(user))
                    .hasMessageStartingWith("PROACTIVE_RUN_CONCURRENCY_EXCEEDED");
            assertThat(starts.startStandard(user, TraceContext.empty(), command,
                    attempt -> Flux.just(RunStartedEvent.of(attempt.runId(), "s2")))
                    .block(Duration.ofSeconds(3))).isNotNull();
            assertThat(starts.startInteraction(user, TraceContext.empty(), "i",
                    (id, attempt) -> Flux.just(RunStartedEvent.of(id, "s3")))
                    .block(Duration.ofSeconds(3))).isNotNull();
            assertThatThrownBy(() -> admission.acquire(user)).hasMessageStartingWith("RUN_RATE_LIMITED");
        } finally {
            assertThat(registry.cancel(accepted.runId())).isTrue();
        }
        assertSingleSlotAvailable(admission);
    }

    @Test
    void asyncHandoffAndStartupFailureReleaseBothPermits() {
        limits.setProactiveMaxConcurrent(1);
        limits.setMaxConcurrentRunsPerTenant(1);
        var admission = new RunAdmissionControlService(limits);
        var starts = coordinator(admission);
        assertThat(starts.startProactive(user, TraceContext.empty(), command, attempt -> Flux.just(
                RunStartedEvent.of(attempt.runId(), "s"), RunAsyncRunningEvent.of(attempt.runId(), "s", null)))
                .block(Duration.ofSeconds(3))).isNotNull();
        assertSingleSlotAvailable(admission);
        assertThatThrownBy(() -> starts.startProactive(user, TraceContext.empty(), command,
                attempt -> Flux.error(new IllegalStateException("startup failure"))).block(Duration.ofSeconds(3)))
                .hasMessage("startup failure");
        assertSingleSlotAvailable(admission);
    }

    @Test
    void firstEventTimeoutAndStreamCancellationCannotReleaseTwoSlots() {
        limits.setProactiveMaxConcurrent(1);
        limits.setMaxConcurrentRunsPerTenant(1);
        settings.setFirstEventTimeout(Duration.ofMillis(100));
        var admission = new RunAdmissionControlService(limits);
        var starts = coordinator(admission);
        assertThatThrownBy(() -> starts.startProactive(user, TraceContext.empty(), command, attempt -> Flux.never())
                .block(Duration.ofSeconds(3))).hasMessageStartingWith("RUN_FIRST_EVENT_TIMEOUT");
        verify(compensator).schedule(any());
        assertSingleSlotAvailable(admission);
    }

    private void assertSingleSlotAvailable(RunAdmissionControlService admission) {
        await().atMost(Duration.ofSeconds(2)).ignoreException(IllegalStateException.class).untilAsserted(() -> {
            try (var held = admission.acquireProactive(user)) {
                assertThatThrownBy(() -> admission.acquireProactive(user))
                        .hasMessageStartingWith("PROACTIVE_RUN_CONCURRENCY_EXCEEDED");
                if (limits.getMaxConcurrentRunsPerTenant() == 1) {
                    assertThatThrownBy(() -> admission.acquire(user))
                            .hasMessageStartingWith("TENANT_RUN_CONCURRENCY_EXCEEDED");
                }
            }
        });
    }
}
