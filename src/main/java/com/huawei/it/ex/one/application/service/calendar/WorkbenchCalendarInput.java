/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import static com.huawei.it.ex.one.application.service.workbench.WorkbenchTaskJson.bad;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Set;

final class WorkbenchCalendarInput {
    private WorkbenchCalendarInput() { }

    static void only(JsonNode node, Set<String> fields) {
        if (node == null || !node.isObject()) throw bad("OBJECT");
        node.fieldNames().forEachRemaining(field -> {
            if (!fields.contains(field)) throw bad("FIELD");
        });
    }

    static String required(JsonNode node, String name, int max) {
        String value = node.path(name).textValue();
        if (!valid(value, max)) throw bad(name);
        return value;
    }

    static boolean valid(String value, int max) {
        return value != null && !value.isBlank() && value.codePointCount(0, value.length()) <= max
                && storable(value);
    }

    static boolean storable(String value) {
        return value.codePoints().noneMatch(c -> c == 0 || c >= 0xD800 && c <= 0xDFFF);
    }

    static OffsetDateTime time(JsonNode node, String name) {
        try {
            OffsetDateTime time = parseTime(required(node, name, 64));
            // The ledger stores instants to microsecond precision.
            if (time.getNano() % 1_000 != 0 || time.getYear() < 1 || time.getYear() > 9999) throw bad(name);
            return time;
        } catch (DateTimeParseException ex) {
            throw bad(name);
        }
    }

    private static OffsetDateTime parseTime(String value) {
        try {
            return OffsetDateTime.parse(value);
        } catch (DateTimeParseException missingOffset) {
            return LocalDateTime.parse(value).atOffset(ZoneOffset.ofHours(8));
        }
    }
}
