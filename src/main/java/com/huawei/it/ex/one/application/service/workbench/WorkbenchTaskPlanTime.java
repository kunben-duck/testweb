/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Locale;

final class WorkbenchTaskPlanTime {
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);

    private WorkbenchTaskPlanTime() {
    }

    static Instant instant(JsonNode value) {
        if (!value.isTextual() || value.textValue().length() != 16) {
            throw WorkbenchTaskJson.bad("PLAN_TIME");
        }
        try {
            return LocalDateTime.parse(value.textValue(), MINUTE).atZone(BEIJING).toInstant();
        } catch (DateTimeException ex) {
            throw WorkbenchTaskJson.bad("PLAN_TIME");
        }
    }

}
