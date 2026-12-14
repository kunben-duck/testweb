/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import com.huawei.it.ex.one.application.port.calendar.CalendarTaskLinkStore;

import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface CalendarTaskLinkMapper extends CalendarTaskLinkStore {
    /** 将已提交且原始业务归属一致的任务绑定到已启动的日程。
     * @param createdTaskId 首次关联的已建任务，定期补写时为 null
     */
    int reconcile(String createdTaskId);
}
