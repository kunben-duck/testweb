/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import com.huawei.it.ex.one.application.service.calendar.ScheduledActivityStore;

import org.apache.ibatis.annotations.Mapper;

import java.util.List;

@Mapper
public interface ScheduledActivityMapper extends ScheduledActivityStore {
    /** 按就绪时间合并三类有界队列，不读取任务正文或委托引用。
     * @param limit 本批日程数上限
     */
    List<Candidate> scan(int limit);

    /** 锁行后二次检查版本、状态与数据库时钟；接管只读取冻结输入。
     * @param key 扫描得到的租户、应用、日程和预期版本
     */
    Due lockDue(Candidate key);

    /** 首次认领冻结投递快照，接管只更新租约，不改变原触发号。
     * @param command 认领键、新租约及首次选择的目标
     */
    int acquire(Acquisition command);

    /** 持有行锁时结束未准入投递或将有发送证据的日程转入核实。
     * @param command 原版本、终态和错误分类
     */
    int stop(Stop command);

    /** 在租约仍有效且无关联任务时记录准入结果，不推断建单。
     * @param command 触发键、租约代数、本次结果与核对等待期
     */
    int finish(Completion command);
}
