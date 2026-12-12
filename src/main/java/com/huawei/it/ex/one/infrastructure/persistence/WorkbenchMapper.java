/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import com.huawei.it.ex.one.application.port.workbench.WorkbenchTaskRepository;

import org.apache.ibatis.annotations.Mapper;

import java.util.List;
import java.util.Map;

@Mapper
public interface WorkbenchMapper extends WorkbenchTaskRepository {
    /** 以租户、应用、请求号竞争建单；重复不改原任务。
     * @param args 本操作的可信关联键及行字段
     */
    int insertTask(Map<String, Object> args);

    /** 读取创建事件的初始回执，而非任务当前状态。
     * @param args 本操作的可信关联键及行字段
     */
    Map<String, Object> creationReceipt(Map<String, Object> args);

    /** 根据全局任务 ID 锁定回调目标，返回任务归属并保留已删除行供回执重放。
     * @param taskId 回调路径中的任务 ID
     */
    Map<String, Object> lockTask(String taskId);

    /** 按原版本提交整单状态与单一业务版本。
     * @param args 本操作的可信关联键及行字段
     */
    int updateTask(Map<String, Object> args);

    /** 核对全任务唯一事件、指纹和原回执。
     * @param args 本操作的可信关联键及行字段
     */
    Map<String, Object> findEvent(Map<String, Object> args);

    /** 业务批变更与原回执。
     * @param args 本操作的可信关联键及行字段
     */
    int insertEvent(Map<String, Object> args);

    /** 记录实际操作者与动作，不写原始请求。
     * @param args 本操作的可信关联键及行字段
     */
    int audit(Map<String, Object> args);

    /** 锁定未删除的来源会话，核对已提供的归属并返回租户和用户。
     * @param args 本操作的可信关联键及行字段
     */
    Map<String, Object> lockSourceSession(Map<String, Object> args);

    /** 校验来源会话未被占用。
     * @param args 本操作的可信关联键及行字段
     */
    String sessionTask(Map<String, Object> args);

    /** 绑定来源会话。
     * @param args 本操作的可信关联键及行字段
     */
    int insertSource(Map<String, Object> args);

    /** 查找来源会话在建单时已启动、当前仍活跃的 Run，供原对话展示任务卡。
     * @param taskId 任务标识
     */
    String activeSourceRun(String taskId);

    /** 读取当前参与人身份和展示名称。
     * @param args 本操作的可信关联键及行字段
     */
    List<Map<String, Object>> members(Map<String, Object> args);

    /** 撤销单个参与人。
     * @param args 本操作的可信关联键及行字段
     */
    int deleteMember(Map<String, Object> args);

    /** 增加或更新成员名称，不改首次登记时间。
     * @param args 本操作的可信关联键及行字段
     */
    int saveMember(Map<String, Object> args);

    /** 查询应用已登记的不同租户，最多返回两个以识别归属冲突。
     * @param appId 建单所属应用 ID
     */
    List<String> tenantIdsForApp(String appId);

    /** 按租户应用定位已发布字典，存在版本时精确选择。
     * @param args 本操作的可信关联键及行字段
     */
    Map<String, Object> schema(Map<String, Object> args);

    /** 在已锁定且尚无字典的任务上固定版本，供同一事务写入扩展值。
     * @param args 任务标识、归属、选定字典版本及更新时间
     */
    int pinTaskSchema(Map<String, Object> args);

    /** 原子替换本任务扩展投影。
     * @param args 本操作的可信关联键及行字段
     */
    int clearValues(Map<String, Object> args);

    /** 按登记类型保存可查询值。
     * @param args 本操作的可信关联键及行字段
     */
    int indexValue(Map<String, Object> args);

    /** 锁定本任务中的步骤。
     * @param args 本操作的可信关联键及行字段
     */
    Map<String, Object> lockStep(Map<String, Object> args);

    /** 查找真实等待轮中仍具有效指派的人工卡，无当前轮次限制。
     * @param args 任务、步骤、轮次、卡片及指派代数
     */
    Map<String, Object> receivableHumanCard(Map<String, Object> args);

    /** 原子登记唯一业务办理凭据，禁止覆盖已办实例或复用凭据。
     * @param args 已验证的卡、回执及服务端记录时间
     */
    int recordHumanCardReceipt(Map<String, Object> args);

    /** 保存计划和业务状态，不覆盖并发流游标。
     * @param args 本操作的可信关联键及行字段
     */
    int saveStep(Map<String, Object> args);

    /** 读取包含移除标记的分组。
     * @param args 本操作的可信关联键及行字段
     */
    Map<String, Object> findGroup(Map<String, Object> args);

    /** 修改分组或记录移除，不变更步骤历史。
     * @param args 本操作的可信关联键及行字段
     */
    int saveGroup(Map<String, Object> args);

    /** 检查最终计划中分组是否仍含活动步骤。
     * @param args 本操作的可信关联键及行字段
     */
    int groupInUse(Map<String, Object> args);

    /** 读取阻止正常完成的步骤标识。
     * @param args 本操作的可信关联键及行字段
     */
    List<String> blockedSteps(Map<String, Object> args);

    /** 读取未收口操作，可限定某一步。
     * @param args 本操作的可信关联键及行字段
     */
    List<String> openOperations(Map<String, Object> args);

    /** 识别已产生操作历史的待处理步骤。
     * @param args 本操作的可信关联键及行字段
     */
    int hasHistory(Map<String, Object> args);

    /** 封存开放操作，不补造完成输出。
     * @param args 本操作的可信关联键及行字段
     */
    int interruptOperations(Map<String, Object> args);

    /** 强制终止尚未收口的有效步骤。
     * @param args 本操作的可信关联键及行字段
     */
    int terminateSteps(Map<String, Object> args);

    /** 核对先前请求删除的责任人授权和版本。
     * @param args 本操作的可信关联键及行字段
     */
    Map<String, Object> deleteIntent(Map<String, Object> args);
}
