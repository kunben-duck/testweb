/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.infrastructure.redis.FinanceExRedisKeyBuilder;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisStringCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

class RedisTaskOwnerNameCacheTest {
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final FinanceExRedisKeyBuilder keys = FinanceExRedisKeyBuilder.ofEnv("dev");
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withPropertyValues("financeex.workbench.enabled=true")
            .withBean(StringRedisTemplate.class, () -> redis)
            .withBean(FinanceExRedisKeyBuilder.class, () -> keys)
            .withUserConfiguration(RedisTaskOwnerNameCache.class);

    @Test
    void readsOnceWithoutRefreshingTtlAndKeepsMissingPositions() {
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var ids = new LinkedHashSet<>(List.of("103", "102", "101"));
        var expected = ids.stream().map(id -> keys.taskOwnerName("tenant", id)).toList();
        when(values.multiGet(expected)).thenReturn(Arrays.asList("张三  00591213", null, "李四  30077553"));
        var cache = new RedisTaskOwnerNameCache(redis, keys, "3d");
        assertThat(cache.getAll("tenant", ids))
                .containsExactlyInAnyOrderEntriesOf(Map.of("103", "张三  00591213", "101", "李四  30077553"));
        verify(redis).opsForValue();
        verify(values).multiGet(expected);
        verifyNoMoreInteractions(redis, values);
    }

    @Test
    void defaultsToThreeDaysOnEachPipelinedWrite() {
        runner.run(ctx -> verifyExpiry(ctx.getBean(RedisTaskOwnerNameCache.class), Duration.ofDays(3)));
    }

    @Test
    void supportsConfiguredTtl() {
        runner.withPropertyValues("financeex.workbench.owner-name-cache-ttl=6h")
                .run(ctx -> verifyExpiry(ctx.getBean(RedisTaskOwnerNameCache.class), Duration.ofHours(6)));
    }

    private void verifyExpiry(RedisTaskOwnerNameCache cache, Duration ttl) {
        var connection = mock(RedisConnection.class);
        var commands = mock(RedisStringCommands.class);
        when(connection.stringCommands()).thenReturn(commands);
        when(redis.executePipelined(any(RedisCallback.class))).thenAnswer(invocation -> {
            RedisCallback<?> pipeline = invocation.getArgument(0);
            pipeline.doInRedis(connection);
            return List.of();
        });
        var names = Map.of("101", "张三  00591213", "102", "李四  30077553");
        cache.putAll("tenant", names);
        verify(redis).executePipelined(any(RedisCallback.class));
        names.forEach((id, name) -> verify(commands).pSetEx(
                keys.taskOwnerName("tenant", id).getBytes(StandardCharsets.UTF_8),
                ttl.toMillis(), name.getBytes(StandardCharsets.UTF_8)));
        verifyNoMoreInteractions(commands);
    }

    @Test
    void isolatesTenantsAndEnvironmentsAndSkipsUnscopedAccess() {
        String key = keys.taskOwnerName("tenant", "101");
        assertThat(key).isNotEqualTo(keys.taskOwnerName("other", "101"))
                .isNotEqualTo(keys.taskOwnerName("tenant", "102"))
                .isNotEqualTo(FinanceExRedisKeyBuilder.ofEnv("prod").taskOwnerName("tenant", "101"));
        assertThat(keys.taskOwnerName("a:b", "c")).isNotEqualTo(keys.taskOwnerName("a", "b:c"));
        var cache = new RedisTaskOwnerNameCache(redis, keys, "3d");
        assertThat(cache.getAll(null, Set.of("101"))).isEmpty();
        cache.putAll("", Map.of("101", "张三"));
        cache.putAll("tenant", Map.of());
        verifyNoInteractions(redis);
    }

    @Test
    void redisFailuresAreBestEffort() {
        when(redis.opsForValue()).thenThrow(new IllegalStateException("read unavailable"));
        when(redis.executePipelined(any(RedisCallback.class))).thenThrow(new IllegalStateException("write unavailable"));
        var cache = new RedisTaskOwnerNameCache(redis, keys, "3d");
        assertThat(cache.getAll("tenant", Set.of("101"))).isEmpty();
        cache.putAll("tenant", Map.of("101", "张三  00591213"));
        verify(redis).executePipelined(any(RedisCallback.class));
    }
}
