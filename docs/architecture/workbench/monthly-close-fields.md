# 月结字段字典：15 张工作台表

> 目标契约示例，不是运行记录。示例源：[详细设计与逐笔账本](workbench-task-redesign.md)。

主表 39 列，步骤 22 列。逐表给出键、列、可空性、默认行为和写入时点。待办与分组摘要分别关联私聊消息。

## 5. 物理模型（15 表）

先按读写问题找表：**现在到哪一步**读 task/group/step；**谁能看**读 task.owner 和 member；**这步当时输出了什么**读 operation/op_part；**断线漏看了什么**读 event/output_frame；**谁要求做什么**读 audit。业务当前态不靠重播正文重建。表名全用 `fin_ex_wb_task` 前缀、`_t` 结尾且不超过 30 字符。普通聊天会话、消息、Parts 和 Run 事件仍归聊天域。新版无需旧设计的独立 output_stream、interaction、command 表：作用域水位放主表/步骤行；产品办理卡片由业务方持有；用户控制沿用 Run，不建第二套命令生命周期。

**事务与查表顺序**：建单在同一事务登记主表、成员、扩展投影、创建事件、审计，以及可选来源会话。状态批锁任务，再按稳定 stepId 锁涉及步骤，最后锁操作；以事务最终态校验交接、终止和完成。任务级输出与状态按任务行串行分配 feedSeq；步骤输出先取得与任务终止/交接互斥、可与其他步骤并行的任务共享锁，再锁本步和操作，不更新主表。并发新 operationId、幂等键冲突用唯一键复核原内容；不得先发 WS 再提交。打开来源/私聊涉及既有会话时统一聊天 Session → 任务锁顺序，若取锁前选了任务须在锁内复核。快照/过程和对应水位同一次一致读，网络发送、Agent 调用和 SSE/WS 等待不占用事务。

**列约定**：下表逐列给类型、SQL 可空性和默认行为。“必供”表示无数据库默认值，应用必须写；“NULL”表示可空默认 NULL；列中列出的常量是目标默认值。两审计时刻由服务端采样显式传入。长度按字符计，不截断业务值。结构化字段按接口校验后写入，不用 JSON 路径代替关键归属、版本或索引。外键描述的是所需的完整性边界，跨已有聊天表不加级联删除。具体 openGauss 锁兼容、索引和留存容量需在实现前验证。


### 5.1 fin_ex_wb_task_t · 任务

当前任务快照，共 **39 列**。建单写入，业务批修改，只有任务级输出会因展示游标更新此行。终态及权限写入同事务核对。主表保留建单唯一键，不重复保存建单指纹或原回执。

**键与读取索引**：PK task_id；UQ (tenant_id,app_id,create_request_id)；索引 (tenant_id,owner_id,status,creation_date,task_id)、(tenant_id,app_id,creation_date,task_id)。后者用于按应用筛选并分页，不替代 owner/member 权限条件。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 服务端建单生成的全局 ID |
| `tenant_id` | NVARCHAR2(128) | 否 | 必供 | 独立建单使用请求中的 tenantId，旧请求可使用应用的唯一登记归属；CHAT 取自来源会话，建单后固定 |
| `owner_id` | NVARCHAR2(128) | 否 | 必供 | 唯一责任用户；建单/授权变更 |
| `owner_name` | NVARCHAR2(256) | 否 | 必供 | 责任人展示名，与 ID 同批更新 |
| `creator_type` | NVARCHAR2(32) | 否 | 必供 | 原始创建者 USER/PRODUCT，建单固定 |
| `creator_id` | NVARCHAR2(128) | 否 | 必供 | 核实的原始创建者 ID |
| `creator_name` | NVARCHAR2(256) | 否 | 必供 | 建单时的创建者展示名 |
| `create_request_id` | NVARCHAR2(128) | 否 | 必供 | 入参 requestId；在同一租户和应用内唯一，重发保持不变 |
| `channel` | NVARCHAR2(32) | 否 | 必供 | 建单渠道，非会话端侧 channel |
| `locale` | NVARCHAR2(32) | 否 | 必供 | 产品声明的语言 |
| `app_id` | NVARCHAR2(128) | 否 | 必供 | 建单时校验并保存的应用 ID；是本任务唯一的应用归属，也是列表精确筛选键 |
| `app_name` | NVARCHAR2(256) | 否 | 必供 | 建单传入的应用展示名，模块和来源产品共用，不用名称识别应用 |
| `business_code` | NVARCHAR2(128) | 是 | NULL | 产品可读业务编号，不作任务主键 |
| `title` | NVARCHAR2(300) | 否 | 必供 | 任务名称，建单/修改 |
| `description` | NVARCHAR2(1000) | 是 | NULL | 任务详情说明 |
| `status` | NVARCHAR2(32) | 否 | 必供 | 业务状态，仅已接受状态变化更新 |
| `status_description` | TEXT | 是 | NULL | 状态补充说明；链接按展示策略校验 |
| `progress_summary` | NVARCHAR2(1000) | 是 | NULL | Agent 进展简述，不代替步骤计数 |
| `responsible_agent_id` | NVARCHAR2(128) | 否 | 必供 | 业务主责 ID，仅交接更新 |
| `responsible_agent_name` | NVARCHAR2(256) | 否 | 必供 | 对应展示名，与 ID 同步 |
| `agent_execution_status` | NVARCHAR2(128) | 否 | 必供 | 产品机机状态，非公开业务状态 |
| `tags_json` | TEXT（结构化 JSON） | 否 | [] | 归一化标签，按名称去重 |
| `executing_agents_json` | TEXT（结构化 JSON） | 否 | 必供 | 产品必传当前执行方列表，可空数组 |
| `collaborators_json` | TEXT（结构化 JSON） | 否 | [] | 协作 Agent 列表 |
| `skills_json` | TEXT（结构化 JSON） | 否 | [] | 推荐技能集合，不作路由凭证 |
| `context_json` | TEXT（结构化 JSON） | 是 | NULL | 产品补充上下文，非公开私聊 |
| `extensions_json` | TEXT（结构化 JSON） | 否 | {} | 原始扩展值，和查询投影同事务 |
| `schema_version` | NVARCHAR2(128) | 是 | NULL | 建单时绑定最新字典版本；无字典的普通任务留空，首次写入非空扩展时绑定 |
| `plan_start_at` | TIMESTAMPTZ | 是 | NULL | 按北京时间解释的任务计划开始时刻 |
| `plan_end_at` | TIMESTAMPTZ | 是 | NULL | 按北京时间解释的任务计划截止时刻，用于计算剩余时间 |
| `started_at` | TIMESTAMPTZ | 是 | NULL | 首次进入 RUNNING 的服务端提交采样，不随恢复重置 |
| `finished_at` | TIMESTAMPTZ | 是 | NULL | 完成/终止收口时间；只有完成时对外叫完成时间 |
| `deleted_at` | TIMESTAMPTZ | 是 | NULL | 获授权逻辑删除时刻，不物理级联 |
| `task_version` | BIGINT | 否 | 1 | 首次建单 1，每批业务事实加 1 |
| `assignment_version` | BIGINT | 否 | 1 | 主责指派代数，仅交接递增 |
| `last_feed_seq` | BIGINT | 否 | 0 | 统一任务 topic 水位，建单事务即分配 1 |
| `last_task_output_seq` | BIGINT | 否 | 0 | 不归步骤的归一化输出数量 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [01](workbench-task-redesign.md#tx01) 首次写入）：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "tenant_id": "demo",
  "owner_id": "u-lin",
  "owner_name": "林会计",
  "creator_type": "PRODUCT",
  "creator_id": "finance",
  "creator_name": "财务工作台",
  "create_request_id": "close-1130",
  "channel": "AGENT",
  "locale": "zh",
  "app_id": "finance",
  "app_name": "财务工作台",
  "business_code": null,
  "title": "十一月月结账差复核",
  "description": null,
  "status": "PENDING",
  "status_description": null,
  "progress_summary": null,
  "responsible_agent_id": "close-lead",
  "responsible_agent_name": "月结主责",
  "agent_execution_status": "IDLE",
  "tags_json": [],
  "executing_agents_json": [],
  "collaborators_json": [
    {
      "id": "recon-agent",
      "name": "对账助手"
    }
  ],
  "skills_json": [],
  "context_json": null,
  "extensions_json": {
    "currency": "CNY"
  },
  "schema_version": "1",
  "plan_start_at": "2026-11-29T16:00:00Z",
  "plan_end_at": "2026-11-30T15:59:00Z",
  "started_at": null,
  "finished_at": null,
  "deleted_at": null,
  "task_version": 1,
  "assignment_version": 1,
  "last_feed_seq": 1,
  "last_task_output_seq": 0,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:01:00Z"
}
```

### 5.2 fin_ex_wb_task_member_t · 参与关系

建单或成员变更时维护；移除即撤权，不为责任人重复插参与行。

**键与读取索引**：PK (task_id,user_id)；FK task_id → 主表；索引 (tenant_id,user_id,task_id)。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `tenant_id` | NVARCHAR2(128) | 否 | 必供 | 复制主表 tenant，受同一约束 |
| `user_id` | NVARCHAR2(128) | 否 | 必供 | 获准参与用户 ID |
| `display_name` | NVARCHAR2(256) | 否 | 必供 | 成员登记时展示名 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [01](workbench-task-redesign.md#tx01) 首次写入）：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "tenant_id": "demo",
  "user_id": "u-zhou",
  "display_name": "周复核",
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:01:00Z"
}
```

### 5.3 fin_ex_wb_task_group_t · 分组

规划批首次插入，可修改排序、标题或分组摘要，移除时留时间戳；读计划排除移出行。

**键与读取索引**：PK (task_id,group_id)；FK task_id → 主表；索引 (task_id,sort_order,group_id)，同序号以 ID 排序。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `group_id` | NVARCHAR2(128) | 否 | 必供 | Agent 提供的任务内稳定分组键 |
| `title` | NVARCHAR2(100) | 否 | 必供 | 组标题 |
| `sort_order` | INTEGER | 否 | 必供 | 展示顺序 |
| `removed_at` | TIMESTAMPTZ | 是 | NULL | 移除提交时间 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |
| `summary` | TEXT | 是 | NULL | 主责 Agent 通过 group.upsert 上报的分组整体摘要，详情返回 groups[].summary |

**一行完整数据**（事务 [03](workbench-task-redesign.md#tx03) 首次写入）：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "group_id": "g1",
  "title": "复核",
  "sort_order": 1,
  "removed_at": null,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:03:00Z",
  "summary": null
}
```

### 5.4 fin_ex_wb_task_step_t · 步骤

步骤快照，共 **22 列**。计划创建、指派、状态或摘要同步时改业务字段；本步输出仅更新输出水位和审计时间，不在步骤行保存页签或卡片。

**键与读取索引**：PK (task_id,step_id)；FK task_id → 主表，(task_id,group_id) → 同任务组（可空）；索引 (task_id,group_id,sort_order,step_id)、(task_id,status)。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `step_id` | NVARCHAR2(128) | 否 | 必供 | Agent 提供的稳定步骤 ID |
| `group_id` | NVARCHAR2(128) | 是 | NULL | 计划中的所属组；空表示未分组 |
| `title` | NVARCHAR2(100) | 否 | 必供 | 步骤标题 |
| `description` | TEXT | 是 | NULL | 产品步骤说明 |
| `sort_order` | INTEGER | 否 | 必供 | 在组内的展示序号；相同按 step_id |
| `status` | NVARCHAR2(32) | 否 | 必供 | 步骤状态，不从输出完成自动推断 |
| `status_description` | TEXT | 是 | NULL | 步骤状态说明 |
| `summary` | TEXT | 是 | NULL | Agent 单独提交的最终/阶段摘要 |
| `executing_agents_json` | TEXT（结构化 JSON） | 否 | [] | 该步获准执行的业务 Agent |
| `executor_assignment_version` | BIGINT | 否 | 必供 | 授权时的任务指派代数；交接后需重新授权 |
| `plan_start_at` | TIMESTAMPTZ | 是 | NULL | 按北京时间解释的本步骤计划开始时刻 |
| `plan_end_at` | TIMESTAMPTZ | 是 | NULL | 按北京时间解释的本步骤计划截止时刻 |
| `started_at` | TIMESTAMPTZ | 是 | NULL | 本步首次启动时刻 |
| `finished_at` | TIMESTAMPTZ | 是 | NULL | 步骤达到 COMPLETED/SKIPPED/TERMINATED 的收口时间 |
| `removed_at` | TIMESTAMPTZ | 是 | NULL | 移出计划时间，历史仍可授权回顾 |
| `step_version` | BIGINT | 否 | 1 | 本步每个有效业务批最多加 1，输出不加 |
| `last_output_seq` | BIGINT | 否 | 0 | 该步所有操作共用的展示序号 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |
| `execution_details_json` | TEXT（结构化 JSON） | 是 | NULL | 步骤首次完成时同事务保存的有序业务动作，不可补录或覆盖 |
| `result_url` | TEXT | 是 | NULL | 步骤首次完成时冻结的 HTTPS 结果页链接，省略时保留 NULL |

**一行完整数据**（事务 [03](workbench-task-redesign.md#tx03) 首次写入）：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "step_id": "s1",
  "group_id": "g1",
  "title": "核差",
  "description": null,
  "sort_order": 1,
  "status": "RUNNING",
  "status_description": null,
  "summary": null,
  "executing_agents_json": [
    {
      "id": "close-lead",
      "name": "月结主责"
    }
  ],
  "executor_assignment_version": 1,
  "plan_start_at": "2026-11-30T01:03:00Z",
  "plan_end_at": "2026-11-30T01:59:00Z",
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "removed_at": null,
  "step_version": 1,
  "last_output_seq": 0,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:03:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

### 5.5 fin_ex_wb_task_session_t · 任务私聊关联

CHAT 建单绑定原有会话；打开新的个人讨论时才创建聊天会话和此关联。删除会话只解除本关联。

**键与读取索引**：PK session_id；UQ (task_id,user_id,open_request_id)；FK task_id → 主表，session_id 引用已有同租户同用户会话；索引 (task_id,user_id,creation_date)。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `session_id` | NVARCHAR2(64) | 否 | 必供 | 聊天模块真实 sessionId，最多属于一份任务 |
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 关联任务 |
| `tenant_id` | NVARCHAR2(128) | 否 | 必供 | 与会话一致的租户 |
| `user_id` | NVARCHAR2(128) | 否 | 必供 | 会话唯一所有者，非任务全体成员 |
| `relation_type` | NVARCHAR2(32) | 否 | 必供 | SOURCE 对话来源，PERSONAL 另开讨论，均私有 |
| `open_request_id` | NVARCHAR2(128) | 否 | 必供 | 打开请求幂等键；SOURCE 用建单请求号 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [08](workbench-task-redesign.md#tx08) 首次写入）：

```json
{
  "session_id": "session_00000000000000000000000000000031",
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "tenant_id": "demo",
  "user_id": "u-zhou",
  "relation_type": "PERSONAL",
  "open_request_id": "open-zhou-1",
  "creation_date": "2026-11-30T01:08:00Z",
  "last_update_date": "2026-11-30T01:08:00Z"
}
```

### 5.6 fin_ex_wb_task_event_t · 业务事件

业务事件共 **9 列**。首次建单或每个接受的状态批插一行。版本 1 的创建事件是建单指纹与原回执的唯一存储位置；保留期不得短于建单幂等期，不随流式输出回放到期而清理。如果主表命中但缺失创建事件，按数据不一致处理，不重建任务，也不从当前快照补造成功回执。

**键与读取索引**：PK (task_id,task_version)；UQ (task_id,source_event_id)、(task_id,feed_seq)；FK task_id → 主表。事件去重键不改变版本排序、任务级推送游标或步骤级输出游标。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `task_version` | BIGINT | 否 | 必供 | 该批唯一业务版本 |
| `feed_seq` | BIGINT | 否 | 必供 | 该批在合并任务 topic 中的位置 |
| `source_event_id` | NVARCHAR2(128) | 否 | 必供 | 状态批传入的 eventId，同一任务内唯一；创建事件由服务端使用保留前缀生成 |
| `payload_hash` | NVARCHAR2(64) | 否 | 必供 | 创建事件存建单请求指纹；其他事件存对应状态批的指纹，用于识别同键异内容 |
| `changes_json` | TEXT（结构化 JSON） | 否 | 必供 | 最小可公开变化；不存私有卡片数据 |
| `ack_json` | TEXT（结构化 JSON） | 否 | 必供 | 创建事件存首次建单的公开回执（不含凭据）；其他事件存该批首次处理的回执 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [01](workbench-task-redesign.md#tx01) 首次写入）：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "task_version": 1,
  "feed_seq": 1,
  "source_event_id": "create:close-1130",
  "payload_hash": "c12a13694bdad8208652323d33f0916f475d27292499a2776431ccd775da02a6",
  "changes_json": [
    {
      "type": "task.created",
      "objectId": "task_0123456789abcdef0123456789abcdef"
    }
  ],
  "ack_json": {
    "taskId": "task_0123456789abcdef0123456789abcdef",
    "status": "PENDING",
    "taskVersion": "1",
    "assignmentVersion": "1",
    "feedSeq": "1"
  },
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:01:00Z"
}
```

### 5.7 fin_ex_wb_task_operation_t · 一次执行操作

操作首批插入，其后追加正文并保存跨批解析状态；尾帧只结束操作，不改步骤或整单。

**键与读取索引**：PK (task_id,operation_id)；FK task_id → 主表，(task_id,step_id) → 步骤（可空）；索引 (task_id,step_id,started_at,operation_id)。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `operation_id` | NVARCHAR2(128) | 否 | 必供 | 同任务内一次业务执行稳定键 |
| `scope` | NVARCHAR2(32) | 否 | 必供 | TASK 或 STEP，首批固定 |
| `step_id` | NVARCHAR2(128) | 是 | NULL | 仅 STEP 非空，固定不变 |
| `agent_id` | NVARCHAR2(128) | 否 | 必供 | 该操作实际执行者业务 ID |
| `assignment_version` | BIGINT | 否 | 必供 | 接受首批时绑定的指派代数 |
| `status` | NVARCHAR2(32) | 否 | 必供 | RUNNING/COMPLETED/INTERRUPTED |
| `last_frame_no` | BIGINT | 否 | 0 | 最后已接受原始输入帧序号 |
| `content` | TEXT | 是 | NULL | 归一化累计正文，不含工具及思考 |
| `checkpoint_json` | TEXT（结构化 JSON） | 否 | 必供 | 版本化的解析/组装检查点；不是完整原始帧副本 |
| `input_bytes` | BIGINT | 否 | 0 | 接受帧的规范化 UTF-8 JSON 对象累计字节数 |
| `started_at` | TIMESTAMPTZ | 否 | 必供 | 首次接收时间 |
| `finished_at` | TIMESTAMPTZ | 是 | NULL | 尾帧或强制中断时刻 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [02](workbench-task-redesign.md#tx02) 首次写入）：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-plan",
  "scope": "TASK",
  "step_id": null,
  "agent_id": "close-lead",
  "assignment_version": 1,
  "status": "COMPLETED",
  "last_frame_no": 2,
  "content": "先核差，再登记。",
  "checkpoint_json": {
    "format": 1,
    "inThink": false,
    "pendingText": "",
    "partCount": 1
  },
  "input_bytes": 54,
  "started_at": "2026-11-30T01:02:00Z",
  "finished_at": "2026-11-30T01:02:00Z",
  "creation_date": "2026-11-30T01:02:00Z",
  "last_update_date": "2026-11-30T01:02:00Z"
}
```

### 5.8 fin_ex_wb_task_op_part_t · 展示分段

归一化生成分段时插入，文本续写更新同一序号；完成按 Runs 规则留 ANSWER 快照。步骤页签卡的每次 UPSERT / REMOVE 各追加一个 CARD Part，在 payload_json 内保留步骤 outputSeq、cardId、用途、动作及适用的等待轮次和可见范围。操作行给出步骤和指派代数。撤回标记与 Parts 同期保留，不能随短期回放清理，否则刷新会重新看到旧卡。存储示例见[事务 05](workbench-task-redesign.md#tx05)；原始权限字段不对前端序列化。

**键与读取索引**：PK (task_id,operation_id,part_order)；复合 FK → 操作；顺序读取走主键。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `operation_id` | NVARCHAR2(128) | 否 | 必供 | 父操作 |
| `part_order` | INTEGER | 否 | 必供 | 操作内顺序，从 1 起 |
| `part_type` | NVARCHAR2(32) | 否 | 必供 | 展示段类型，例如 THINKING、ANSWER |
| `source_type` | NVARCHAR2(128) | 是 | NULL | 归一化来源 |
| `content_text` | TEXT | 是 | NULL | 此段可见文本，非整操作累加器 |
| `title` | NVARCHAR2(256) | 是 | NULL | 段标题 |
| `status` | NVARCHAR2(32) | 是 | NULL | 展示状态 |
| `channel` | NVARCHAR2(32) | 是 | NULL | 展示通道 |
| `display_hint` | NVARCHAR2(32) | 是 | NULL | 渲染方式 |
| `visible` | BOOLEAN | 否 | 必供 | 是否可见；仍须执行权限过滤 |
| `payload_json` | TEXT（结构化 JSON） | 否 | 必供 | 该段的展示结构，非原始业务请求 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [02](workbench-task-redesign.md#tx02) 首次写入）：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-plan",
  "part_order": 1,
  "part_type": "ANSWER",
  "source_type": "message.snapshot",
  "content_text": "先核差，再登记。",
  "title": "最终回答",
  "status": "COMPLETED",
  "channel": "answer",
  "display_hint": "hidden",
  "visible": false,
  "payload_json": {
    "content": "先核差，再登记。",
    "serverTimestampMs": 1796000520000
  },
  "creation_date": "2026-11-30T01:02:00Z",
  "last_update_date": "2026-11-30T01:02:00Z"
}
```

### 5.9 fin_ex_wb_task_output_frame_t · 输出批回执与回放

每个接受的输入批插一行，尾帧也是普通批；到期清除回放内容而非删除幂等证据。

**键与读取索引**：PK (task_id,operation_id,first_frame_no)；复合 FK → 操作；索引 (task_id,step_id,last_output_seq)、(task_id,last_feed_seq)、(expires_at)。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `operation_id` | NVARCHAR2(128) | 否 | 必供 | 父操作 |
| `step_id` | NVARCHAR2(128) | 是 | NULL | STEP 所属步骤，TASK 为空 |
| `first_frame_no` | BIGINT | 否 | 必供 | 本批首个原始输入帧 |
| `last_frame_no` | BIGINT | 否 | 必供 | 本批末个原始输入帧 |
| `payload_hash` | NVARCHAR2(64) | 否 | 必供 | 含身份/作用域和帧数组的批指纹 |
| `first_output_seq` | BIGINT | 是 | NULL | 本批首个展示序号；无展示时为 NULL |
| `last_output_seq` | BIGINT | 是 | NULL | 本批末个展示序号；无展示时为 NULL，当前水位仍在 ACK |
| `first_feed_seq` | BIGINT | 是 | NULL | 仅 TASK 有展示时的全任务 topic 起点 |
| `last_feed_seq` | BIGINT | 是 | NULL | 仅 TASK 有展示时的全任务 topic 终点 |
| `ack_json` | TEXT（结构化 JSON） | 否 | 必供 | 当时输入/输出水位；过期后仍可重取 |
| `events_json` | TEXT（结构化 JSON） | 是 | NULL | 归一化展示事件数组；空批 []，过期置 SQL NULL |
| `expires_at` | TIMESTAMPTZ | 否 | 必供 | 回放保留到期时间；不删除正文/Parts |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [02](workbench-task-redesign.md#tx02) 首次写入）：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-plan",
  "step_id": null,
  "first_frame_no": 1,
  "last_frame_no": 2,
  "payload_hash": "f82125a006ac616bdd80bf8e6ec3f158fcdc23dde76aa5c096489792bedeebeb",
  "first_output_seq": 1,
  "last_output_seq": 2,
  "first_feed_seq": 2,
  "last_feed_seq": 3,
  "ack_json": {
    "lastAcceptedFrameNo": "2",
    "lastOutputSeq": "2",
    "lastFeedSeq": "3"
  },
  "events_json": [
    {
      "operationId": "op-plan",
      "outputSeq": "1",
      "type": "message.delta",
      "payload": {
        "sourceType": "domain-agent-content",
        "delta": "先核差，再登记。"
      }
    },
    {
      "operationId": "op-plan",
      "outputSeq": "2",
      "type": "message.completed",
      "payload": {
        "status": "MESSAGE_COMPLETED",
        "sourceType": "domain-agent-end"
      }
    }
  ],
  "expires_at": "2026-12-01T01:02:00Z",
  "creation_date": "2026-11-30T01:02:00Z",
  "last_update_date": "2026-11-30T01:02:00Z"
}
```

### 5.10 fin_ex_wb_task_audit_t · 操作审计

有意义的业务写入和用户控制登记时插入；不按文本帧记日志，不用于恢复 WS。

**键与读取索引**：PK audit_id；FK task_id → 主表；索引 (task_id,creation_date,audit_id)；对用户控制登记行唯一 (task_id,actor_id,source_id)，同键不同动作或内容报冲突，不派第二个 Run。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `audit_id` | NVARCHAR2(64) | 否 | 必供 | 服务端日志 ID |
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `actor_type` | NVARCHAR2(32) | 否 | 必供 | USER/AGENT/PRODUCT |
| `actor_id` | NVARCHAR2(128) | 否 | 必供 | 已核实操作者 |
| `object_type` | NVARCHAR2(32) | 否 | 必供 | TASK/STEP/SESSION 等 |
| `object_id` | NVARCHAR2(128) | 否 | 必供 | 作用对象 ID |
| `action` | NVARCHAR2(128) | 否 | 必供 | 业务动作或批处理类别 |
| `source_id` | NVARCHAR2(128) | 否 | 必供 | 事件号或用户操作请求号 |
| `run_id` | NVARCHAR2(64) | 是 | NULL | 关联真实聊天 Run，后台状态批为空 |
| `outcome` | NVARCHAR2(32) | 否 | 必供 | APPLIED/REQUESTED 等，受理不等于完成 |
| `detail_json` | TEXT（结构化 JSON） | 否 | 必供 | 最小必要说明，不含凭据/私聊内容 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [01](workbench-task-redesign.md#tx01) 首次写入）：

```json
{
  "audit_id": "audit_001",
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "actor_type": "AGENT",
  "actor_id": "close-lead",
  "object_type": "TASK",
  "object_id": "task_0123456789abcdef0123456789abcdef",
  "action": "CREATE",
  "source_id": "close-1130",
  "run_id": null,
  "outcome": "APPLIED",
  "detail_json": {},
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:01:00Z"
}
```

### 5.11 fin_ex_wb_task_schema_t · 语义字典

产品使用扩展字段时，按租户与 appId 发布其类型和语义。普通建单可省略 extensions 或传 {}，无需预置字典。建单时有字典即绑定当时的最新版本。联调模式允许未绑定版本的任务在无字典时保存扩展原值，不建扩展索引。该租户和应用发布字典后，任务下次成功写入非空 extensions 时绑定最新版本。已绑定的任务沿用原版本。

**键与读取索引**：PK (tenant_id,app_id,schema_version)；无任务 FK；按租户、应用和版本精确查询。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `tenant_id` | NVARCHAR2(128) | 否 | 必供 | 授权租户 |
| `app_id` | NVARCHAR2(128) | 否 | 必供 | 发布本版字段字典的应用 ID |
| `schema_version` | NVARCHAR2(128) | 否 | 必供 | 不可变发布号 |
| `definition_json` | TEXT（结构化 JSON） | 否 | 必供 | 字段类型、语义、可筛选/模糊检索/排序能力与展示名 |
| `semantic_doc_ref` | TEXT | 否 | 必供 | 已登记的业务语义说明引用 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [00](workbench-task-redesign.md#tx00) 首次写入）：

```json
{
  "tenant_id": "demo",
  "app_id": "finance",
  "schema_version": "1",
  "definition_json": {
    "currency": {
      "type": "text",
      "label": "币种",
      "filter": true,
      "search": false,
      "sort": true
    }
  },
  "semantic_doc_ref": "catalog:finance/1",
  "creation_date": "2026-11-30T01:00:00Z",
  "last_update_date": "2026-11-30T01:00:00Z"
}
```

### 5.12 fin_ex_wb_task_ext_value_t · 扩展索引投影

建单/变更已登记扩展字段时与主表原值同步写、改或删除；只投影开放查询的字段。

**键与读取索引**：PK (task_id,field_key)；FK task_id → 主表，(tenant_id,app_id,schema_version) 引用语义字典；按 (tenant_id,app_id,field_key,相应类型值,task_id) 建查询索引。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `field_key` | NVARCHAR2(128) | 否 | 必供 | 字典字段键 |
| `tenant_id` | NVARCHAR2(128) | 否 | 必供 | 查询隔离范围 |
| `app_id` | NVARCHAR2(128) | 否 | 必供 | 取自所属任务，与其绑定的字典使用同一应用 ID |
| `schema_version` | NVARCHAR2(128) | 否 | 必供 | 绑定字典版本 |
| `text_value` | NVARCHAR2(300) | 是 | NULL | 文本查询值 |
| `number_value` | NUMERIC | 是 | NULL | 数值查询值 |
| `time_value` | TIMESTAMPTZ | 是 | NULL | 时间查询值 |
| `bool_value` | BOOLEAN | 是 | NULL | 布尔查询值 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [01](workbench-task-redesign.md#tx01) 首次写入）：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "field_key": "currency",
  "tenant_id": "demo",
  "app_id": "finance",
  "schema_version": "1",
  "text_value": "CNY",
  "number_value": null,
  "time_value": null,
  "bool_value": null,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:01:00Z"
}
```

扩展投影的四种类型值恰有一列非 NULL；空/缺失值不建投影行。日期、数字、布尔使用对应类型比较，不做字符串排序。文本模糊检索只开放有对应索引能力的登记字段，不开放任意 JSON 全表搜索。回放清理可按到期时间小批将 events_json 置 NULL；范围、水位、哈希和 ACK 在任务保留期内仍在。操作检查点示例是简单输入的目标逻辑状态；真实编码须含版本，覆盖跨批标签、未完成分段及组装器状态，不能仅序列化最后一帧。

### 5.13 fin_ex_wb_task_human_card_t · 人工卡办理记录

**键与读取索引**：PK (task_id,step_id,wait_event_id,card_id)；UQ (task_id,receipt_id)。按步骤内首个卡片输出序号倒序翻页。

按任务、步骤、等待轮次、cardId 唯一保存。步骤输出事务更新展示快照；状态批接受确认回执时写入办理信息。历史回填依据持久化 CARD Parts，只还原描述及撤回；缺少回执的记录不推断办理结果。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `step_id` | NVARCHAR2(128) | 否 | 必供 | 所属步骤 |
| `wait_event_id` | NVARCHAR2(128) | 否 | 必供 | 本次等待的状态批事件号 |
| `card_id` | NVARCHAR2(128) | 否 | 必供 | 本轮卡片标识 |
| `first_output_seq` | BIGINT | 否 | 必供 | 该实例的首个步骤输出序号，供稳定分页 |
| `first_task_version` | BIGINT | 否 | 必供 | 该实例首帧接受时的任务版本，校验卡片与等待轮次的时间关系 |
| `last_output_seq` | BIGINT | 否 | 必供 | 最近卡片修订的步骤输出序号，含撤回 |
| `assignment_version` | BIGINT | 否 | 必供 | 最近修订时的主责指派代数 |
| `agent_id` | NVARCHAR2(128) | 否 | 必供 | 最近修订的步骤执行者 |
| `task_version` | BIGINT | 否 | 必供 | 最近修订时的任务版本，供换权边界校验 |
| `action` | NVARCHAR2(16) | 否 | 必供 | 最近一次 UPSERT 或 REMOVE |
| `visible_users_json` | TEXT | 否 | 必供 | 卡片受众，读取时核验当前任务成员和卡片受众，办理另验步骤授权 |
| `app_id` | NVARCHAR2(128) | 否 | 必供 | 卡片所属应用 |
| `card_type` | NVARCHAR2(128) | 否 | 必供 | 最近完整描述中的业务卡类型 |
| `title` | NVARCHAR2(256) | 是 | NULL | 最近完整卡面标题 |
| `data_json` | TEXT | 否 | 必供 | Agent 提供的卡片业务展示对象，撤回保留原快照 |
| `receipt_id` | NVARCHAR2(128) | 是 | NULL | 已确认办理回执号，同任务唯一 |
| `receipt_hash` | NVARCHAR2(64) | 是 | NULL | 办理回执规范化内容指纹 |
| `receipt_event_id` | NVARCHAR2(128) | 是 | NULL | 接收回执的状态批事件号 |
| `handled_by` | NVARCHAR2(128) | 是 | NULL | 业务方核实的办理人 ID |
| `handled_at` | TIMESTAMPTZ | 是 | NULL | 业务方核实的办理时间 |
| `result_summary` | NVARCHAR2(1000) | 是 | NULL | 业务方提供的只读结果摘要 |
| `result_data_json` | TEXT（结构化 JSON） | 是 | NULL | 业务方随办理回执提供的可选结构化结果，仅向卡片受众展示 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 该卡实例首次写入时刻 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 最近卡面修订或办理回执的写入时刻 |
| `card_url` | TEXT | 是 | NULL | 最近完整卡面的可选 HTTPS 渲染地址 |

### 5.14 fin_ex_wb_task_card_msg_t · 私聊待办回答

**键与读取索引**：PK (task_id,step_id,wait_event_id,card_id,session_id)；按到期时间扫描，非空消息 ID 唯一。

| 列 | 类型 | 可空 | 默认 | 来源与用途 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 绑定任务 |
| `step_id` | NVARCHAR2(128) | 否 | 必供 | 所属步骤 |
| `wait_event_id` | NVARCHAR2(128) | 否 | 必供 | 等待轮次，复用卡号的新一轮另建回答 |
| `card_id` | NVARCHAR2(128) | 否 | 必供 | 轮次内的卡号 |
| `session_id` | NVARCHAR2(64) | 否 | 必供 | 卡片同步时已绑定且属于受众的私聊 |
| `message_id` | NVARCHAR2(64) | 是 | NULL | 首次投递后固定的 assistant 消息 ID |
| `view_hash` | NVARCHAR2(64) | 是 | NULL | 最近通知的授权卡面指纹，不可见时为空 |
| `deliver_after` | TIMESTAMPTZ | 是 | NULL | 最早投递时间，空表示无需处理 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 关联登记时间 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 最近处理时间 |

前五列联合主键，前四列外键关联人工卡；非空消息 ID 唯一。按到期时间索引扫描。关联与卡片同事务登记，提交后按会话锁、关联行锁的顺序投递，忙会话延迟新增消息。一次等待的一张卡在每个已绑定且有权的私聊中只生成一个 assistant 节点，不创建用户消息或 Run。

投递事务将完整卡面写进 `fin_ex_chat_message_part_t.payload_json`，同时记录消息 ID 与指纹。待办的 `diyCardScene` 等于步骤待办单项（含 `data`），已办理、撤回和未确认关闭后等于对应历史单项（含 `displayData`）。已办回执如有 `resultData`，服务端将其与原表单递归合并后放入单项的 `resultData`。更新不改变消息 ID、Part ID、时间或叶节点。提交后通过用户通知传递 ID；WS 在当前用户权限下查询该回答并发送 `session.card.updated`。

内部物理 Part 用 `source_type=workbench.human.reference` 且无 Run 标识，普通聊天读取屏蔽其私有载荷。本人历史和 WS 读取时按会话归属、成员、卡面受众与当前授权重新校验，向外展示为 `sourceType=diyCardScene` 的可见 CARD。读取时直接从已授权的人工卡和回执组装卡面，不依赖旧 Part 快照或异步投递进度。换轮、撤回、成员移除和交接均重验，不把表单复制到分享、分支或模型记忆。

月结主例在 05 收卡、08 才绑定会话，故该例不回填此表。若 05 前已绑定，登记行例如：

```json
{"task_id":"task_demo","step_id":"s1","wait_event_id":"wait-1","card_id":"invoice","session_id":"session_zhou","message_id":null,"view_hash":null,"deliver_after":"2026-12-24T02:00:00Z","creation_date":"2026-12-24T02:00:00Z","last_update_date":"2026-12-24T02:00:00Z"}
```

### 5.15 fin_ex_wb_task_group_msg_t · 私聊分组摘要回答

**键与读取索引**：PK (task_id,group_id,session_id)；前两列外键关联分组；非空消息 ID 唯一，按到期时间扫描。

| 列 | 类型 | 可空 | 默认 | 来源与用途 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 任务 ID |
| `group_id` | NVARCHAR2(128) | 否 | 必供 | 本任务内的分组 ID |
| `session_id` | NVARCHAR2(64) | 否 | 必供 | 同步时已绑定且属于当前成员的私聊 |
| `message_id` | NVARCHAR2(64) | 是 | NULL | 首次投递生成的 assistant 消息 ID，原位更新时保持不变 |
| `view_hash` | NVARCHAR2(64) | 是 | NULL | 最近投递的标题和卡面指纹；不可见时为空 |
| `deliver_after` | TIMESTAMPTZ | 是 | NULL | 下次可投递时间；空表示已处理 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 首次登记时间 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 最近处理时间 |

仅在明确上报非空分组摘要时为当前已绑定会话登记新关联。按本批最终状态读取成员、标题和摘要。修改标题或清空摘要只刷新已有回答，不创建空消息。与待办共用投递扫描、会话锁、忙会话延后、消息原位更新和提交后通知。分组摘要不写人工卡表，不伪造等待轮次。角色为 assistant，无 Run，内部 Part 为 `workbench.group.reference`，对授权用户展示为只读 `diyCardScene`。卡面含 `taskId`、`stepId`、`taskTitle`、`taskStatus`、`responsibleAgent.name`，任务启动后还含整单的 `elapsedSeconds`。在该任务的当前分组内排除已移除步骤，按 `sort_order`、`step_id` 升序取第一条。没有步骤时保留摘要并返回 `stepId: null`。任务标题、状态或主责变更时刷新已有的分组摘要和人工卡。仅累计时间增长不触发通知。历史和 WS 均重新核对会话归属、任务成员和有效分组，撤权、删除或清空时隐藏旧卡面。

独立示例：已绑定会话收到“正常计税”摘要，投递前的登记行如下：

```json
{"task_id":"task_0123456789abcdef0123456789abcdef","group_id":"tax-normal","session_id":"session_zhou","message_id":null,"view_hash":null,"deliver_after":"2026-12-25T10:38:35Z","creation_date":"2026-12-25T10:38:35Z","last_update_date":"2026-12-25T10:38:35Z"}
```

[原始 67 项字段说明](workbench-task-fields.md) · [需求逐项映射](workbench-task-redesign.md#mapping)
