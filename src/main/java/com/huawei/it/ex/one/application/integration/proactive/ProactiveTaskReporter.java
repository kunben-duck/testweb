/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.proactive;

@FunctionalInterface
public interface ProactiveTaskReporter {
    ProactiveTaskReporter NOOP = report -> { };

    void report(ProactiveTaskReport report);
}
