/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.interfaces.chat.dto;

import java.util.List;

/** Keep JSON element types so that numbers and booleans cannot become skill IDs. */
public record InvalidateSkillCacheRequest(List<?> skillIds) {}
