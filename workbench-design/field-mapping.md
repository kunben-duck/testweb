# 原始字段如何落到新版模型

[原始字段表](workbench-task-fields.md)按原文保留，包括当时的开放问题。本文件只做本期映射。下表中的 task、group、run、wait、part 等简称对应[物理表字典](storage.md)。根与子项共用 task；不另建一套“步骤任务”。

## 任务级（37 项）

| 原始字段 | 输入、持久化或展示规则 |
| --- | --- |
| 语言环境 | locale → task.locale。文本随语言提交；不自动翻译历史响应。 |
| 模块或APPNAME | appName → task.app_name，用于展示。 |
| 任务类别 | 原 L2 保留原文，本期不要求、不建列；由 appId 精确筛选。 |
| L3分类 | 本期不实现 L3 分类，也不需要占位键。 |
| 标签 | labels → task.labels_json，规范化同名去重，展示保留顺序。 |
| 任务编码 | businessCode → task.business_code，产品业务号不作 EX 主键。 |
| 任务名称 | title → task.title，根任务不超过 300 字。 |
| 任务ID | EX 生成 taskId → task.task_id，建单响应返回。 |
| 任务描述 | description → task.description，最多 1000 字。 |
| 任务状态 | task.status；初始固定 PENDING，后续只接受状态机内的事实。 |
| 任务状态说明 | statusNote → task.status_note；链接使用受控引用。 |
| 任务责任人 | ownerId → task.owner_id，唯一，可控制整单。 |
| 任务参与人 | members → member 表；访问、问卷权限与任务控制权区分。 |
| 责任Agent名称 | responsibleAgent.name → task.responsible_agent_name，保存指派时名称。 |
| 责任AgentID | responsibleAgent.id → task.responsible_agent_id；业务标识非 skillId。 |
| 协作Agent名称 | collaborators[].name → task.collaborators_json。 |
| 协作AgentID | collaborators[].id → 同一数组的 id；登记不等于可写所有子项。 |
| 当前执行Agent名称 | executors[].name → task.executors_json，未启动可为 []；按授权展示。 |
| 当前执行AgentID | executors[].id → 同项 id；实际运行凭租约及 run.agent_id 核验。 |
| 推荐Skill名称 | recommendedSkills[].name → task.skills_json；可多选。 |
| 推荐SkillID | recommendedSkills[].id → 同项 id；推荐不覆盖目标路由。 |
| 任务上下文 | task.context_ref 指向受控来源；每轮记录独立的 context 快照，恢复前重验。 |
| 来源产品名称 | 同一 appName，不再保存第二份来源名称。 |
| 来源产品APPID | appId → task.app_id，经企业授权确认。相同名称不同 ID 不合并。 |
| Agent执行状态 | agentExecutionStatus → task.agent_execution_status，机机字典；不得替代任务或 Run 状态。 |
| 业务扩展字段 | extensions → task.extension_json；schema 字典定义语义，ext_value 投影按类型查询。 |
| 执行进度 | 当前节点直接子项中 COMPLETED 数 / 未移除直接子项数；SKIPPED 在分母；零子项不展示。递归时每层各自计算，不重复计孙项。 |
| 任务进展简述 | progressNote → task.progress_note，最多 1000 字。 |
| 创建者 | 可信用户/服务、来源产品 → task.creator_kind/id/name，不能由前端自报。 |
| 创建时间 | task.creation_date，服务端提交时间。 |
| 开始时间（计划） | planStartAt → task.plan_start_at；本期统一北京时间到分钟，例如 2026-12-03T09:00+08:00，不另记时区或精度。 |
| 截止时间（计划） | planEndAt → task.plan_end_at；开始不能晚于截止。 |
| 剩余时间 | 计划截止减当前时点；无截止不展示，逾期单列。≥1 天按天/小时，≥1 小时按小时/分钟，更短按分/秒。 |
| 执行过程 | 查询本节点所有 Run 的有序 Parts/结果；展示允许公开的过程、工具和正文；待办答复按权单独展示，不改写推理文本。 |
| 完成时间 | task.status=COMPLETED 时返回 task.finished_at；已终止可显示终止时间，但不标作成功完成。 |
| 开始执行时间 | 首次开始时设置 task.started_at，不因新 Run 重置。 |
| 已执行时长 | 从首次启动到现在或结束时点的自然时长，含暂停和等人；不把并行 Run 时长求和。 |

## 整体（1 项）及步骤（19 项）

| 原始字段 | 本期设计 |
| --- | --- |
| 业务语义 | 按 tenantId、appId、schemaVersion 发布字段字典，说明类型、含义、权限、是否可检索。 |
| 步骤分组名称 | group.name，最多 100 字，可折叠；分组进度按当前直接成员派生。 |
| 步骤分组顺序 | group.sort_order，同序再按 group_id。 |
| 步骤分组ID | 规划时 Agent 给局部 groupKey，Server 接受后生成正式 groupId。 |
| 步骤名称 | 子 task.title，最多 100 字。 |
| 所属步骤分组 | 子 task.group_id，可空；必须属于同一父。 |
| 步骤ID | 子 task.task_id，和主任务同一 ID 空间；Agent 的稳定 childKey 只在本父范围使用。 |
| 步骤顺序 | 子 task.sort_order；只控制展示，执行先后由派发策略决定。 |
| 步骤描述 | 子 task.description。 |
| 当前步骤 | 未移除且状态为 RUNNING、WAITING_HUMAN 或 FAILED 的直接子项，返回数组以支持并行。 |
| 步骤渲染内容 | 步骤详情固定有执行过程。有授权的 SaaS/自定义展示卡才显示对应页签；待人工时从有效 wait 及过程中的待办引用加载人工页签，过期待办不可操作。 |
| 步骤状态 | 子 task.status，额外允许 SKIPPED。 |
| 步骤状态说明 | 子 task.status_note，完成后的执行摘要为 result_summary，不等于所有正文。 |
| 步骤执行过程 | 按子 taskId 列 Run，再按 (runId,outputSeq) 读流或历史；多次操作/重试单独分段。 |
| 开始执行时间 | 子 task.started_at，首次执行。 |
| 完成时间 | 子 task.finished_at，按状态解释。 |
| 计划开始时间 | 子 task.plan_start_at，北京时间到分钟。 |
| 计划截止时间 | 子 task.plan_end_at，北京时间到分钟。 |
| 剩余时间 | 按该子项的截止时点计算，非父任务截止。 |
| 累计执行时长 | 按该子项首次启动至结束/当前的自然时长计算。 |

## 操作（6 项）与日志（4 项）

| 原始字段 | 本期设计 |
| --- | --- |
| 新增 | 统一建单，含自然语言对话来源。 |
| 查看 | 我的任务列表、详情、节点结果和被授权执行历史。 |
| 启动 | 显式 START 后准入 Run。 |
| 暂停 | PAUSE 意图与实际暂停分开。 |
| 终止 | TERMINATE 经授权确认；停止本地推进不保证下游已停算。 |
| 删除 | 已完成/终止才允许逻辑删除；撤销后续订阅访问。 |
| 操作人 | audit.actor_kind / actor_id，真实用户、服务或受派 Agent。 |
| 时间 | audit.creation_date。 |
| 操作对象 | audit.object_type / object_id，可追至 taskId/runId。 |
| 操作动作 | audit.action / decision / reason_code，按权限提供脱敏说明。 |
