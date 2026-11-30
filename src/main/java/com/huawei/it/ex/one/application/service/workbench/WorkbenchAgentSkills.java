/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;

import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/** Immutable routing indexes for this instance; service grants still use business Agent IDs. */
@Component
public final class WorkbenchAgentSkills {
    private record Key(String tenant, String id) { }

    private final Map<Key, String> skills;
    private final Map<Key, String> agents;

    public WorkbenchAgentSkills(WorkbenchProperties properties) {
        var forward = new HashMap<Key, String>();
        var reverse = new HashMap<Key, String>();
        properties.getAgentSkillMappings().forEach((tenant, entries) -> {
            requireId(tenant);
            if (entries == null) throw new IllegalArgumentException("Missing workbench agent-skill-mappings for tenant");
            entries.forEach((agent, skill) -> {
                requireId(agent);
                requireId(skill);
                if (reverse.putIfAbsent(new Key(tenant, skill), agent) != null) {
                    throw new IllegalArgumentException("Duplicate workbench skill mapping in tenant: " + tenant);
                }
                forward.put(new Key(tenant, agent), skill);
            });
        });
        skills = Map.copyOf(forward);
        agents = Map.copyOf(reverse);
    }

    private static void requireId(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("Blank ID in workbench agent-skill-mappings");
    }

    String skill(String tenant, String agent) { return skills.get(new Key(tenant, agent)); }
    String agent(String tenant, String skill) { return agents.get(new Key(tenant, skill)); }

    String requireSkill(String tenant, String agent) {
        String target = skill(tenant, agent);
        if (target == null) throw new WorkbenchTaskFault(503, "WORKBENCH_AGENT_SKILL_UNMAPPED");
        return target;
    }
}
