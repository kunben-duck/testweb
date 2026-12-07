/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.huawei.it.ex.one.application.integration.domainagentconfig.DomainAgentSkillCacheInvalidator;
import com.huawei.it.ex.one.application.integration.identity.AuthContextProvider;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.interfaces.ApiExceptionHandler;

import reactor.core.scheduler.Schedulers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class DomainAgentSkillCacheControllerTest {
    private static final String PATH = "/v1/internal/domain-agent/skills/cache/invalidate";
    private static final String SINGLE = "{\"skillIds\":[\"skill-1\"]}";
    private final AuthContextProvider auth = mock(AuthContextProvider.class);
    private final DomainAgentSkillCacheInvalidator cache = mock(DomainAgentSkillCacheInvalidator.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(
            new DomainAgentSkillCacheController(auth, cache, Schedulers.immediate()))
            .setControllerAdvice(new ApiExceptionHandler()).build();

    @Test
    void usesOnlyTrustedTenantEvenOnRepeatedCalls() throws Exception {
        when(auth.resolve()).thenReturn(new UserContext("tenant-a", "publisher", "Publisher"));
        for (int i = 0; i < 2; i++) {
            var result = mvc.perform(batch("""
                    {"tenantId":"tenant-b","skillIds":[" skill+01 ","",null,"a:b",4,true,{},["nested"],"skill-2","skill+01"]}
                    """).param("tenantId", "tenant-b").header("X-Tenant-Id", "tenant-b")).andReturn();
            mvc.perform(asyncDispatch(result)).andExpect(status().isNoContent()).andExpect(content().string(""));
        }
        verify(cache, times(2)).invalidate("tenant-a", "skill+01");
        verify(cache, times(2)).invalidate("tenant-a", "skill-2");
        verifyNoMoreInteractions(cache);
    }

    @Test
    void requestOnlyNeedsSkillIdAndUsesTheCurrentTenantOnEachCall() throws Exception {
        when(auth.resolve()).thenReturn(new UserContext("tenant-a", "u1", "User"),
                new UserContext("tenant-b", "u2", "User"));
        for (int i = 0; i < 2; i++) {
            var result = mvc.perform(batch(SINGLE)).andReturn();
            mvc.perform(asyncDispatch(result)).andExpect(status().isNoContent());
        }
        verify(auth, times(2)).resolve();
        verify(cache).invalidate("tenant-a", "skill-1");
        verify(cache).invalidate("tenant-b", "skill-1");
        verifyNoMoreInteractions(cache);
    }

    @Test
    void rejectsMissingOrAmbiguousTenant() throws Exception {
        when(auth.resolve()).thenThrow(new SecurityException("no identity"))
                .thenReturn(new UserContext(" ", "admin", "Admin"),
                        new UserContext("a:b", "admin", "Admin"));
        mvc.perform(batch(SINGLE)).andExpect(status().isUnauthorized());
        mvc.perform(batch(SINGLE)).andExpect(status().isUnauthorized());
        mvc.perform(batch(SINGLE)).andExpect(status().isForbidden());
        verifyNoInteractions(cache);
    }

    @Test
    void stopsOnFirstUnconfirmedDeleteAndAcceptsReplayOfOriginalBatch() throws Exception {
        when(auth.resolve()).thenReturn(new UserContext("tenant-a", "admin", "Admin"));
        doThrow(new RedisConnectionFailureException("unavailable")).doNothing().when(cache).invalidate("tenant-a", "B");
        String body = "{\"skillIds\":[\"A\",\"B\",\"C\"]}";
        var result = mvc.perform(batch(body)).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isServiceUnavailable());
        var order = inOrder(cache);
        order.verify(cache).invalidate("tenant-a", "A");
        order.verify(cache).invalidate("tenant-a", "B");
        verifyNoMoreInteractions(cache);
        var replay = mvc.perform(batch(body)).andReturn();
        mvc.perform(asyncDispatch(replay)).andExpect(status().isNoContent());
        order.verify(cache).invalidate("tenant-a", "A");
        order.verify(cache).invalidate("tenant-a", "B");
        order.verify(cache).invalidate("tenant-a", "C");
        verifyNoMoreInteractions(cache);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "{}", "{\"skillIds\":null}", "{\"skillIds\":\"skill-1\"}", "[]"})
    void rejectsMalformedOrMissingArray(String body) throws Exception {
        when(auth.resolve()).thenReturn(new UserContext("tenant-a", "u1", "User"));
        mvc.perform(batch(body)).andExpect(status().isBadRequest());
        verifyNoInteractions(cache);
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[null, 42, false, {}, [], \" \", \"a:b\"]"})
    void requiresAtLeastOneValidId(String array) throws Exception {
        when(auth.resolve()).thenReturn(new UserContext("tenant-a", "u1", "User"));
        mvc.perform(batch("{\"skillIds\":" + array + "}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("至少需要一个有效 skillId"));
        verifyNoInteractions(cache);
    }

    @Test
    void enforcesLimitBeforeFilteringOrDeduplication() throws Exception {
        when(auth.resolve()).thenReturn(new UserContext("tenant-a", "u1", "User"));
        String prefix = "{\"skillIds\":[" + "\"A\",null,".repeat(49) + "\"A\",";
        mvc.perform(batch(prefix + "\"B\",null]}")).andExpect(status().isBadRequest());
        verifyNoInteractions(cache);
        var result = mvc.perform(batch(prefix + "\"B\"]}")).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isNoContent());
        verify(cache).invalidate("tenant-a", "A");
        verify(cache).invalidate("tenant-a", "B");
        verifyNoMoreInteractions(cache);
    }

    @Test
    void limitsTrimmedSkillIdsByUnicodeCodePointsWithoutTruncating() throws Exception {
        when(auth.resolve()).thenReturn(new UserContext("tenant-a", "u1", "User"));
        String boundary = Character.toString(0x20000).repeat(128);
        String tooLong = boundary + "A";
        mvc.perform(batch("{\"skillIds\":[\"" + tooLong + "\"]}")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("至少需要一个有效 skillId"));
        verifyNoInteractions(cache);
        var result = mvc.perform(batch("{\"skillIds\":[\"" + tooLong + "\",\" " + boundary + " \"]}")).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isNoContent());
        verify(cache).invalidate("tenant-a", boundary);
        verifyNoMoreInteractions(cache);
    }

    @Test
    void oldSingleSkillPathIsNotMapped() throws Exception {
        mvc.perform(post("/v1/internal/domain-agent/skills/skill-1/cache/invalidate")).andExpect(status().isNotFound());
        verifyNoInteractions(cache);
    }

    private static MockHttpServletRequestBuilder batch(String body) {
        return post(PATH).contentType("application/json").content(body);
    }
}
