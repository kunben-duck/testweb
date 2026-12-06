/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.domainagentconfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.huawei.it.ex.one.application.integration.domainagentconfig.DomainAgentSkillConfiguration;
import com.huawei.it.ex.one.application.service.domainagentconfig.DomainAgentSkillConfigurationService;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.infrastructure.redis.FinanceExRedisKeyBuilder;

import com.fasterxml.jackson.databind.ObjectMapper;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

class RedisDomainAgentSkillConfigurationCacheTest {
    private static final String KEY =
            "fin_ex:test:domain_agent_skill_config:v1:tenant-1:skill-1";

    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void writesAndReadsTheCompleteConfiguration(int limit) {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        DomainAgentSkillConfiguration configuration = new DomainAgentSkillConfiguration(
                "skill-1", "技能一", Boolean.FALSE, ".xlsx;.pdf", limit);
        RedisDomainAgentSkillConfigurationCache cache = cache(redis);

        cache.put("tenant-1", "skill-1", configuration, Duration.ofMinutes(10));
        when(values.get(KEY)).thenReturn(
                "{\"skillId\":\"skill-1\",\"skillName\":\"技能一\","
                        + "\"saveSession\":false,\"attachmentType\":\".xlsx;.pdf\",\"allowedUploadCount\":" + limit + "}");

        verify(values).set(KEY,
                "{\"skillId\":\"skill-1\",\"skillName\":\"技能一\","
                        + "\"saveSession\":false,\"attachmentType\":\".xlsx;.pdf\",\"allowedUploadCount\":" + limit + "}",
                Duration.ofMinutes(10));
        assertThat(cache.get("tenant-1", "skill-1")).contains(configuration);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"allowedUploadCount\":null"})
    void oldOrNullCountCacheRetainsExistingConfiguration(String countField) {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(KEY)).thenReturn("{\"skillId\":\"skill-1\",\"skillName\":\"技能一\","
                + "\"saveSession\":false,\"attachmentType\":\".pdf\"" + countField + "}");

        assertThat(cache(redis).get("tenant-1", "skill-1"))
                .contains(new DomainAgentSkillConfiguration("skill-1", "技能一", false, ".pdf"));
    }

    @Test
    void removesInvalidOrMismatchedCachedConfiguration() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(KEY)).thenReturn("{\"skillId\":\"skill-2\"}");
        RedisDomainAgentSkillConfigurationCache cache = cache(redis);

        assertThat(cache.get("tenant-1", "skill-1")).isEmpty();
        verify(redis).delete(KEY);
    }

    @Test
    void evictionOnlyDeletesTheExistingReadWriteKeyAndRequiresAReply() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.delete(KEY)).thenReturn(true, false, null);
        var cache = cache(redis);
        cache.invalidate("tenant-1", "skill-1");
        cache.invalidate("tenant-1", "skill-1");
        assertThatThrownBy(() -> cache.invalidate("tenant-1", "skill-1"))
                .isInstanceOf(IllegalStateException.class);
        verify(redis, times(3)).delete(KEY);
        verifyNoMoreInteractions(redis);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FINEX_TEST_SKILL_CACHE_REDIS_PORT", matches = "[0-9]+")
    void evictionAndNaturalExpiryReloadThroughTheUnchangedReadPath() {
        int port = Integer.parseInt(System.getenv("FINEX_TEST_SKILL_CACHE_REDIS_PORT"));
        var connection = new LettuceConnectionFactory("127.0.0.1", port);
        connection.afterPropertiesSet();
        try {
            var redis = new StringRedisTemplate(connection);
            var config = new DomainAgentSkillConfigurationProperties();
            var cache = new RedisDomainAgentSkillConfigurationCache(redis, new ObjectMapper(),
                    FinanceExRedisKeyBuilder.ofEnv("eviction-test"), config);
            String skill = UUID.randomUUID().toString();
            var missing = DomainAgentSkillConfiguration.unconfigured(skill);
            var enabled = new DomainAgentSkillConfiguration(skill, true);
            var calls = new AtomicInteger();
            var reads = new DomainAgentSkillConfigurationService(
                    query -> Mono.just(calls.incrementAndGet() <= 2 ? missing : enabled),
                    cache, config, Schedulers.immediate());
            var tenantA = new UserContext("a", "u", "User");
            var tenantB = new UserContext("b", "u", "User");
            assertThat(reads.resolve(tenantA, skill, null).block()).isEqualTo(missing);
            assertThat(reads.resolve(tenantB, skill, null).block()).isEqualTo(missing);
            cache.invalidate("a", skill);
            cache.invalidate("a", skill);
            assertThat(reads.resolve(tenantB, skill, null).block()).isEqualTo(missing);
            assertThat(calls).hasValue(2);
            config.setCacheTtl(Duration.ofSeconds(1));
            assertThat(reads.resolve(tenantA, skill, null).block()).isEqualTo(enabled);
            assertThat(reads.resolve(tenantA, skill, null).block()).isEqualTo(enabled);
            assertThat(calls).hasValue(3);
            await().atMost(Duration.ofSeconds(5)).until(() -> cache.get("a", skill).isEmpty());
            assertThat(reads.resolve(tenantA, skill, null).block()).isEqualTo(enabled);
            assertThat(calls).hasValue(4);
        } finally {
            connection.destroy();
        }
    }

    private RedisDomainAgentSkillConfigurationCache cache(StringRedisTemplate redis) {
        return new RedisDomainAgentSkillConfigurationCache(
                redis,
                new ObjectMapper(),
                FinanceExRedisKeyBuilder.ofEnv("test"),
                new DomainAgentSkillConfigurationProperties());
    }
}
