/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

class WorkbenchAgentSkillsTest {
    private static final String PREFIX = "financeex.workbench.agent-skill-mappings.";
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Config.class).withBean(WorkbenchAgentSkills.class);

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(WorkbenchProperties.class)
    static class Config { }

    @Test
    void configurationBindsExactTenantScopedMappingsInBothDirections() {
        runner.withPropertyValues(PREFIX + "demo-tenant.close-lead=skill-close-001",
                PREFIX + "demo-tenant.[Recon_A]=skill-recon-017",
                PREFIX + "other.close-lead=skill-recon-017").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var skills = ctx.getBean(WorkbenchAgentSkills.class);
            assertThat(skills.requireSkill("demo-tenant", "close-lead")).isEqualTo("skill-close-001");
            assertThat(skills.agent("demo-tenant", "skill-recon-017")).isEqualTo("Recon_A");
            assertThat(skills.agent("other", "skill-recon-017")).isEqualTo("close-lead");
            assertThat(skills.skill("demo-tenant", "recon_a")).isNull();
            assertThat(skills.skill("other", "skill-recon-017")).isNull();
        });
    }

    @Test
    void ambiguousOrBlankMappingsAreRejectedAtStartup() {
        runner.withPropertyValues(PREFIX + "t.a=skill", PREFIX + "t.b=skill")
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues(PREFIX + "t.a=").run(ctx -> assertThat(ctx).hasFailed());
        var config = new WorkbenchProperties();
        config.setAgentSkillMappings(Map.of(" ", Map.of("a", "b")));
        assertThatThrownBy(() -> new WorkbenchAgentSkills(config)).isInstanceOf(IllegalArgumentException.class);
        config.setAgentSkillMappings(Map.of("t", Map.of("", "b")));
        assertThatThrownBy(() -> new WorkbenchAgentSkills(config)).isInstanceOf(IllegalArgumentException.class);
    }
}
