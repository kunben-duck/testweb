/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.notification;

@FunctionalInterface
public interface AppMessageSender {
    AppMessageSender NOOP = command -> { };

    void send(AppMessageCommand command);
}
