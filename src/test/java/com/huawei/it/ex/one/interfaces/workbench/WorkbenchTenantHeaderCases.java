/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.workbench;

import java.util.List;
import java.util.stream.Stream;

final class WorkbenchTenantHeaderCases {
    static final String HEADER = "X-Tenant-Id";

    static Stream<List<String>> invalidHeaders() {
        return Stream.of(List.of(), List.of(""), List.of("   "), List.of("first", "second"),
                List.of("same", "same"), List.of("first,second"), List.of("tenant,"),
                List.of("bad/value"), List.of("a".repeat(129)));
    }
}
