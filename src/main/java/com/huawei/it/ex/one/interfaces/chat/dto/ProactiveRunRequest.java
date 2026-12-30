/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat.dto;

import com.huawei.it.ex.one.application.service.chat.ProactiveRunContext;
import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Closed request shape: a present null sessionId is not equivalent to an omitted sessionId. */
public record ProactiveRunRequest(String tenantId, long globalUserId, String query, String appId, String appName,
                                  String channel, ProactiveRunContext origin, Map<String, Object> metadata) {
    private static final Set<String> FIELDS = Set.of("tenantId", "globalUserId", "query", "skillId", "skillName",
            "employeeName", "employeeNumber", "entrance", "subScreenId", "appId", "appName", "channel", "metadata");
    private static final Set<String> RESERVED = Set.of("tenantId", "userId", "globalUserId", "sessionId",
            "runId", "messageId", "query", "skillId", "messages", "runMode", "parentMessageId", "interactionId",
            "interactionAction", "approved", "scope", "questionnaireAnswers", "questionnaire_answers", "request_id",
            "approval_id", "ignore", "attachments", "targetType", "targetId", "runtimeSessionId", "forceReroute",
            "commandId", "requestId", "cookie", "authorization", "sessionMode", "interactionType", "routeTrigger",
            "taskId", "run_id", "session_id", "interaction_id", "approvalId", "conversationId");

    public static ProactiveRunRequest parse(ObjectMapper mapper, byte[] input) {
        Map<String, Object> body;
        try {
            body = mapper.readerFor(new TypeReference<Map<String, Object>>() { })
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(input);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("请求体必须是单个 JSON 对象");
        }
        if (body == null || !FIELDS.containsAll(body.keySet())) {
            throw new IllegalArgumentException("主动调用仅支持新会话首问字段");
        }
        String appId = text(body, "appId", 128, false);
        String appName = text(body, "appName", 256, false);
        if ((appId == null) != (appName == null)) {
            throw new IllegalArgumentException("appId 和 appName 必须同时提供");
        }
        return new ProactiveRunRequest(text(body, "tenantId", 64, true), userId(body),
                text(body, "query", 20000, true), appId, appName, text(body, "channel", 64, false),
                origin(body), businessMetadata(body.get("metadata")));
    }

    private static ProactiveRunContext origin(Map<String, Object> body) {
        String entrance = text(body, "entrance", 64, false);
        String screen = text(body, "subScreenId", 128, false);
        if ("副屏".equals(entrance) && screen == null) {
            throw new IllegalArgumentException("副屏入口需要 subScreenId");
        }
        return new ProactiveRunContext(text(body, "skillId", 128, true), text(body, "skillName", 256, false),
                text(body, "employeeName", 128, false), text(body, "employeeNumber", 64, false),
                entrance == null && screen != null ? "副屏" : entrance, screen);
    }

    private static String text(Map<String, Object> body, String key, int limit, boolean required) {
        Object value = body.get(key);
        if (!required && (value == null || value instanceof String s && s.isBlank())) {
            return null;
        }
        if (!(value instanceof String s) || s.isBlank() || s.length() > limit) {
            throw new IllegalArgumentException(key + " 必须为非空字符串，最大长度 " + limit);
        }
        return "query".equals(key) ? s : s.strip();
    }

    private static long userId(Map<String, Object> body) {
        String value = text(body, "globalUserId", 64, true);
        if (value.matches("[0-9]+")) {
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException("globalUserId 超出范围");
            }
        }
        throw new IllegalArgumentException("globalUserId 必须为十进制字符串");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> businessMetadata(Object value) {
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof Map<?, ?> map) || map.size() > 50) {
            throw new IllegalArgumentException("metadata 必须是最多包含 50 个字段的对象");
        }
        for (Object key : map.keySet()) {
            if (!(key instanceof String name) || name.startsWith("_") || RESERVED.contains(name)
                    || map.get(key) == null) {
                throw new IllegalArgumentException("metadata 不允许控制字段或空值");
            }
        }
        return (Map<String, Object>) map;
    }

    public UserContext targetUser() {
        String id = Long.toString(globalUserId);
        return new UserContext(tenantId, id, id, null, null, null, null, null, null, null, null, globalUserId);
    }

    public CreateChatRunRequest firstQuestion() {
        return new CreateChatRunRequest(null, null, null, query, "NEXT", null, null, null, null, null, null,
                null, null, List.of(), "DOMAIN_AGENT", origin.skillId(), null, metadata, appId, appName,
                null, null, null, channel, null, null);
    }
}
