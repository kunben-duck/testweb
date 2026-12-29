/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.integration.hook;

/** 一条已保存的意图记录摘要，字段沿用记录口径，不包含原始请求、候选或响应。 */
public record IntentRecordedHookEvent(ChatFlowHookContext context, String recordId, String intentId,
                                      String intentName, String status, Double confidence, boolean accepted,
                                      String routeType, String routeAgentCode, Long latencyMs) { }
