/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import java.util.List;
import java.util.Map;

public interface WorkbenchCardAnswerStore {
    /** 按最终分组及成员快照读取尚无回答的私聊。入参：taskId、ids、take。 */
    List<Map<String, Object>> groupAnswerTargets(Map<String, Object> key);

    /** 批量登记分组摘要投递。入参：taskId、targets、now。 */
    int queueGroupAnswers(Map<String, Object> key);

    /** 刷新已关联分组。入参：taskId、可选 ids、now。 */
    int refreshGroupAnswers(Map<String, Object> key);

    /** 查询尚无消息关联的授权私聊。入参：taskId、stepId、waitEventId、cardId。 */
    List<String> answerSessions(Map<String, Object> key);

    /** 登记已授权私聊的待办投递。入参：taskId、stepId、waitEventId、cardId、ids、now。 */
    int queueAnswers(Map<String, Object> key);

    /** 将关联回答标为待刷新。入参：taskId、stepId、cardId、now。 */
    int refreshAnswers(Map<String, Object> key);

    /** 读取到期投递键。入参：now。 */
    List<Map<String, Object>> dueAnswers(Map<String, Object> key);

    /** 二次认领，校验未被其他实例处理。入参：关联键、now。 */
    Map<String, Object> lockAnswer(Map<String, Object> key);

    /** 按私聊绑定、任务权限和卡片受众批量投影。入参：归属、会话、消息 ID 或单条关联键。 */
    List<Map<String, Object>> answerCards(Map<String, Object> key);

    /** 只改同一私聊下的待办卡 Part 载荷，撤权置空。 */
    int replaceAnswerPayload(Map<String, Object> key);

    /** 保存投递结果。入参：关联键、messageId、viewHash、now。 */
    int finishAnswer(Map<String, Object> key);

    /** 延迟忙会话或失败的投递。入参：关联键、now、retryAt。 */
    int deferAnswer(Map<String, Object> key);
}
