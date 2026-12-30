/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.chat;

import com.huawei.it.ex.one.domain.chat.ChatRun;

import java.util.LinkedHashMap;
import java.util.Map;

/** Server-only origin. Never propagate this snapshot into a user message, binding or continuation. */
public record ProactiveRunContext(String skillId, String skillName, String employeeName, String employeeNumber,
                                  String entrance, String subScreenId) {
    public static final String KEY = "_proactive";

    Map<String, Object> snapshot(String runId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("runId", runId);
        data.put("selectedSkillId", skillId);
        put(data, "selectedSkillName", skillName);
        put(data, "employeeName", employeeName);
        put(data, "employeeNumber", employeeNumber);
        put(data, "entrance", entrance);
        put(data, "subScreenId", subScreenId);
        return Map.copyOf(data);
    }

    private static void put(Map<String, Object> data, String key, String value) {
        if (value != null && !value.isBlank()) {
            data.put(key, value);
        }
    }

    static boolean active(ChatRun run) {
        return run != null && run.metadata().get(KEY) instanceof Map<?, ?> origin
                && run.id().equals(origin.get("runId"))
                && origin.get("selectedSkillId") instanceof String;
    }

    public static Map<String, Object> removeReserved(Map<String, Object> input) {
        if (!input.containsKey(KEY)) {
            return input;
        }
        Map<String, Object> clean = new LinkedHashMap<>(input);
        clean.remove(KEY);
        return clean;
    }

    static ChatRun withRefusal(ChatRun run) {
        Map<String, Object> origin = new LinkedHashMap<>();
        ((Map<?, ?>) run.metadata().get(KEY)).forEach((key, value) -> origin.put(key.toString(), value));
        origin.put("selectedSkillIsReject", true);
        return run.withMetadata(Map.of(KEY, Map.copyOf(origin)));
    }
}
