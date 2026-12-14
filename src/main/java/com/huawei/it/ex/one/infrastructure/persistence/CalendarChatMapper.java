/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatPort.Claim;
import com.huawei.it.ex.one.application.service.calendar.WorkbenchCalendarChatStore;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface CalendarChatMapper extends WorkbenchCalendarChatStore {
    /** 检查已有准入和认领状态。
     * @param claim 冻结的投递与租约
     */
    String eligibility(@Param("c") Claim claim);

    /** 在首轮聊天事务中有条件写入引用。
     * @param claim 冻结的投递与租约
     * @param sessionId 新建的平台会话 ID
     * @param runId 新建的 Run ID
     */
    int attach(@Param("c") Claim claim, @Param("sessionId") String sessionId, @Param("runId") String runId);
}
