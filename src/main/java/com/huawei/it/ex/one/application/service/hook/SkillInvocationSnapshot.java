/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.hook;

import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeInteractionResponseRequest;
import com.huawei.it.ex.one.application.integration.agent.AgentRuntimeRequest;
import com.huawei.it.ex.one.application.integration.hook.BeforeSkillInvokeHookEvent;
import com.huawei.it.ex.one.application.integration.hook.ChatFlowHookContext;
import com.huawei.it.ex.one.domain.observation.TurnTraceContext;
import com.huawei.it.ex.one.domain.runtime.RuntimeProfileMetadata;

import java.time.Instant;

/** 只从最终路由和服务端调用档案取目标，不使用用户 metadata 或消息展示用的技能标识。 */
final class SkillInvocationSnapshot {
    private SkillInvocationSnapshot() { }

    static BeforeSkillInvokeHookEvent query(String provider, AgentRuntimeRequest request) {
        var route = request.routeTarget();
        String skillId = null;
        String roleName = null;
        if ("domain-agent".equalsIgnoreCase(provider)) {
            skillId = route.selectedAgentCode().trim();
        } else if ("relay".equalsIgnoreCase(provider)) {
            // 与 Relay 出站一致：有绑定档案时优先于本轮路由。appMode 不参与钩子分类。
            var binding = request.bindingMetadata();
            if (binding.containsKey(RuntimeProfileMetadata.PROFILE_KEY)) {
                roleName = RuntimeProfileMetadata.bindingSnapshot(binding, "delegate", "domain_expert").roleName();
            } else if (route != null) {
                roleName = route.runtimeRoleName();
            }
        } else {
            return null;
        }
        var context = context(request.tenantId(), request.userId(), request.sessionId(), request.runId(),
                request.turnTraceContext());
        return new BeforeSkillInvokeHookEvent(context, targetType(skillId, roleName), "QUERY", skillId, roleName,
                route == null ? null : route.routeSource(), request.userMessageId(), null);
    }

    static BeforeSkillInvokeHookEvent questionnaire(AgentRuntimeInteractionResponseRequest request,
                                                     String routeSource, String userMessageId) {
        if (!request.askUserQuestionnaire()) {
            return null;
        }
        String skillId = null;
        String roleName = null;
        var metadata = request.runtimeMetadata();
        if ("domain-agent".equalsIgnoreCase(request.provider())) {
            if (!(metadata.get("skillId") instanceof String skill) || skill.isBlank()) {
                return null;
            }
            skillId = skill;
        } else if ("relay".equalsIgnoreCase(request.provider())) {
            roleName = RuntimeProfileMetadata.requestSnapshot(metadata, "delegate", "domain_expert").roleName();
        } else {
            return null;
        }
        var context = context(request.tenantId(), request.userId(), request.sessionId(), request.runId(),
                request.turnTraceContext());
        return new BeforeSkillInvokeHookEvent(context, targetType(skillId, roleName), "QUESTIONNAIRE_RESPONSE",
                skillId, roleName, routeSource, userMessageId, request.interactionId());
    }

    private static String targetType(String skillId, String roleName) {
        if (skillId != null) {
            return "DOMAIN_AGENT";
        }
        return roleName == null ? "RELAY_DELEGATE" : "RELAY_EXPERT";
    }

    private static ChatFlowHookContext context(String tenantId, String userId, String sessionId, String runId,
                                               TurnTraceContext trace) {
        boolean matches = trace != null && tenantId.equals(trace.tenantId()) && userId.equals(trace.userId())
                && sessionId.equals(trace.sessionId()) && runId.equals(trace.runId());
        return new ChatFlowHookContext(tenantId, userId, sessionId, runId, Instant.now(),
                matches ? trace.traceId() : null);
    }
}
