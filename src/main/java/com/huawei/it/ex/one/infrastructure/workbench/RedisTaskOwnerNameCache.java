/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.workbench;

import com.huawei.it.ex.one.common.logging.AppLogger;
import com.huawei.it.ex.one.common.logging.AppLoggerFactory;
import com.huawei.it.ex.one.infrastructure.redis.FinanceExRedisKeyBuilder;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 按租户和负责人缓存人员服务的展示姓名。Redis 故障不影响任务查询。 */
@Component
@ConditionalOnProperty(prefix = "financeex.workbench", name = "enabled", havingValue = "true")
public class RedisTaskOwnerNameCache {
    private static final AppLogger LOG = AppLoggerFactory.getLogger(RedisTaskOwnerNameCache.class);
    private final StringRedisTemplate redis;
    private final FinanceExRedisKeyBuilder keys;
    private final long ttlMillis;

    public RedisTaskOwnerNameCache(StringRedisTemplate redis, FinanceExRedisKeyBuilder keys,
            @Value("${financeex.workbench.owner-name-cache-ttl:3d}") String ttl) {
        this.redis = redis;
        this.keys = keys;
        this.ttlMillis = DurationStyle.detectAndParse(ttl.trim()).toMillis();
        if (ttlMillis < 1) {
            throw new IllegalArgumentException("financeex.workbench.owner-name-cache-ttl must be positive");
        }
    }

    Map<String, String> getAll(String tenant, Set<String> ownerIds) {
        if (tenant == null || tenant.isBlank() || ownerIds.isEmpty()) return Map.of();
        try {
            var ids = List.copyOf(ownerIds);
            var names = redis.opsForValue().multiGet(ids.stream().map(id -> keys.taskOwnerName(tenant, id)).toList());
            if (names == null || names.size() != ids.size()) return Map.of();
            var hits = new HashMap<String, String>();
            for (int i = 0; i < ids.size(); i++) {
                String name = names.get(i);
                if (name != null && !name.isBlank()) hits.put(ids.get(i), name);
            }
            return hits;
        } catch (RuntimeException failure) {
            LOG.warn("Task owner name cache read failed. type={}", failure.getClass().getSimpleName());
            return Map.of();
        }
    }

    void putAll(String tenant, Map<String, String> names) {
        if (tenant == null || tenant.isBlank() || names.isEmpty()) return;
        try {
            // 每个键在同一条命令中写入值和过期时间，整批通过流水线发送。
            redis.executePipelined((RedisCallback<Object>) connection -> {
                var commands = connection.stringCommands();
                names.forEach((id, name) -> commands.pSetEx(
                        keys.taskOwnerName(tenant, id).getBytes(StandardCharsets.UTF_8),
                        ttlMillis, name.getBytes(StandardCharsets.UTF_8)));
                return null;
            });
        } catch (RuntimeException failure) {
            LOG.warn("Task owner name cache write failed. type={}", failure.getClass().getSimpleName());
        }
    }
}
