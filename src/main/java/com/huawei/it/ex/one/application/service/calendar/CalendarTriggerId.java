/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.calendar;

import java.util.UUID;
import java.util.regex.Pattern;

/** Internal correlation key; matching the format does not authorize creation or linking. */
final class CalendarTriggerId {
    private static final Pattern FORMAT = Pattern.compile("trg_[0-9a-f]{32}");

    private CalendarTriggerId() { }

    static String create() {
        return "trg_" + UUID.randomUUID().toString().replace("-", "");
    }

    static boolean matches(String key) {
        return key != null && FORMAT.matcher(key).matches();
    }
}
