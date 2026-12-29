/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.hook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.huawei.it.ex.one.application.config.ChatFlowHookConfiguration;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHook;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHookPublisher;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.AbstractList;
import java.util.Collections;
import java.util.List;

class HookQueueCapacityTest {
    private final ApplicationContextRunner spring = new ApplicationContextRunner()
            .withUserConfiguration(ChatFlowHookConfiguration.class);

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 4097, 20_000_000, Integer.MAX_VALUE})
    void rejectsInvalidCapacityBeforeResolvingListeners(int capacity) {
        assertThatIllegalArgumentException().isThrownBy(() -> new DefaultChatFlowHookPublisher(
                () -> { throw new AssertionError("listeners resolved too early"); },
                capacity, Duration.ofSeconds(5), getClass().getClassLoader()))
                .withMessageContaining("queue-capacity")
                .withMessageContaining(Integer.toString(capacity))
                .withMessageContaining("4096");
    }

    @ParameterizedTest
    @CsvSource({"1, 1", "4096, 4", "256, 64"})
    void allowsInclusiveLimits(int capacity, int count) {
        List<ChatFlowHook> hooks = Collections.nCopies(count, new ChatFlowHook() { });
        try (var publisher = new DefaultChatFlowHookPublisher(hooks, capacity, Duration.ofSeconds(5))) {
            assertThat((List<?>) ReflectionTestUtils.getField(publisher, "workers")).hasSize(count);
        }
    }

    @ParameterizedTest
    @CsvSource({"256, 65, 16640", "4096, 5, 20480", "4096, 524288, 2147483648"})
    void rejectsTotalBeforeConstructingAnyWorker(int capacity, int count, long total) {
        // 只提供数量，避免溢出用例真的分配大量监听器或队列。
        List<ChatFlowHook> hooks = new AbstractList<>() {
            @Override public int size() { return count; }
            @Override public ChatFlowHook get(int index) {
                throw new AssertionError("listener accessed before checking total capacity");
            }
        };
        try (var publisher = new DefaultChatFlowHookPublisher(() -> hooks, capacity,
                Duration.ofSeconds(5), getClass().getClassLoader())) {
            assertThatIllegalArgumentException().isThrownBy(publisher::afterSingletonsInstantiated)
                    .withMessageContaining("queue-capacity=" + capacity)
                    .withMessageContaining(count + " listeners")
                    .withMessageContaining(Long.toString(total))
                    .withMessageContaining("16384");
            assertThat(ReflectionTestUtils.getField(publisher, "workers")).isEqualTo(List.of());
            assertThat(ReflectionTestUtils.getField(publisher, "reporter")).isNull();
        }
    }

    @Test
    void disabledIgnoresOversizedCapacityWhileEnabledFailsEvenWithoutListeners() {
        var oversized = spring.withPropertyValues("financeex.chat-flow-hook.queue-capacity=20000000");
        oversized.run(context ->
                assertThat(context.getBean(ChatFlowHookPublisher.class)).isSameAs(ChatFlowHookPublisher.NOOP));
        oversized.withPropertyValues("financeex.chat-flow-hook.enabled=true").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .hasStackTraceContaining("20000000");
        });
    }

    @Test
    void springRejectsCumulativeCapacityAtStartup() {
        var enabled = spring.withPropertyValues("financeex.chat-flow-hook.enabled=true",
                "financeex.chat-flow-hook.queue-capacity=4096");
        for (int i = 0; i < 5; i++) {
            enabled = enabled.withBean("hook" + i, ChatFlowHook.class, () -> new ChatFlowHook() { });
        }
        enabled.run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("5 listeners")
                    .hasStackTraceContaining("20480");
        });
    }
}
