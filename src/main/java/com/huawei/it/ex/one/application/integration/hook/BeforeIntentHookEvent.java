/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.hook;

/** 每次逻辑识别前采集，不按下游 HTTP 重试次数发布。 */
public record BeforeIntentHookEvent(ChatFlowHookContext context, String routeTrigger, String userMessageId) { }
