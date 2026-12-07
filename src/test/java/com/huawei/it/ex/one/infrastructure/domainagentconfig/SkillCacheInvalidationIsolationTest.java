/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.domainagentconfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.huawei.it.ex.one.application.config.AgentDataPersistenceProperties;
import com.huawei.it.ex.one.application.integration.domainagentconfig.DomainAgentSkillCacheInvalidator;
import com.huawei.it.ex.one.application.integration.domainagentconfig.DomainAgentSkillConfiguration;
import com.huawei.it.ex.one.application.integration.domainagentconfig.DomainAgentSkillConfigurationCache;
import com.huawei.it.ex.one.application.integration.domainagentconfig.DomainAgentSkillConfigurationProvider;
import com.huawei.it.ex.one.application.integration.identity.AuthContextProvider;
import com.huawei.it.ex.one.application.service.domainagentconfig.DomainAgentSkillConfigurationService;
import com.huawei.it.ex.one.domain.auth.UserContext;
import com.huawei.it.ex.one.interfaces.chat.DomainAgentSkillCacheController;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

class SkillCacheInvalidationIsolationTest {
    private final UserContext user = new UserContext("tenant", "owner", "Owner");
    private final DomainAgentSkillConfigurationCache cache = mock(DomainAgentSkillConfigurationCache.class);
    private final DomainAgentSkillConfigurationProvider provider = mock(DomainAgentSkillConfigurationProvider.class);
    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<String> deleted = new CopyOnWriteArrayList<>();

    @Test
    void fourBatchesCanWaitWithoutBlockingCacheReadsAndTheSixthIsRejected() {
        var hit = DomainAgentSkillConfiguration.unconfigured("chat");
        when(cache.get("tenant", "chat")).thenReturn(Optional.of(hit));
        new ApplicationContextRunner()
                .withUserConfiguration(DomainAgentSkillConfigurationProviderConfiguration.class,
                        DomainAgentSkillCacheController.class, DomainAgentSkillConfigurationService.class)
                .withBean(AgentDataPersistenceProperties.class, AgentDataPersistenceProperties::new)
                .withBean(AuthContextProvider.class, () -> () -> user)
                .withBean(DomainAgentSkillCacheInvalidator.class, () -> this::delete)
                .withBean(DomainAgentSkillConfigurationCache.class, () -> cache)
                .withBean(DomainAgentSkillConfigurationProvider.class, () -> provider)
                .run(ctx -> {
                    var mvc = MockMvcBuilders.standaloneSetup(ctx.getBean(DomainAgentSkillCacheController.class)).build();
                    List<MvcResult> accepted = new ArrayList<>();
                    try {
                        accepted.add(submit(mvc, "first"));
                        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                        for (int i = 1; i <= 4; i++) {
                            accepted.add(submit(mvc, "queued-" + i));
                        }
                        mvc.perform(asyncDispatch(submit(mvc, "rejected"))).andExpect(status().isServiceUnavailable());
                        assertThat(ctx.getBean(DomainAgentSkillConfigurationService.class).resolve(user, "chat", null)
                                .block(Duration.ofSeconds(5))).isEqualTo(hit);
                        verifyNoInteractions(provider);
                        assertThat(deleted).containsExactly("first");
                    } finally {
                        release.countDown();
                    }
                    for (var result : accepted) {
                        mvc.perform(asyncDispatch(result)).andExpect(status().isNoContent());
                    }
                    assertThat(deleted).containsExactly("first", "queued-1", "queued-2", "queued-3", "queued-4");
                });
    }

    private MvcResult submit(MockMvc mvc, String id) throws Exception {
        return mvc.perform(post("/v1/internal/domain-agent/skills/cache/invalidate")
                .contentType("application/json").content("{\"skillIds\":[\"" + id + "\"]}")).andReturn();
    }

    private void delete(String tenant, String id) {
        deleted.add(id);
        if ("first".equals(id)) {
            started.countDown();
            try {
                assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
        }
    }
}
