/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

final class WorkbenchHumanCardData {
    private static final Pattern KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");
    private static final Pattern STRICT_TEXT = Pattern.compile("[\\p{L}\\p{M}\\p{N} _.,()-]*");

    private WorkbenchHumanCardData() { }

    static void validate(ObjectNode value, String field, boolean relaxed) {
        check(value, field, relaxed, 0);
    }

    private static void check(JsonNode value, String field, boolean relaxed, int depth) {
        if (depth > 12) throw WorkbenchTaskJson.bad(field);
        if (value.isContainerNode()) {
            value.fieldNames().forEachRemaining(key -> {
                if (!KEY.matcher(key).matches() || unsafeKey(key.toLowerCase(Locale.ROOT))) {
                    throw WorkbenchTaskJson.bad(field);
                }
            });
            value.forEach(item -> check(item, field, relaxed, depth + 1));
        } else if (value.isTextual()) {
            String text = value.textValue();
            if (text.codePointCount(0, text.length()) > 1000 || (!relaxed && !STRICT_TEXT.matcher(text).matches())) {
                throw WorkbenchTaskJson.bad(field);
            }
        }
    }

    static boolean unsafeKey(String k) {
        return k.matches(".*(token|secret|password|credential|cookie|authorization|api_?key|url|href|script|html).*")
                || k.startsWith("on") || Set.of("constructor", "prototype", "src", "style").contains(k);
    }
}
