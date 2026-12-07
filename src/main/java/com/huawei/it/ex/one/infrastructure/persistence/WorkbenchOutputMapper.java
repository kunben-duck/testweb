/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.infrastructure.persistence;

import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputReader;
import com.huawei.it.ex.one.application.port.workbench.WorkbenchOutputWriter;
import com.huawei.it.ex.one.domain.workbench.WorkbenchTaskOperation;

import org.apache.ibatis.annotations.Mapper;

import java.time.Instant;
import java.util.List;

@Mapper
public interface WorkbenchOutputMapper extends WorkbenchOutputReader, WorkbenchOutputWriter {
    /**
     * 只在当前责任人或成员可见时返回未删除任务的权限和水位。
     * @param tenant 可信租户
     * @param user 可信用户
     * @param taskId 任务标识
     */
    Task visibleTask(String tenant, String user, String taskId);

    /**
     * 步骤输出共享锁定任务；任务输出排他锁定同一行以分配详情流序号。
     * @param tenant 可信租户
     * @param taskId 任务标识
     * @param exclusive 是否为任务级排他写
     */
    Task lockTask(String tenant, String taskId, boolean exclusive);

    /**
     * 在任务锁内读取当前参与人，以校验卡片受众；责任人另取自主表。
     * @param tenant 可信租户
     * @param taskId 任务标识
     */
    List<String> members(String tenant, String taskId);

    /**
     * 读取步骤状态、水位和执行授权，保留移出标志供历史脱敏。
     * @param taskId 任务标识
     * @param stepId 步骤标识，任务级范围为空
     */
    Step step(String taskId, String stepId);

    /**
     * 排他锁定本步骤，防止两个操作争用同一个步骤展示序号。
     * @param taskId 任务标识
     * @param stepId 步骤标识，任务级范围为空
     */
    Step lockStep(String taskId, String stepId);

    /**
     * 在任务及步骤锁之后锁定操作，读取不可变归属、检查点及输入水位。
     * @param key 已核验的操作标识、执行者、指派代数及首帧号
     */
    WorkbenchTaskOperation lockOperation(Key key);

    /**
     * 争用任务级唯一操作号；若其他步骤已抢占，由调用方复核原归属。
     * @param key 已核验的操作标识、执行者、指派代数及首帧号
     */
    void reserve(Key key);

    /**
     * 按输入批首帧返回原指纹和回执，不依赖可过期的回放缓存。
     * @param key 已核验的操作标识、执行者、指派代数及首帧号
     */
    Receipt receipt(Key key);

    /**
     * 原子替换操作正文及检查点；只有收到结束事件才写收口时间。
     * @param update 锁内生成的最终操作状态
     */
    int saveOperation(Update update);

    /**
     * 按操作内序号写展示分段；跨批未闭合段续写且保留创建时间。
     * @param row 同一事务内分配的输出记录
     */
    void savePart(StoredPart row);

    /**
     * 按轮次登记或更新人工卡的完整安全描述。
     * @param row 本次步骤输出及卡面快照
     */
    void saveHumanCard(HumanCard row);

    /**
     * 标记撤回，保留最近的完整卡面与办理回执。
     * @param row 当前输出事务携带的撤回标记
     */
    void withdrawHumanCard(HumanCard row);

    /**
     * 检查指定轮次和卡是否已有正式办理回执。
     * @param taskId 任务标识
     * @param stepId 步骤标识
     * @param waitEventId 进入该轮等待的事件
     * @param cardId 卡片标识
     */
    boolean handledCard(String taskId, String stepId, String waitEventId, String cardId);

    /**
     * 登记不可变的幂等证据和本批展示范围；不可展示的批不占序号。
     * @param row 同一事务内分配的输出记录
     */
    void insertBatch(WorkbenchOutputWriter.Batch row);

    /**
     * 在同一行推进任务输出和详情流水位，不推进业务版本。
     * @param row 同一事务内分配的输出记录
     */
    int advanceTask(WorkbenchOutputWriter.Batch row);

    /**
     * 仅推进步骤自己的输出水位，不触碰任务详情流。
     * @param row 同一事务内分配的输出记录
     */
    int advanceStep(WorkbenchOutputWriter.Batch row);

    /**
     * 只取本页操作在指定范围内的持久化分段；卡片还需应用层授权。
     * @param taskId 任务标识
     * @param stepId 步骤标识，任务级范围为空
     * @param operations 要读取的操作号
     */
    List<Part> parts(String taskId, String stepId, List<String> operations);

    /**
     * 只取本步骤指定卡片的最新完整修订，包括撤回标记；不得按用户预筛旧版本。
     * @param taskId 任务标识
     * @param stepId 卡片所属步骤
     * @param cardId 本次投影或写入遇到的卡片标识
     */
    Card latestCard(String taskId, String stepId, String cardId);

    /**
     * 在数据库内计算本步当前等待轮次及最后一次实际换权版本，无历史时返回空轮次及零版本。
     * @param taskId 任务标识
     * @param stepId 目标步骤
     */
    CardBoundary cardBoundary(String taskId, String stepId);

    /**
     * 只取与请求区间相交的本范围批次；到期后保留区间但不读回载荷。
     * @param range 请求范围、不含起点、含终点及到期判定时刻
     */
    List<WorkbenchOutputReader.Batch> outputRange(Range range);

    /**
     * 分批清空到期回放载荷；保留原回执、指纹、正文和撤回标记。
     * @param now 回放清理时刻
     */
    int prune(Instant now);
}
