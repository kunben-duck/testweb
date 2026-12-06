/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.huawei.it.ex.one.application.integration.domainagentconfig.DomainAgentSkillCacheInvalidator;
import com.huawei.it.ex.one.application.integration.identity.AuthContextProvider;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.interfaces.ApiExceptionHandler;

import reactor.core.scheduler.Schedulers;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class DomainAgentSkillCacheControllerTest {
    private static final String PATH = "/v1/internal/domain-agent/skills/{id}/cache/invalidate";
    private final AuthContextProvider auth = mock(AuthContextProvider.class);
    private final DomainAgentSkillCacheInvalidator cache = mock(DomainAgentSkillCacheInvalidator.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(
            new DomainAgentSkillCacheController(auth, cache, Schedulers.immediate()))
            .setControllerAdvice(new ApiExceptionHandler()).build();

    @Test
    void usesOnlyTrustedTenantEvenOnRepeatedCalls() throws Exception {
        when(auth.resolve()).thenReturn(new UserContext("tenant-a", "publisher", "Publisher"));
        for (int i = 0; i < 2; i++) {
            var result = mvc.perform(post(PATH, "skill+01").param("tenantId", "tenant-b")
                    .header("X-Tenant-Id", "tenant-b").contentType("application/json")
                    .content("{\"tenantId\":\"tenant-b\"}")).andReturn();
            mvc.perform(asyncDispatch(result)).andExpect(status().isNoContent()).andExpect(content().string(""));
        }
        verify(cache, times(2)).invalidate("tenant-a", "skill+01");
        verifyNoMoreInteractions(cache);
    }

    @Test
    void requestOnlyNeedsSkillIdAndUsesTheCurrentTenantOnEachCall() throws Exception {
        when(auth.resolve()).thenReturn(new UserContext("tenant-a", "u1", "User"),
                new UserContext("tenant-b", "u2", "User"));
        for (int i = 0; i < 2; i++) {
            var result = mvc.perform(post(PATH, "skill-1")).andReturn();
            mvc.perform(asyncDispatch(result)).andExpect(status().isNoContent());
        }
        verify(auth, times(2)).resolve();
        verify(cache).invalidate("tenant-a", "skill-1");
        verify(cache).invalidate("tenant-b", "skill-1");
        verifyNoMoreInteractions(cache);
    }

    @Test
    void rejectsMissingTenantAndInvalidOrAmbiguousKeys() throws Exception {
        when(auth.resolve()).thenThrow(new SecurityException("no identity"))
                .thenReturn(new UserContext(" ", "admin", "Admin"),
                        new UserContext("a:b", "admin", "Admin"), new UserContext("a", "admin", "Admin"));
        mvc.perform(post(PATH, "skill")).andExpect(status().isUnauthorized());
        mvc.perform(post(PATH, "skill")).andExpect(status().isUnauthorized());
        mvc.perform(post(PATH, "skill")).andExpect(status().isForbidden());
        mvc.perform(post(PATH, "b:skill")).andExpect(status().isBadRequest());
        mvc.perform(post(PATH, " ")).andExpect(status().isBadRequest());
        verifyNoInteractions(cache);
    }

    @Test
    void deletionFailureDoesNotReturnSuccessOrRetry() throws Exception {
        when(auth.resolve()).thenReturn(new UserContext("tenant-a", "admin", "Admin"));
        doThrow(new RedisConnectionFailureException("unavailable")).when(cache).invalidate("tenant-a", "skill");
        var result = mvc.perform(post(PATH, "skill")).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isServiceUnavailable());
        verify(cache).invalidate("tenant-a", "skill");
        verifyNoMoreInteractions(cache);
    }
}
