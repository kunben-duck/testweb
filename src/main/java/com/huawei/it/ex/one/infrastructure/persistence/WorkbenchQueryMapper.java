/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import com.huawei.it.ex.one.application.service.workbench.WorkbenchQueryReadPort;

import org.apache.ibatis.annotations.Mapper;

import java.util.List;
import java.util.Map;

@Mapper
public interface WorkbenchQueryMapper extends WorkbenchQueryReadPort {
    /**
     * 读取当前成员可见的任务详情快照。
     * @param key tenant、user、taskId
     */
    Map<String, Object> task(Map<String, Object> key);

    /**
     * 核对任务可见性并读取统一 feed 水位。
     * @param key tenant、user、taskId
     */
    Long feedHead(Map<String, Object> key);

    /**
     * 核对任务及步骤归属并读取本步输出水位。
     * @param key tenant、user、taskId、stepId
     */
    Long stepHead(Map<String, Object> key);

    /**
     * 检查下一位置仍有状态点或可回放批，不加载正文。
     * @param key taskId、stepId、next
     */
    boolean retained(Map<String, Object> key);

    /**
     * 读取指定或最近登记的应用扩展字典。
     * @param key tenant、app、可选 schemaVersion
     */
    Map<String, Object> schema(Map<String, Object> key);

    /**
     * 按成员范围和已登记条件读取稳定排序的一页摘要。
     * @param page tenant、user、relation、app、status、schemaVersion、conditions、sortKey、sortType、desc、afterValue、afterId、take
     */
    List<Map<String, Object>> list(Map<String, Object> page);

    /**
     * 只聚合本页任务的有效步骤，避免逐单统计。
     * @param page ids：已授权页内任务 ID 集合
     */
    List<Map<String, Object>> progress(Map<String, Object> page);

    /**
     * 读取已授权任务的参与人展示信息。
     * @param key tenant、taskId
     */
    List<Map<String, Object>> members(Map<String, Object> key);

    /**
     * 按计划顺序读取有效分组。
     * @param key taskId
     */
    List<Map<String, Object>> groups(Map<String, Object> key);

    /**
     * 读取当前计划的步骤及各自的独立水位。
     * @param key taskId
     */
    List<Map<String, Object>> steps(Map<String, Object> key);

    /**
     * 读取指定步骤的历史基线，允许回顾移出步骤。
     * @param key taskId、stepId
     */
    Map<String, Object> step(Map<String, Object> key);

    /**
     * 读取当前用户可见的待办及一页历史确认卡，按卡片受众过滤后分页。
     * @param page tenant、user、taskId、stepId、audience、currentWait、beforeSeq、take
     */
    List<Map<String, Object>> humanConfirmations(Map<String, Object> page);

    /**
     * 以开始时刻及操作 ID 为锚点读取本范围历史。
     * @param page taskId、stepId、afterValue、afterId、take
     */
    List<Map<String, Object>> operations(Map<String, Object> page);

    /**
     * 读取有界 feed 区间内的业务状态点。
     * @param range taskId、after（不含）、through（含）
     */
    List<Map<String, Object>> stateRange(Map<String, Object> range);

    /**
     * 倒序读取一小页业务事件以定位当前等待轮次。
     * @param key taskId、beforeVersion（不含；第一页为空）、take
     */
    List<Map<String, Object>> previousStates(Map<String, Object> key);

    /**
     * 按时刻和 ID 倒序读取公开日志，不选私聊正文或详情。
     * @param page tenant、user、taskId、afterValue、afterId、take
     */
    List<Map<String, Object>> logs(Map<String, Object> page);
}
