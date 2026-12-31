# 月结数据流：从建单到登记 J17

> 目标契约示例，不是运行记录。示例源：[详细设计与逐笔账本](workbench-task-redesign.md)。

林会计负责十一月月结，周复核参与。示例应用 finance 登记在 demo。产品指定 close-lead 为初始主责，先规划，再并行核差 s1 和备款 s2。周只在本轮等待中办理在途款；财务产品给出 J17，Agent 才回报工作台。交接给 recon-agent 后由 B 收口。

从请求到展示：Agent 提交原批 → 服务端按 taskId 定位任务，校验新批次的业务指派并提交状态或输出 → 返回该批原始 ACK → 按成员授权回放。任务 topic 用 feedSeq；步骤 topic 用该步 outputSeq；操作的输入帧号按 operationId 单独计数。

| 事务 | 发生了什么 | 已提交任务水位 | s1 水位 | 写行数 |
|---|---|---|---:|---:|
| [00](workbench-task-redesign.md#tx00) | 产品接入：登记语义字典 | 尚无任务 | 0 | 1 |
| [01](workbench-task-redesign.md#tx01) | A 建单：已给计划起止时间，尚无步骤或会话 | V1 / F1 | 0 | 5 |
| [02](workbench-task-redesign.md#tx02) | 无步骤：A 先说明规划，不隐式启动整单 | V1 / F3 | 0 | 4 |
| [03](workbench-task-redesign.md#tx03) | A 建立一个分组、同时启动核差与备款 | V2 / F4 | 0 | 6 |
| [04](workbench-task-redesign.md#tx04) | 核差首批：心跳加可展示过程，仅推一个步骤事件 | V2 / F4 | 1 | 4 |
| [05](workbench-task-redesign.md#tx05) | 核差续批：正文、SaaS 与人工卡同属 s1 输出 | V2 / F4 | 4 | 6 |
| [06](workbench-task-redesign.md#tx06) | 核差尾批：操作完成，步骤仍 RUNNING | V2 / F4 | 5 | 4 |
| [07](workbench-task-redesign.md#tx07) | A 要求周复核处理：只改变 s1；s2 和整单继续运行 | V3 / F5 | 5 | 4 |
| [08](workbench-task-redesign.md#tx08) | 周复核打开自己的讨论会话 | V3 / F5 | 5 | 2 |
| [09](workbench-task-redesign.md#tx09) | 周复核在产品卡片提交，业务系统核实在途款 | V3 / F5 | 5 | 0 |
| [10](workbench-task-redesign.md#tx10) | A 同步恢复 RUNNING，本轮人工入口随之失效 | V4 / F6 | 5 | 4 |
| [11](workbench-task-redesign.md#tx11) | s1 第二次操作：同一步、新 operationId；步骤输出序号不归零 | V4 / F6 | 7 | 4 |
| [12](workbench-task-redesign.md#tx12) | A 显式结束 s1，交接整单给 B | V5 / F7 | 7 | 4 |
| [13](workbench-task-redesign.md#tx13) | B 显式接手 s2，更新执行方而非回写历史操作 | V6 / F8 | 7 | 4 |
| [14](workbench-task-redesign.md#tx14) | B 报告 s2 完成；全部步骤已完成但整单仍 RUNNING | V7 / F9 | 7 | 4 |
| [15](workbench-task-redesign.md#tx15) | B 单独上报整单完成 | V8 / F10 | 7 | 3 |

下列为月结主线的入参、回执、可见事件及本例涉及的 13 张表。收卡时尚无绑定会话，且主线未上报分组摘要，因此两张私聊回答关联表均不写入。示例采用原有步骤状态回调，逐卡办理记录另见[回执协议](workbench-task-redesign.md#human-card-receipt)。[JSON](monthly-close-example.json) 和[离线 HTML](agent-task-dataflow.html)使用同一账本。

### 00 · 产品接入：登记语义字典

**财务产品管理员 → ChatService 运维发布流程** · `接入登记；不是第三个 Agent HTTP 接口`

请求：

```json
{"tenantId":"demo","appId":"finance","schemaVersion":"1","definition":{"currency":{"type":"text","label":"币种","filter":true,"search":false,"sort":true}},"semanticDocRef":"catalog:finance/1"}
```

本例要上报 currency，先验证产品归属、字段类型和索引能力，发布后版本不可原地替换。不使用扩展字段的任务可跳过本步。

事务提交后的回执 · 登记结果（非 HTTP）：

```json
{"publishedVersion":"1"}
```

不产生工作台 topic 消息。

<details>
<summary>数据库行（1 项写入；点击展开全字段）</summary>

**INSERT · `fin_ex_wb_task_schema_t`**

提交后：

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

</details>

### 01 · A 建单：已给计划起止时间，尚无步骤或会话

**Agent A → ChatService** · `POST /v1/internal/tasks`。本例应用 finance 登记在 `demo`。产品在请求体指定业务应用 finance、责任用户和主责 close-lead。

请求：

```json
{"requestId":"close-1130","channel":"AGENT","tenantId":"demo","locale":"zh","appId":"finance","appName":"财务工作台","title":"十一月月结账差复核","status":"PENDING","owner":{"id":"u-lin","name":"林会计"},"creator":{"type":"PRODUCT","id":"finance","name":"财务工作台"},"responsibleAgent":{"id":"close-lead","name":"月结主责"},"executingAgents":[],"participants":[{"id":"u-zhou","name":"周复核"}],"collaboratingAgents":[{"id":"recon-agent","name":"对账助手"}],"agentExecutionStatus":"IDLE","extensions":{"currency":"CNY"},"plannedStart":"2026-11-30T00:00","plannedEnd":"2026-11-30T23:59"}
```

服务端处理：按请求中的 demo 和 finance 查找 currency 的字段定义，记录责任用户和初始主责 Agent。键 `(demo, finance, close-1130)` 首次出现：生成 taskId，同事务插入下方主表行及创建事件；指纹和回执只写事件行。

Agent 明确填写 11 月 30 日北京时间 00:00 开始、23:59 截止。数据库行以 UTC 表示同一时刻：`2026-11-29T16:00:00Z` 和 `2026-11-30T15:59:00Z`；详情以北京时间返回这两个输入分钟。

事务提交后的回执 · 201：

```json
{"taskId":"task_0123456789abcdef0123456789abcdef","status":"PENDING","taskVersion":"1","assignmentVersion":"1","feedSeq":"1"}
```

提交后前端收到的完整事件，按发送顺序：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"1","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"1","changes":[{"type":"task.created","objectId":"task_0123456789abcdef0123456789abcdef"}]}}}
```

<details>
<summary>数据库行（5 项写入；点击展开全字段）</summary>

**INSERT · `fin_ex_wb_task_t`**

提交后：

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

**INSERT · `fin_ex_wb_task_member_t`**

提交后：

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

**INSERT · `fin_ex_wb_task_ext_value_t`**

提交后：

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

**INSERT · `fin_ex_wb_task_event_t`**

提交后：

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

**INSERT · `fin_ex_wb_task_audit_t`**

提交后：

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

</details>

### 02 · 无步骤：A 先说明规划，不隐式启动整单

**Agent A → ChatService** · `POST /v1/internal/tasks/task_0123456789abcdef0123456789abcdef/sync`

请求：

```json
{"kind":"OUTPUT_FRAMES","scope":"TASK","operationId":"op-plan","agentId":"close-lead","assignmentVersion":"1","firstFrameNo":"1","frames":[{"content":"先核差，再登记。"},{"endFlag":true}]}
```

服务端处理：锁内核对当前指派、该步授权、作用域、操作归属、批次哈希、连续输入号及总字节数；原始输入按操作解析。

事务提交后的回执 · 200：

```json
{"lastAcceptedFrameNo":"2","lastOutputSeq":"2","lastFeedSeq":"3"}
```

提交后前端收到的完整事件，按发送顺序：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"2","details":{"event":{"kind":"TASK_OUTPUT","operationId":"op-plan","outputSeq":"1","type":"message.delta","payload":{"sourceType":"domain-agent-content","delta":"先核差，再登记。"}}}}
```

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"3","details":{"event":{"kind":"TASK_OUTPUT","operationId":"op-plan","outputSeq":"2","type":"message.completed","payload":{"status":"MESSAGE_COMPLETED","sourceType":"domain-agent-end"}}}}
```

<details>
<summary>数据库行（4 项写入；点击展开全字段）</summary>

**UPDATE · `fin_ex_wb_task_t`**；变化列：`last_feed_seq`、`last_task_output_seq`、`last_update_date`

提交前：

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

提交后：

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
  "last_feed_seq": 3,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:02:00Z"
}
```

**INSERT · `fin_ex_wb_task_operation_t`**

提交后：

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

**INSERT · `fin_ex_wb_task_op_part_t`**

提交后：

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

**INSERT · `fin_ex_wb_task_output_frame_t`**

提交后：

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

</details>

### 03 · A 建立一个分组、同时启动核差与备款

**Agent 月结主责（close-lead）→ ChatService** · `POST /v1/internal/tasks/task_0123456789abcdef0123456789abcdef/sync`

请求：

```json
{"kind":"STATE_CHANGE","eventId":"plan-1","agentId":"close-lead","assignmentVersion":"1","expectedTaskVersion":"1","changes":[{"type":"task.updated","data":{"status":"RUNNING","executingAgents":[{"id":"close-lead","name":"月结主责"}],"agentExecutionStatus":"BUSY"}},{"type":"group.upsert","data":{"groupId":"g1","title":"复核","sortOrder":1}},{"type":"step.upsert","data":{"stepId":"s1","groupId":"g1","title":"核差","sortOrder":1,"status":"RUNNING","executingAgents":[{"id":"close-lead","name":"月结主责"}],"plannedStart":"2026-11-30T09:03","plannedEnd":"2026-11-30T09:59"}},{"type":"step.upsert","data":{"stepId":"s2","groupId":"g1","title":"备款","sortOrder":2,"status":"RUNNING","executingAgents":[{"id":"close-lead","name":"月结主责"}]}}]}
```

服务端处理：先按 taskId 锁定任务，再按 `(task_0123456789abcdef0123456789abcdef, plan-1)` 查事件。首次接受时同批校验分组、步骤和指派，建立计划与两个启动时刻，只分配一次整单版本。同租户原批重发时返回下面同一 ACK，不再建组或启动步骤。

核差步骤 s1 明确上报北京时间 09:03 开始、09:59 截止；09:07 查询时还剩 52 分钟（3120 秒），详情展示 09:03 和 09:59。备款步骤 s2 未上报计划时间，起止两列均为 NULL，不影响实际启动。

事务提交后的回执 · 200：

```json
{"eventId":"plan-1","taskVersion":"2","assignmentVersion":"1","feedSeq":"4"}
```

提交后前端收到的完整事件，按发送顺序：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"4","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"2","changes":[{"type":"task.updated","objectId":"task_0123456789abcdef0123456789abcdef","data":{"status":"RUNNING"},"refresh":true},{"type":"group.upsert","objectId":"g1","data":{"groupId":"g1","title":"复核","sortOrder":1}},{"type":"step.upsert","objectId":"s1","data":{"groupId":"g1","title":"核差","sortOrder":1,"status":"RUNNING"},"refresh":true},{"type":"step.upsert","objectId":"s2","data":{"groupId":"g1","title":"备款","sortOrder":2,"status":"RUNNING"},"refresh":true}]}}}
```

<details>
<summary>数据库行（6 项写入；点击展开全字段）</summary>

**INSERT · `fin_ex_wb_task_group_t`**

提交后：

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

**INSERT · `fin_ex_wb_task_step_t`**

提交后：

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

**INSERT · `fin_ex_wb_task_step_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "step_id": "s2",
  "group_id": "g1",
  "title": "备款",
  "description": null,
  "sort_order": 2,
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
  "plan_start_at": null,
  "plan_end_at": null,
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

**UPDATE · `fin_ex_wb_task_t`**；变化列：`status`、`agent_execution_status`、`executing_agents_json`、`started_at`、`task_version`、`last_feed_seq`、`last_update_date`

提交前：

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
  "last_feed_seq": 3,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:02:00Z"
}
```

提交后：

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
  "status": "RUNNING",
  "status_description": null,
  "progress_summary": null,
  "responsible_agent_id": "close-lead",
  "responsible_agent_name": "月结主责",
  "agent_execution_status": "BUSY",
  "tags_json": [],
  "executing_agents_json": [
    {
      "id": "close-lead",
      "name": "月结主责"
    }
  ],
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
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "deleted_at": null,
  "task_version": 2,
  "assignment_version": 1,
  "last_feed_seq": 4,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:03:00Z"
}
```

**INSERT · `fin_ex_wb_task_event_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "task_version": 2,
  "feed_seq": 4,
  "source_event_id": "plan-1",
  "payload_hash": "0683e820fc2d64cf9f468f2f6cade41eafb0bf0a84f75e4d1bc0a30b4d91104b",
  "changes_json": [
    {
      "type": "task.updated",
      "objectId": "task_0123456789abcdef0123456789abcdef",
      "data": {
        "status": "RUNNING"
      },
      "refresh": true
    },
    {
      "type": "group.upsert",
      "objectId": "g1",
      "data": {
        "groupId": "g1",
        "title": "复核",
        "sortOrder": 1
      }
    },
    {
      "type": "step.upsert",
      "objectId": "s1",
      "data": {
        "groupId": "g1",
        "title": "核差",
        "sortOrder": 1,
        "status": "RUNNING"
      },
      "refresh": true
    },
    {
      "type": "step.upsert",
      "objectId": "s2",
      "data": {
        "groupId": "g1",
        "title": "备款",
        "sortOrder": 2,
        "status": "RUNNING"
      },
      "refresh": true
    }
  ],
  "ack_json": {
    "eventId": "plan-1",
    "taskVersion": "2",
    "assignmentVersion": "1",
    "feedSeq": "4"
  },
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:03:00Z"
}
```

**INSERT · `fin_ex_wb_task_audit_t`**

提交后：

```json
{
  "audit_id": "audit_003",
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "actor_type": "AGENT",
  "actor_id": "close-lead",
  "object_type": "TASK",
  "object_id": "task_0123456789abcdef0123456789abcdef",
  "action": "APPLY_CHANGES",
  "source_id": "plan-1",
  "run_id": null,
  "outcome": "APPLIED",
  "detail_json": {
    "count": 4
  },
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:03:00Z"
}
```

</details>

### 04 · 核差首批：心跳加可展示过程，仅推一个步骤事件

**Agent A → ChatService** · `POST /v1/internal/tasks/task_0123456789abcdef0123456789abcdef/sync`

请求：

```json
{"kind":"OUTPUT_FRAMES","scope":"STEP","stepId":"s1","operationId":"op-check","agentId":"close-lead","assignmentVersion":"1","firstFrameNo":"1","frames":[{"type":"heartbeat"},{"type":"think","thinkTitle":"核对两份账表"}]}
```

服务端处理：锁内核对当前指派、该步授权、作用域、操作归属、批次哈希、连续输入号及总字节数；原始输入按操作解析。

事务提交后的回执 · 200：

```json
{"lastAcceptedFrameNo":"2","lastOutputSeq":"1"}
```

提交后前端收到的完整事件，按发送顺序：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","offset":"1","details":{"event":{"kind":"STEP_OUTPUT","operationId":"op-check","outputSeq":"1","type":"runtime.thinking","payload":{"source":"domain-agent","sourceType":"think","type":"think","thinkTitle":"核对两份账表"}}}}
```

<details>
<summary>数据库行（4 项写入；点击展开全字段）</summary>

**UPDATE · `fin_ex_wb_task_step_t`**；变化列：`last_output_seq`、`last_update_date`

提交前：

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

提交后：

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
  "last_output_seq": 1,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:04:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

**INSERT · `fin_ex_wb_task_operation_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-check",
  "scope": "STEP",
  "step_id": "s1",
  "agent_id": "close-lead",
  "assignment_version": 1,
  "status": "RUNNING",
  "last_frame_no": 2,
  "content": null,
  "checkpoint_json": {
    "format": 1,
    "inThink": false,
    "pendingText": "",
    "partCount": 1
  },
  "input_bytes": 70,
  "started_at": "2026-11-30T01:04:00Z",
  "finished_at": null,
  "creation_date": "2026-11-30T01:04:00Z",
  "last_update_date": "2026-11-30T01:04:00Z"
}
```

**INSERT · `fin_ex_wb_task_op_part_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-check",
  "part_order": 1,
  "part_type": "THINKING",
  "source_type": "think",
  "content_text": "核对两份账表",
  "title": "思考过程",
  "status": "STREAMING",
  "channel": "thinking",
  "display_hint": "collapsible",
  "visible": true,
  "payload_json": {
    "source": "domain-agent",
    "sourceType": "think",
    "type": "think",
    "thinkTitle": "核对两份账表",
    "serverTimestampMs": 1796000640000
  },
  "creation_date": "2026-11-30T01:04:00Z",
  "last_update_date": "2026-11-30T01:04:00Z"
}
```

**INSERT · `fin_ex_wb_task_output_frame_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-check",
  "step_id": "s1",
  "first_frame_no": 1,
  "last_frame_no": 2,
  "payload_hash": "056d3f295e00e1639be6ce90e7ad323179f6d4922e78a470a61694a120ff6ccc",
  "first_output_seq": 1,
  "last_output_seq": 1,
  "first_feed_seq": null,
  "last_feed_seq": null,
  "ack_json": {
    "lastAcceptedFrameNo": "2",
    "lastOutputSeq": "1"
  },
  "events_json": [
    {
      "operationId": "op-check",
      "outputSeq": "1",
      "type": "runtime.thinking",
      "payload": {
        "source": "domain-agent",
        "sourceType": "think",
        "type": "think",
        "thinkTitle": "核对两份账表"
      }
    }
  ],
  "expires_at": "2026-12-01T01:04:00Z",
  "creation_date": "2026-11-30T01:04:00Z",
  "last_update_date": "2026-11-30T01:04:00Z"
}
```

</details>

### 05 · 核差续批：正文、SaaS 与人工卡同属 s1 输出

**Agent A → ChatService** · `POST /v1/internal/tasks/task_0123456789abcdef0123456789abcdef/sync`

请求：

```json
{"kind":"OUTPUT_FRAMES","scope":"STEP","stepId":"s1","operationId":"op-check","agentId":"close-lead","assignmentVersion":"1","firstFrameNo":"3","frames":[{"content":"差额 1,200 元。"},{"type":"workbench.step_card","cardId":"case-page","purpose":"SAAS","action":"UPSERT","appId":"finance","url":"https://finance.example.invalid/cases/17"},{"type":"workbench.step_card","cardId":"transit-17","purpose":"HUMAN","action":"UPSERT","appId":"finance","cardType":"transit-review","data":{"caseRef":"case-17"},"waitEventId":"wait-1","visibleUserIds":["u-zhou"]}]}
```

服务端处理：锁内核对当前指派、该步授权、作用域、操作归属、批次哈希、连续输入号及总字节数；原始输入按操作解析。

事务提交后的回执 · 200：

```json
{"lastAcceptedFrameNo":"5","lastOutputSeq":"4"}
```

提交后周复核在 s1 topic 收到以下三条事件。此时仍是 RUNNING，可看 SaaS，不能办理。林会计也是成员，前两条相同，但第 4 号位置只收到 §4 的无内容刷新提示，不能看到周的表单：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","offset":"2","details":{"event":{"kind":"STEP_OUTPUT","operationId":"op-check","outputSeq":"2","type":"message.delta","payload":{"sourceType":"domain-agent-content","delta":"差额 1,200 元。"}}}}
```

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","offset":"3","details":{"event":{"kind":"STEP_OUTPUT","operationId":"op-check","outputSeq":"3","type":"runtime.card","payload":{"source":"domain-agent","sourceType":"workbench.step_card","cardId":"case-page","purpose":"SAAS","action":"UPSERT","appId":"finance","url":"https://finance.example.invalid/cases/17"}}}}
```

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","offset":"4","details":{"event":{"kind":"STEP_OUTPUT","operationId":"op-check","outputSeq":"4","type":"runtime.card","payload":{"source":"domain-agent","sourceType":"workbench.step_card","cardId":"transit-17","purpose":"HUMAN","action":"UPSERT","appId":"finance","cardType":"transit-review","data":{"caseRef":"case-17"},"waitEventId":"wait-1"}}}}
```

<details>
<summary>数据库行（6 项写入；点击展开全字段）</summary>

**UPDATE · `fin_ex_wb_task_step_t`**；变化列：`last_output_seq`、`last_update_date`

提交前：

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
  "last_output_seq": 1,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:04:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

提交后：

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
  "last_output_seq": 4,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:05:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

**UPDATE · `fin_ex_wb_task_operation_t`**；变化列：`last_frame_no`、`content`、`checkpoint_json`、`input_bytes`、`last_update_date`

提交前：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-check",
  "scope": "STEP",
  "step_id": "s1",
  "agent_id": "close-lead",
  "assignment_version": 1,
  "status": "RUNNING",
  "last_frame_no": 2,
  "content": null,
  "checkpoint_json": {
    "format": 1,
    "inThink": false,
    "pendingText": "",
    "partCount": 1
  },
  "input_bytes": 70,
  "started_at": "2026-11-30T01:04:00Z",
  "finished_at": null,
  "creation_date": "2026-11-30T01:04:00Z",
  "last_update_date": "2026-11-30T01:04:00Z"
}
```

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-check",
  "scope": "STEP",
  "step_id": "s1",
  "agent_id": "close-lead",
  "assignment_version": 1,
  "status": "RUNNING",
  "last_frame_no": 5,
  "content": "差额 1,200 元。",
  "checkpoint_json": {
    "format": 1,
    "inThink": false,
    "pendingText": "",
    "partCount": 3
  },
  "input_bytes": 470,
  "started_at": "2026-11-30T01:04:00Z",
  "finished_at": null,
  "creation_date": "2026-11-30T01:04:00Z",
  "last_update_date": "2026-11-30T01:05:00Z"
}
```

**INSERT · `fin_ex_wb_task_op_part_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-check",
  "part_order": 2,
  "part_type": "CARD",
  "source_type": "workbench.step_card",
  "content_text": null,
  "title": "账差明细",
  "status": "COMPLETED",
  "channel": "card",
  "display_hint": "card",
  "visible": true,
  "payload_json": {
    "source": "domain-agent",
    "sourceType": "workbench.step_card",
    "cardId": "case-page",
    "purpose": "SAAS",
    "action": "UPSERT",
    "appId": "finance",
    "url": "https://finance.example.invalid/cases/17",
    "outputSeq": "3"
  },
  "creation_date": "2026-11-30T01:05:00Z",
  "last_update_date": "2026-11-30T01:05:00Z"
}
```

**INSERT · `fin_ex_wb_task_op_part_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-check",
  "part_order": 3,
  "part_type": "CARD",
  "source_type": "workbench.step_card",
  "content_text": null,
  "title": "在途款复核",
  "status": "COMPLETED",
  "channel": "card",
  "display_hint": "card",
  "visible": true,
  "payload_json": {
    "source": "domain-agent",
    "sourceType": "workbench.step_card",
    "cardId": "transit-17",
    "purpose": "HUMAN",
    "action": "UPSERT",
    "appId": "finance",
    "cardType": "transit-review",
    "data": {
      "caseRef": "case-17"
    },
    "waitEventId": "wait-1",
    "visibleUserIds": [
      "u-zhou"
    ],
    "outputSeq": "4"
  },
  "creation_date": "2026-11-30T01:05:00Z",
  "last_update_date": "2026-11-30T01:05:00Z"
}
```

**INSERT · `fin_ex_wb_task_human_card_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "step_id": "s1",
  "wait_event_id": "wait-1",
  "card_id": "transit-17",
  "first_output_seq": 4,
  "first_task_version": 2,
  "last_output_seq": 4,
  "assignment_version": 1,
  "agent_id": "close-lead",
  "task_version": 2,
  "action": "UPSERT",
  "visible_users_json": [
    "u-zhou"
  ],
  "app_id": "finance",
  "card_type": "transit-review",
  "title": null,
  "data_json": {
    "caseRef": "case-17"
  },
  "receipt_id": null,
  "receipt_hash": null,
  "receipt_event_id": null,
  "handled_by": null,
  "handled_at": null,
  "result_summary": null,
  "result_data_json": null,
  "creation_date": "2026-11-30T01:05:00Z",
  "last_update_date": "2026-11-30T01:05:00Z",
  "card_url": null
}
```

**INSERT · `fin_ex_wb_task_output_frame_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-check",
  "step_id": "s1",
  "first_frame_no": 3,
  "last_frame_no": 5,
  "payload_hash": "d62306c0628736bd8e2d3f7250e25d1ae043ffd362c0dd624cce7832a02c82a1",
  "first_output_seq": 2,
  "last_output_seq": 4,
  "first_feed_seq": null,
  "last_feed_seq": null,
  "ack_json": {
    "lastAcceptedFrameNo": "5",
    "lastOutputSeq": "4"
  },
  "events_json": [
    {
      "operationId": "op-check",
      "outputSeq": "2",
      "type": "message.delta",
      "payload": {
        "sourceType": "domain-agent-content",
        "delta": "差额 1,200 元。"
      }
    },
    {
      "operationId": "op-check",
      "outputSeq": "3",
      "type": "runtime.card",
      "payload": {
        "source": "domain-agent",
        "sourceType": "workbench.step_card",
        "cardId": "case-page",
        "purpose": "SAAS",
        "action": "UPSERT",
        "appId": "finance",
        "url": "https://finance.example.invalid/cases/17"
      }
    },
    {
      "operationId": "op-check",
      "outputSeq": "4",
      "type": "runtime.card",
      "payload": {
        "source": "domain-agent",
        "sourceType": "workbench.step_card",
        "cardId": "transit-17",
        "purpose": "HUMAN",
        "action": "UPSERT",
        "appId": "finance",
        "cardType": "transit-review",
        "data": {
          "caseRef": "case-17"
        },
        "waitEventId": "wait-1",
        "visibleUserIds": [
          "u-zhou"
        ]
      }
    }
  ],
  "expires_at": "2026-12-01T01:05:00Z",
  "creation_date": "2026-11-30T01:05:00Z",
  "last_update_date": "2026-11-30T01:05:00Z"
}
```

</details>

### 06 · 核差尾批：操作完成，步骤仍 RUNNING

**Agent A → ChatService** · `POST /v1/internal/tasks/task_0123456789abcdef0123456789abcdef/sync`

请求：

```json
{"kind":"OUTPUT_FRAMES","scope":"STEP","stepId":"s1","operationId":"op-check","agentId":"close-lead","assignmentVersion":"1","firstFrameNo":"6","frames":[{"endFlag":true}]}
```

服务端处理：锁内核对当前指派、该步授权、作用域、操作归属、批次哈希、连续输入号及总字节数；原始输入按操作解析。

事务提交后的回执 · 200：

```json
{"lastAcceptedFrameNo":"6","lastOutputSeq":"5"}
```

提交后前端收到的完整事件，按发送顺序：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","offset":"5","details":{"event":{"kind":"STEP_OUTPUT","operationId":"op-check","outputSeq":"5","type":"message.completed","payload":{"status":"MESSAGE_COMPLETED","sourceType":"domain-agent-end"}}}}
```

<details>
<summary>数据库行（4 项写入；点击展开全字段）</summary>

**UPDATE · `fin_ex_wb_task_step_t`**；变化列：`last_output_seq`、`last_update_date`

提交前：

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
  "last_output_seq": 4,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:05:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

提交后：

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
  "last_output_seq": 5,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:06:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

**UPDATE · `fin_ex_wb_task_operation_t`**；变化列：`status`、`last_frame_no`、`checkpoint_json`、`input_bytes`、`finished_at`、`last_update_date`

提交前：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-check",
  "scope": "STEP",
  "step_id": "s1",
  "agent_id": "close-lead",
  "assignment_version": 1,
  "status": "RUNNING",
  "last_frame_no": 5,
  "content": "差额 1,200 元。",
  "checkpoint_json": {
    "format": 1,
    "inThink": false,
    "pendingText": "",
    "partCount": 3
  },
  "input_bytes": 470,
  "started_at": "2026-11-30T01:04:00Z",
  "finished_at": null,
  "creation_date": "2026-11-30T01:04:00Z",
  "last_update_date": "2026-11-30T01:05:00Z"
}
```

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-check",
  "scope": "STEP",
  "step_id": "s1",
  "agent_id": "close-lead",
  "assignment_version": 1,
  "status": "COMPLETED",
  "last_frame_no": 6,
  "content": "差额 1,200 元。",
  "checkpoint_json": {
    "format": 1,
    "inThink": false,
    "pendingText": "",
    "partCount": 4
  },
  "input_bytes": 486,
  "started_at": "2026-11-30T01:04:00Z",
  "finished_at": "2026-11-30T01:06:00Z",
  "creation_date": "2026-11-30T01:04:00Z",
  "last_update_date": "2026-11-30T01:06:00Z"
}
```

**INSERT · `fin_ex_wb_task_op_part_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-check",
  "part_order": 4,
  "part_type": "ANSWER",
  "source_type": "message.snapshot",
  "content_text": "差额 1,200 元。",
  "title": "最终回答",
  "status": "COMPLETED",
  "channel": "answer",
  "display_hint": "hidden",
  "visible": false,
  "payload_json": {
    "content": "差额 1,200 元。",
    "serverTimestampMs": 1796000760000
  },
  "creation_date": "2026-11-30T01:06:00Z",
  "last_update_date": "2026-11-30T01:06:00Z"
}
```

**INSERT · `fin_ex_wb_task_output_frame_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-check",
  "step_id": "s1",
  "first_frame_no": 6,
  "last_frame_no": 6,
  "payload_hash": "543c4c29d031512162b9ae3ba976a35b2681c08feb4a596d652cbb244721799f",
  "first_output_seq": 5,
  "last_output_seq": 5,
  "first_feed_seq": null,
  "last_feed_seq": null,
  "ack_json": {
    "lastAcceptedFrameNo": "6",
    "lastOutputSeq": "5"
  },
  "events_json": [
    {
      "operationId": "op-check",
      "outputSeq": "5",
      "type": "message.completed",
      "payload": {
        "status": "MESSAGE_COMPLETED",
        "sourceType": "domain-agent-end"
      }
    }
  ],
  "expires_at": "2026-12-01T01:06:00Z",
  "creation_date": "2026-11-30T01:06:00Z",
  "last_update_date": "2026-11-30T01:06:00Z"
}
```

</details>

### 07 · A 要求周复核处理：只改变 s1；s2 和整单继续运行

**Agent 月结主责（close-lead）→ ChatService** · `POST /v1/internal/tasks/task_0123456789abcdef0123456789abcdef/sync`

请求：

```json
{"kind":"STATE_CHANGE","eventId":"wait-1","agentId":"close-lead","assignmentVersion":"1","expectedTaskVersion":"2","changes":[{"type":"step.updated","data":{"stepId":"s1","status":"WAITING_HUMAN"}}]}
```

服务端处理：只提交 s1 进入 WAITING_HUMAN。任务 topic 广播状态，不含卡片；打开 s1 的周复核重新读取步骤过程，发现 wait-1 与先前卡片匹配后才可办理。未获卡片授权的成员只看到步骤待人工。

事务提交后的回执 · 200：

```json
{"eventId":"wait-1","taskVersion":"3","assignmentVersion":"1","feedSeq":"5"}
```

提交后前端收到的完整事件，按发送顺序：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"5","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"3","changes":[{"type":"step.updated","objectId":"s1","data":{"status":"WAITING_HUMAN","waitEventId":"wait-1"}}]}}}
```

<details>
<summary>数据库行（4 项写入；点击展开全字段）</summary>

**UPDATE · `fin_ex_wb_task_step_t`**；变化列：`status`、`step_version`、`last_update_date`

提交前：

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
  "last_output_seq": 5,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:06:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "step_id": "s1",
  "group_id": "g1",
  "title": "核差",
  "description": null,
  "sort_order": 1,
  "status": "WAITING_HUMAN",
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
  "step_version": 2,
  "last_output_seq": 5,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:07:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

**UPDATE · `fin_ex_wb_task_t`**；变化列：`task_version`、`last_feed_seq`、`last_update_date`

提交前：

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
  "status": "RUNNING",
  "status_description": null,
  "progress_summary": null,
  "responsible_agent_id": "close-lead",
  "responsible_agent_name": "月结主责",
  "agent_execution_status": "BUSY",
  "tags_json": [],
  "executing_agents_json": [
    {
      "id": "close-lead",
      "name": "月结主责"
    }
  ],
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
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "deleted_at": null,
  "task_version": 2,
  "assignment_version": 1,
  "last_feed_seq": 4,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:03:00Z"
}
```

提交后：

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
  "status": "RUNNING",
  "status_description": null,
  "progress_summary": null,
  "responsible_agent_id": "close-lead",
  "responsible_agent_name": "月结主责",
  "agent_execution_status": "BUSY",
  "tags_json": [],
  "executing_agents_json": [
    {
      "id": "close-lead",
      "name": "月结主责"
    }
  ],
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
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "deleted_at": null,
  "task_version": 3,
  "assignment_version": 1,
  "last_feed_seq": 5,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:07:00Z"
}
```

**INSERT · `fin_ex_wb_task_event_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "task_version": 3,
  "feed_seq": 5,
  "source_event_id": "wait-1",
  "payload_hash": "ea956fb0b1e92d0f06ed64d623a9a3ada964b9607b141f367176556a1db3c09e",
  "changes_json": [
    {
      "type": "step.updated",
      "objectId": "s1",
      "data": {
        "status": "WAITING_HUMAN",
        "waitEventId": "wait-1"
      }
    }
  ],
  "ack_json": {
    "eventId": "wait-1",
    "taskVersion": "3",
    "assignmentVersion": "1",
    "feedSeq": "5"
  },
  "creation_date": "2026-11-30T01:07:00Z",
  "last_update_date": "2026-11-30T01:07:00Z"
}
```

**INSERT · `fin_ex_wb_task_audit_t`**

提交后：

```json
{
  "audit_id": "audit_007",
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "actor_type": "AGENT",
  "actor_id": "close-lead",
  "object_type": "TASK",
  "object_id": "task_0123456789abcdef0123456789abcdef",
  "action": "APPLY_CHANGES",
  "source_id": "wait-1",
  "run_id": null,
  "outcome": "APPLIED",
  "detail_json": {
    "count": 1
  },
  "creation_date": "2026-11-30T01:07:00Z",
  "last_update_date": "2026-11-30T01:07:00Z"
}
```

</details>

### 08 · 周复核打开自己的讨论会话

**前端（周）→ ChatService** · `POST /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/sessions`

请求：

```json
{"requestId":"open-zhou-1"}
```

服务端处理：从登录态取用户，核验任务成员；先查同键，未打开才委托聊天会话用例在同一事务创建。

事务提交后的回执 · 201：

```json
{"sessionId":"session_00000000000000000000000000000031","taskId":"task_0123456789abcdef0123456789abcdef","relationType":"PERSONAL"}
```

同事务另有真实聊天会话插入（归属既有聊天域）。不创建聊天消息或任务版本。

不产生工作台 topic 消息。

<details>
<summary>数据库行（2 项写入；点击展开全字段）</summary>

**INSERT · `fin_ex_wb_task_session_t`**

提交后：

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

**INSERT · `fin_ex_wb_task_audit_t`**

提交后：

```json
{
  "audit_id": "audit_008",
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "actor_type": "USER",
  "actor_id": "u-zhou",
  "object_type": "SESSION",
  "object_id": "session_00000000000000000000000000000031",
  "action": "OPEN_SESSION",
  "source_id": "open-zhou-1",
  "run_id": null,
  "outcome": "APPLIED",
  "detail_json": {},
  "creation_date": "2026-11-30T01:08:00Z",
  "last_update_date": "2026-11-30T01:08:00Z"
}
```

</details>

### 09 · 周复核在产品卡片提交，业务系统核实在途款

**业务前端 → 财务产品** · `接入方业务操作，不是 ChatService 接口`

请求：

```json
{"caseRef":"case-17","decision":"REGISTER_IN_TRANSIT","requestId":"form-17"}
```

服务端处理：由财务产品校验办理权限、附件与重复提交；结果未回报前 s1 仍需人工。

事务提交后的回执 · 产品示意回执，真实契约待联调：

```json
{"receiptId":"J17","accepted":true}
```

不产生工作台 topic 消息。

**ChatService 不写表**（产品自己的业务流水不属于工作台库）。

### 10 · A 同步恢复 RUNNING，本轮人工入口随之失效

**Agent 月结主责（close-lead）→ ChatService** · `POST /v1/internal/tasks/task_0123456789abcdef0123456789abcdef/sync`

请求：

```json
{"kind":"STATE_CHANGE","eventId":"resume-1","agentId":"close-lead","assignmentVersion":"1","expectedTaskVersion":"3","changes":[{"type":"step.updated","data":{"stepId":"s1","status":"RUNNING","statusDescription":"已确认，登记号 J17"}}]}
```

服务端处理：此事务不写、不删 CARD Part；离开 wait-1 后关闭办理入口。同一张卡不因将来再次进入待人工而复活；SaaS 页签仍可用。只保存可共享回执摘要；私有表单答案、附件不进入状态事件、操作正文或其他成员私聊。

事务提交后的回执 · 200：

```json
{"eventId":"resume-1","taskVersion":"4","assignmentVersion":"1","feedSeq":"6"}
```

提交后前端收到的完整事件，按发送顺序：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"6","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"4","changes":[{"type":"step.updated","objectId":"s1","data":{"status":"RUNNING"},"refresh":true}]}}}
```

<details>
<summary>数据库行（4 项写入；点击展开全字段）</summary>

**UPDATE · `fin_ex_wb_task_step_t`**；变化列：`status`、`status_description`、`step_version`、`last_update_date`

提交前：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "step_id": "s1",
  "group_id": "g1",
  "title": "核差",
  "description": null,
  "sort_order": 1,
  "status": "WAITING_HUMAN",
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
  "step_version": 2,
  "last_output_seq": 5,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:07:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "step_id": "s1",
  "group_id": "g1",
  "title": "核差",
  "description": null,
  "sort_order": 1,
  "status": "RUNNING",
  "status_description": "已确认，登记号 J17",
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
  "step_version": 3,
  "last_output_seq": 5,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:10:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

**UPDATE · `fin_ex_wb_task_t`**；变化列：`task_version`、`last_feed_seq`、`last_update_date`

提交前：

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
  "status": "RUNNING",
  "status_description": null,
  "progress_summary": null,
  "responsible_agent_id": "close-lead",
  "responsible_agent_name": "月结主责",
  "agent_execution_status": "BUSY",
  "tags_json": [],
  "executing_agents_json": [
    {
      "id": "close-lead",
      "name": "月结主责"
    }
  ],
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
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "deleted_at": null,
  "task_version": 3,
  "assignment_version": 1,
  "last_feed_seq": 5,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:07:00Z"
}
```

提交后：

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
  "status": "RUNNING",
  "status_description": null,
  "progress_summary": null,
  "responsible_agent_id": "close-lead",
  "responsible_agent_name": "月结主责",
  "agent_execution_status": "BUSY",
  "tags_json": [],
  "executing_agents_json": [
    {
      "id": "close-lead",
      "name": "月结主责"
    }
  ],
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
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "deleted_at": null,
  "task_version": 4,
  "assignment_version": 1,
  "last_feed_seq": 6,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:10:00Z"
}
```

**INSERT · `fin_ex_wb_task_event_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "task_version": 4,
  "feed_seq": 6,
  "source_event_id": "resume-1",
  "payload_hash": "01860dcea5235daf88530aaa26a26592699d6b708c45475a2b0b51648e60fc2f",
  "changes_json": [
    {
      "type": "step.updated",
      "objectId": "s1",
      "data": {
        "status": "RUNNING"
      },
      "refresh": true
    }
  ],
  "ack_json": {
    "eventId": "resume-1",
    "taskVersion": "4",
    "assignmentVersion": "1",
    "feedSeq": "6"
  },
  "creation_date": "2026-11-30T01:10:00Z",
  "last_update_date": "2026-11-30T01:10:00Z"
}
```

**INSERT · `fin_ex_wb_task_audit_t`**

提交后：

```json
{
  "audit_id": "audit_010",
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "actor_type": "AGENT",
  "actor_id": "close-lead",
  "object_type": "TASK",
  "object_id": "task_0123456789abcdef0123456789abcdef",
  "action": "APPLY_CHANGES",
  "source_id": "resume-1",
  "run_id": null,
  "outcome": "APPLIED",
  "detail_json": {
    "count": 1
  },
  "creation_date": "2026-11-30T01:10:00Z",
  "last_update_date": "2026-11-30T01:10:00Z"
}
```

</details>

### 11 · s1 第二次操作：同一步、新 operationId；步骤输出序号不归零

**Agent A → ChatService** · `POST /v1/internal/tasks/task_0123456789abcdef0123456789abcdef/sync`

请求：

```json
{"kind":"OUTPUT_FRAMES","scope":"STEP","stepId":"s1","operationId":"op-post","agentId":"close-lead","assignmentVersion":"1","firstFrameNo":"1","frames":[{"content":"已登记在途款 J17。"},{"endFlag":true}]}
```

服务端处理：锁内核对当前指派、该步授权、作用域、操作归属、批次哈希、连续输入号及总字节数；原始输入按操作解析。

事务提交后的回执 · 200：

```json
{"lastAcceptedFrameNo":"2","lastOutputSeq":"7"}
```

提交后前端收到的完整事件，按发送顺序：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","offset":"6","details":{"event":{"kind":"STEP_OUTPUT","operationId":"op-post","outputSeq":"6","type":"message.delta","payload":{"sourceType":"domain-agent-content","delta":"已登记在途款 J17。"}}}}
```

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","offset":"7","details":{"event":{"kind":"STEP_OUTPUT","operationId":"op-post","outputSeq":"7","type":"message.completed","payload":{"status":"MESSAGE_COMPLETED","sourceType":"domain-agent-end"}}}}
```

<details>
<summary>数据库行（4 项写入；点击展开全字段）</summary>

**UPDATE · `fin_ex_wb_task_step_t`**；变化列：`last_output_seq`、`last_update_date`

提交前：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "step_id": "s1",
  "group_id": "g1",
  "title": "核差",
  "description": null,
  "sort_order": 1,
  "status": "RUNNING",
  "status_description": "已确认，登记号 J17",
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
  "step_version": 3,
  "last_output_seq": 5,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:10:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "step_id": "s1",
  "group_id": "g1",
  "title": "核差",
  "description": null,
  "sort_order": 1,
  "status": "RUNNING",
  "status_description": "已确认，登记号 J17",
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
  "step_version": 3,
  "last_output_seq": 7,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:11:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

**INSERT · `fin_ex_wb_task_operation_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-post",
  "scope": "STEP",
  "step_id": "s1",
  "agent_id": "close-lead",
  "assignment_version": 1,
  "status": "COMPLETED",
  "last_frame_no": 2,
  "content": "已登记在途款 J17。",
  "checkpoint_json": {
    "format": 1,
    "inThink": false,
    "pendingText": "",
    "partCount": 1
  },
  "input_bytes": 55,
  "started_at": "2026-11-30T01:11:00Z",
  "finished_at": "2026-11-30T01:11:00Z",
  "creation_date": "2026-11-30T01:11:00Z",
  "last_update_date": "2026-11-30T01:11:00Z"
}
```

**INSERT · `fin_ex_wb_task_op_part_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-post",
  "part_order": 1,
  "part_type": "ANSWER",
  "source_type": "message.snapshot",
  "content_text": "已登记在途款 J17。",
  "title": "最终回答",
  "status": "COMPLETED",
  "channel": "answer",
  "display_hint": "hidden",
  "visible": false,
  "payload_json": {
    "content": "已登记在途款 J17。",
    "serverTimestampMs": 1796001060000
  },
  "creation_date": "2026-11-30T01:11:00Z",
  "last_update_date": "2026-11-30T01:11:00Z"
}
```

**INSERT · `fin_ex_wb_task_output_frame_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "operation_id": "op-post",
  "step_id": "s1",
  "first_frame_no": 1,
  "last_frame_no": 2,
  "payload_hash": "15dbd563ca1289197bf99a439924bb74fcbf7a67b58ca1c125ae144516b912c3",
  "first_output_seq": 6,
  "last_output_seq": 7,
  "first_feed_seq": null,
  "last_feed_seq": null,
  "ack_json": {
    "lastAcceptedFrameNo": "2",
    "lastOutputSeq": "7"
  },
  "events_json": [
    {
      "operationId": "op-post",
      "outputSeq": "6",
      "type": "message.delta",
      "payload": {
        "sourceType": "domain-agent-content",
        "delta": "已登记在途款 J17。"
      }
    },
    {
      "operationId": "op-post",
      "outputSeq": "7",
      "type": "message.completed",
      "payload": {
        "status": "MESSAGE_COMPLETED",
        "sourceType": "domain-agent-end"
      }
    }
  ],
  "expires_at": "2026-12-01T01:11:00Z",
  "creation_date": "2026-11-30T01:11:00Z",
  "last_update_date": "2026-11-30T01:11:00Z"
}
```

</details>

### 12 · A 显式结束 s1，交接整单给 B

**Agent 月结主责（close-lead）→ ChatService** · `POST /v1/internal/tasks/task_0123456789abcdef0123456789abcdef/sync`

请求：

```json
{"kind":"STATE_CHANGE","eventId":"handoff-1","agentId":"close-lead","assignmentVersion":"1","expectedTaskVersion":"4","changes":[{"type":"step.updated","data":{"stepId":"s1","status":"COMPLETED","summary":"1,200 元已按在途款登记 J17。","executionDetails":[{"title":"核对账表","result":"确认差额 1,200 元"},{"title":"登记在途款","result":"凭证 J17"},{"title":"归档复核记录"}]}},{"type":"task.assigned","data":{"responsibleAgent":{"id":"recon-agent","name":"对账助手"}}}]}
```

服务端处理：s1 两次操作均已封口；交接前无旧的开放操作，授权代数变为 2。s2 原有执行指派不自动获得新代权限。

事务提交后的回执 · 200：

```json
{"eventId":"handoff-1","taskVersion":"5","assignmentVersion":"2","feedSeq":"7"}
```

提交后前端收到的完整事件，按发送顺序：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"7","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"5","changes":[{"type":"step.updated","objectId":"s1","data":{"status":"COMPLETED","summary":"1,200 元已按在途款登记 J17。"},"refresh":true},{"type":"task.assigned","objectId":"task_0123456789abcdef0123456789abcdef","refresh":true}]}}}
```

<details>
<summary>数据库行（4 项写入；点击展开全字段）</summary>

**UPDATE · `fin_ex_wb_task_step_t`**；变化列：`status`、`summary`、`execution_details_json`、`finished_at`、`step_version`、`last_update_date`

提交前：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "step_id": "s1",
  "group_id": "g1",
  "title": "核差",
  "description": null,
  "sort_order": 1,
  "status": "RUNNING",
  "status_description": "已确认，登记号 J17",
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
  "step_version": 3,
  "last_output_seq": 7,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:11:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "step_id": "s1",
  "group_id": "g1",
  "title": "核差",
  "description": null,
  "sort_order": 1,
  "status": "COMPLETED",
  "status_description": "已确认，登记号 J17",
  "summary": "1,200 元已按在途款登记 J17。",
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
  "finished_at": "2026-11-30T01:12:00Z",
  "removed_at": null,
  "step_version": 4,
  "last_output_seq": 7,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:12:00Z",
  "execution_details_json": [
    {
      "title": "核对账表",
      "result": "确认差额 1,200 元"
    },
    {
      "title": "登记在途款",
      "result": "凭证 J17"
    },
    {
      "title": "归档复核记录"
    }
  ],
  "result_url": null
}
```

**UPDATE · `fin_ex_wb_task_t`**；变化列：`responsible_agent_id`、`responsible_agent_name`、`task_version`、`assignment_version`、`last_feed_seq`、`last_update_date`

提交前：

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
  "status": "RUNNING",
  "status_description": null,
  "progress_summary": null,
  "responsible_agent_id": "close-lead",
  "responsible_agent_name": "月结主责",
  "agent_execution_status": "BUSY",
  "tags_json": [],
  "executing_agents_json": [
    {
      "id": "close-lead",
      "name": "月结主责"
    }
  ],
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
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "deleted_at": null,
  "task_version": 4,
  "assignment_version": 1,
  "last_feed_seq": 6,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:10:00Z"
}
```

提交后：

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
  "status": "RUNNING",
  "status_description": null,
  "progress_summary": null,
  "responsible_agent_id": "recon-agent",
  "responsible_agent_name": "对账助手",
  "agent_execution_status": "BUSY",
  "tags_json": [],
  "executing_agents_json": [
    {
      "id": "close-lead",
      "name": "月结主责"
    }
  ],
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
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "deleted_at": null,
  "task_version": 5,
  "assignment_version": 2,
  "last_feed_seq": 7,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:12:00Z"
}
```

**INSERT · `fin_ex_wb_task_event_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "task_version": 5,
  "feed_seq": 7,
  "source_event_id": "handoff-1",
  "payload_hash": "2545f8a85531661b1fbd3164b5de80fd47c410976b02e872f3eb0ea1d87e9cc6",
  "changes_json": [
    {
      "type": "step.updated",
      "objectId": "s1",
      "data": {
        "status": "COMPLETED",
        "summary": "1,200 元已按在途款登记 J17。"
      },
      "refresh": true
    },
    {
      "type": "task.assigned",
      "objectId": "task_0123456789abcdef0123456789abcdef",
      "refresh": true
    }
  ],
  "ack_json": {
    "eventId": "handoff-1",
    "taskVersion": "5",
    "assignmentVersion": "2",
    "feedSeq": "7"
  },
  "creation_date": "2026-11-30T01:12:00Z",
  "last_update_date": "2026-11-30T01:12:00Z"
}
```

**INSERT · `fin_ex_wb_task_audit_t`**

提交后：

```json
{
  "audit_id": "audit_012",
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "actor_type": "AGENT",
  "actor_id": "close-lead",
  "object_type": "TASK",
  "object_id": "task_0123456789abcdef0123456789abcdef",
  "action": "APPLY_CHANGES",
  "source_id": "handoff-1",
  "run_id": null,
  "outcome": "APPLIED",
  "detail_json": {
    "count": 2
  },
  "creation_date": "2026-11-30T01:12:00Z",
  "last_update_date": "2026-11-30T01:12:00Z"
}
```

</details>

### 13 · B 显式接手 s2，更新执行方而非回写历史操作

**Agent 对账助手（recon-agent）→ ChatService** · `POST /v1/internal/tasks/task_0123456789abcdef0123456789abcdef/sync`

请求：

```json
{"kind":"STATE_CHANGE","eventId":"accept-2","agentId":"recon-agent","assignmentVersion":"2","expectedTaskVersion":"5","changes":[{"type":"step.updated","data":{"stepId":"s2","executingAgents":[{"id":"recon-agent","name":"对账助手"}]}},{"type":"task.updated","data":{"executingAgents":[{"id":"recon-agent","name":"对账助手"}]}}]}
```

服务端处理：按新主责权限重授 s2；s1 历史操作仍属于 A。

事务提交后的回执 · 200：

```json
{"eventId":"accept-2","taskVersion":"6","assignmentVersion":"2","feedSeq":"8"}
```

提交后前端收到的完整事件，按发送顺序：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"8","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"6","changes":[{"type":"step.updated","objectId":"s2","refresh":true,"executorsChanged":true},{"type":"task.updated","objectId":"task_0123456789abcdef0123456789abcdef","refresh":true}]}}}
```

<details>
<summary>数据库行（4 项写入；点击展开全字段）</summary>

**UPDATE · `fin_ex_wb_task_step_t`**；变化列：`executing_agents_json`、`executor_assignment_version`、`step_version`、`last_update_date`

提交前：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "step_id": "s2",
  "group_id": "g1",
  "title": "备款",
  "description": null,
  "sort_order": 2,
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
  "plan_start_at": null,
  "plan_end_at": null,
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

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "step_id": "s2",
  "group_id": "g1",
  "title": "备款",
  "description": null,
  "sort_order": 2,
  "status": "RUNNING",
  "status_description": null,
  "summary": null,
  "executing_agents_json": [
    {
      "id": "recon-agent",
      "name": "对账助手"
    }
  ],
  "executor_assignment_version": 2,
  "plan_start_at": null,
  "plan_end_at": null,
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "removed_at": null,
  "step_version": 2,
  "last_output_seq": 0,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:13:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

**UPDATE · `fin_ex_wb_task_t`**；变化列：`executing_agents_json`、`task_version`、`last_feed_seq`、`last_update_date`

提交前：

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
  "status": "RUNNING",
  "status_description": null,
  "progress_summary": null,
  "responsible_agent_id": "recon-agent",
  "responsible_agent_name": "对账助手",
  "agent_execution_status": "BUSY",
  "tags_json": [],
  "executing_agents_json": [
    {
      "id": "close-lead",
      "name": "月结主责"
    }
  ],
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
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "deleted_at": null,
  "task_version": 5,
  "assignment_version": 2,
  "last_feed_seq": 7,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:12:00Z"
}
```

提交后：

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
  "status": "RUNNING",
  "status_description": null,
  "progress_summary": null,
  "responsible_agent_id": "recon-agent",
  "responsible_agent_name": "对账助手",
  "agent_execution_status": "BUSY",
  "tags_json": [],
  "executing_agents_json": [
    {
      "id": "recon-agent",
      "name": "对账助手"
    }
  ],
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
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "deleted_at": null,
  "task_version": 6,
  "assignment_version": 2,
  "last_feed_seq": 8,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:13:00Z"
}
```

**INSERT · `fin_ex_wb_task_event_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "task_version": 6,
  "feed_seq": 8,
  "source_event_id": "accept-2",
  "payload_hash": "ed8299bc7026122251ce2d9d6387cec969ee20871e351f2f81326173bcf62c0e",
  "changes_json": [
    {
      "type": "step.updated",
      "objectId": "s2",
      "refresh": true,
      "executorsChanged": true
    },
    {
      "type": "task.updated",
      "objectId": "task_0123456789abcdef0123456789abcdef",
      "refresh": true
    }
  ],
  "ack_json": {
    "eventId": "accept-2",
    "taskVersion": "6",
    "assignmentVersion": "2",
    "feedSeq": "8"
  },
  "creation_date": "2026-11-30T01:13:00Z",
  "last_update_date": "2026-11-30T01:13:00Z"
}
```

**INSERT · `fin_ex_wb_task_audit_t`**

提交后：

```json
{
  "audit_id": "audit_013",
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "actor_type": "AGENT",
  "actor_id": "recon-agent",
  "object_type": "TASK",
  "object_id": "task_0123456789abcdef0123456789abcdef",
  "action": "APPLY_CHANGES",
  "source_id": "accept-2",
  "run_id": null,
  "outcome": "APPLIED",
  "detail_json": {
    "count": 2
  },
  "creation_date": "2026-11-30T01:13:00Z",
  "last_update_date": "2026-11-30T01:13:00Z"
}
```

</details>

### 14 · B 报告 s2 完成；全部步骤已完成但整单仍 RUNNING

**Agent 对账助手（recon-agent）→ ChatService** · `POST /v1/internal/tasks/task_0123456789abcdef0123456789abcdef/sync`

请求：

```json
{"kind":"STATE_CHANGE","eventId":"done-s2","agentId":"recon-agent","assignmentVersion":"2","expectedTaskVersion":"6","changes":[{"type":"step.updated","data":{"stepId":"s2","status":"COMPLETED","summary":"备款核对完成。"}}]}
```

服务端处理：此步没有开放操作。零展示帧不要求伪造正文；进度成为 2/2。

事务提交后的回执 · 200：

```json
{"eventId":"done-s2","taskVersion":"7","assignmentVersion":"2","feedSeq":"9"}
```

提交后前端收到的完整事件，按发送顺序：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"9","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"7","changes":[{"type":"step.updated","objectId":"s2","data":{"status":"COMPLETED","summary":"备款核对完成。"}}]}}}
```

<details>
<summary>数据库行（4 项写入；点击展开全字段）</summary>

**UPDATE · `fin_ex_wb_task_step_t`**；变化列：`status`、`summary`、`finished_at`、`step_version`、`last_update_date`

提交前：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "step_id": "s2",
  "group_id": "g1",
  "title": "备款",
  "description": null,
  "sort_order": 2,
  "status": "RUNNING",
  "status_description": null,
  "summary": null,
  "executing_agents_json": [
    {
      "id": "recon-agent",
      "name": "对账助手"
    }
  ],
  "executor_assignment_version": 2,
  "plan_start_at": null,
  "plan_end_at": null,
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "removed_at": null,
  "step_version": 2,
  "last_output_seq": 0,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:13:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "step_id": "s2",
  "group_id": "g1",
  "title": "备款",
  "description": null,
  "sort_order": 2,
  "status": "COMPLETED",
  "status_description": null,
  "summary": "备款核对完成。",
  "executing_agents_json": [
    {
      "id": "recon-agent",
      "name": "对账助手"
    }
  ],
  "executor_assignment_version": 2,
  "plan_start_at": null,
  "plan_end_at": null,
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": "2026-11-30T01:14:00Z",
  "removed_at": null,
  "step_version": 3,
  "last_output_seq": 0,
  "creation_date": "2026-11-30T01:03:00Z",
  "last_update_date": "2026-11-30T01:14:00Z",
  "execution_details_json": null,
  "result_url": null
}
```

**UPDATE · `fin_ex_wb_task_t`**；变化列：`task_version`、`last_feed_seq`、`last_update_date`

提交前：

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
  "status": "RUNNING",
  "status_description": null,
  "progress_summary": null,
  "responsible_agent_id": "recon-agent",
  "responsible_agent_name": "对账助手",
  "agent_execution_status": "BUSY",
  "tags_json": [],
  "executing_agents_json": [
    {
      "id": "recon-agent",
      "name": "对账助手"
    }
  ],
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
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "deleted_at": null,
  "task_version": 6,
  "assignment_version": 2,
  "last_feed_seq": 8,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:13:00Z"
}
```

提交后：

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
  "status": "RUNNING",
  "status_description": null,
  "progress_summary": null,
  "responsible_agent_id": "recon-agent",
  "responsible_agent_name": "对账助手",
  "agent_execution_status": "BUSY",
  "tags_json": [],
  "executing_agents_json": [
    {
      "id": "recon-agent",
      "name": "对账助手"
    }
  ],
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
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "deleted_at": null,
  "task_version": 7,
  "assignment_version": 2,
  "last_feed_seq": 9,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:14:00Z"
}
```

**INSERT · `fin_ex_wb_task_event_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "task_version": 7,
  "feed_seq": 9,
  "source_event_id": "done-s2",
  "payload_hash": "75447c38b280ffd71918d7d55241b5c9f53fbc9295a8a3eb0ba73f7e4b261900",
  "changes_json": [
    {
      "type": "step.updated",
      "objectId": "s2",
      "data": {
        "status": "COMPLETED",
        "summary": "备款核对完成。"
      }
    }
  ],
  "ack_json": {
    "eventId": "done-s2",
    "taskVersion": "7",
    "assignmentVersion": "2",
    "feedSeq": "9"
  },
  "creation_date": "2026-11-30T01:14:00Z",
  "last_update_date": "2026-11-30T01:14:00Z"
}
```

**INSERT · `fin_ex_wb_task_audit_t`**

提交后：

```json
{
  "audit_id": "audit_014",
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "actor_type": "AGENT",
  "actor_id": "recon-agent",
  "object_type": "TASK",
  "object_id": "task_0123456789abcdef0123456789abcdef",
  "action": "APPLY_CHANGES",
  "source_id": "done-s2",
  "run_id": null,
  "outcome": "APPLIED",
  "detail_json": {
    "count": 1
  },
  "creation_date": "2026-11-30T01:14:00Z",
  "last_update_date": "2026-11-30T01:14:00Z"
}
```

</details>

### 15 · B 单独上报整单完成

**Agent 对账助手（recon-agent）→ ChatService** · `POST /v1/internal/tasks/task_0123456789abcdef0123456789abcdef/sync`

请求：

```json
{"kind":"STATE_CHANGE","eventId":"done-task","agentId":"recon-agent","assignmentVersion":"2","expectedTaskVersion":"7","changes":[{"type":"task.updated","data":{"status":"COMPLETED","progressSummary":"账差已处理，备款已复核。","executingAgents":[],"agentExecutionStatus":"DONE"}}]}
```

服务端处理：锁内检查未移除步骤和所有操作，采样 finished_at；不要求在线会话。

事务提交后的回执 · 200：

```json
{"eventId":"done-task","taskVersion":"8","assignmentVersion":"2","feedSeq":"10"}
```

提交后前端收到的完整事件，按发送顺序：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"10","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"8","changes":[{"type":"task.updated","objectId":"task_0123456789abcdef0123456789abcdef","data":{"status":"COMPLETED"},"refresh":true}]}}}
```

<details>
<summary>数据库行（3 项写入；点击展开全字段）</summary>

**UPDATE · `fin_ex_wb_task_t`**；变化列：`status`、`progress_summary`、`agent_execution_status`、`executing_agents_json`、`finished_at`、`task_version`、`last_feed_seq`、`last_update_date`

提交前：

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
  "status": "RUNNING",
  "status_description": null,
  "progress_summary": null,
  "responsible_agent_id": "recon-agent",
  "responsible_agent_name": "对账助手",
  "agent_execution_status": "BUSY",
  "tags_json": [],
  "executing_agents_json": [
    {
      "id": "recon-agent",
      "name": "对账助手"
    }
  ],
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
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": null,
  "deleted_at": null,
  "task_version": 7,
  "assignment_version": 2,
  "last_feed_seq": 9,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:14:00Z"
}
```

提交后：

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
  "status": "COMPLETED",
  "status_description": null,
  "progress_summary": "账差已处理，备款已复核。",
  "responsible_agent_id": "recon-agent",
  "responsible_agent_name": "对账助手",
  "agent_execution_status": "DONE",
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
  "started_at": "2026-11-30T01:03:00Z",
  "finished_at": "2026-11-30T01:15:00Z",
  "deleted_at": null,
  "task_version": 8,
  "assignment_version": 2,
  "last_feed_seq": 10,
  "last_task_output_seq": 2,
  "creation_date": "2026-11-30T01:01:00Z",
  "last_update_date": "2026-11-30T01:15:00Z"
}
```

**INSERT · `fin_ex_wb_task_event_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "task_version": 8,
  "feed_seq": 10,
  "source_event_id": "done-task",
  "payload_hash": "eed135674d6865ac11dfdda56fce9d77b683a9509cb2be7abbbf31c1598614de",
  "changes_json": [
    {
      "type": "task.updated",
      "objectId": "task_0123456789abcdef0123456789abcdef",
      "data": {
        "status": "COMPLETED"
      },
      "refresh": true
    }
  ],
  "ack_json": {
    "eventId": "done-task",
    "taskVersion": "8",
    "assignmentVersion": "2",
    "feedSeq": "10"
  },
  "creation_date": "2026-11-30T01:15:00Z",
  "last_update_date": "2026-11-30T01:15:00Z"
}
```

**INSERT · `fin_ex_wb_task_audit_t`**

提交后：

```json
{
  "audit_id": "audit_015",
  "task_id": "task_0123456789abcdef0123456789abcdef",
  "actor_type": "AGENT",
  "actor_id": "recon-agent",
  "object_type": "TASK",
  "object_id": "task_0123456789abcdef0123456789abcdef",
  "action": "APPLY_CHANGES",
  "source_id": "done-task",
  "run_id": null,
  "outcome": "APPLIED",
  "detail_json": {
    "count": 1
  },
  "creation_date": "2026-11-30T01:15:00Z",
  "last_update_date": "2026-11-30T01:15:00Z"
}
```

</details>

## 私聊与原对话旁路

事务 16、17 是另一份 CHAT 来源任务。绑定真实原会话、投递 START Run 均不改主线的 V8/F10、s1 S7。个人追问、产品回执、退订或停止聊天也不构成任务状态迁移。

### 16 · 独立分支：原对话创建另一份任务，并原子绑定来源会话

**原 Run 的 Agent A → ChatService** · `POST /v1/internal/tasks`

请求：

```json
{"requestId":"chat-close-1","channel":"CHAT","locale":"zh","appId":"finance","appName":"财务工作台","title":"十一月月结账差复核","status":"PENDING","owner":{"id":"u-lin","name":"林会计"},"creator":{"type":"USER","id":"u-lin","name":"林会计"},"responsibleAgent":{"id":"close-lead","name":"月结主责"},"executingAgents":[],"participants":[{"id":"u-zhou","name":"周复核"}],"collaboratingAgents":[{"id":"recon-agent","name":"对账助手"}],"agentExecutionStatus":"IDLE","extensions":{"currency":"CNY"},"sessionId":"session_00000000000000000000000000000051"}
```

服务端锁定来源会话，确认会话有效、会话属于该用户且尚未关联其他任务，使用会话所属租户创建任务。

事务提交后的回执 · 201：

```json
{"taskId":"task_0123456789abcdef0123456789abcdee","status":"PENDING","taskVersion":"1","assignmentVersion":"1","feedSeq":"1","referenceToken":"<原Run短期展示凭据>"}
```

原聊天会话已存在。重复建单时按 `(demo, finance, chat-close-1)` 找回此任务。指纹一致时返回版本 1 的原始公开回执。按 sessionId 建单时，平台须已配置签名密钥，且建单时来源会话正在执行的 Run 在返回回执时仍活跃，才为该 Run 返回 referenceToken。来源会话只绑定一次。此分支不计入主案例的 F10/V8。

提交后前端收到的完整事件，按发送顺序：

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdee","offset":"1","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"1","changes":[{"type":"task.created","objectId":"task_0123456789abcdef0123456789abcdee"}]}}}
```

<details>
<summary>数据库行（6 项写入；点击展开全字段）</summary>

**INSERT · `fin_ex_wb_task_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdee",
  "tenant_id": "demo",
  "owner_id": "u-lin",
  "owner_name": "林会计",
  "creator_type": "USER",
  "creator_id": "u-lin",
  "creator_name": "林会计",
  "create_request_id": "chat-close-1",
  "channel": "CHAT",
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
  "plan_start_at": null,
  "plan_end_at": null,
  "started_at": null,
  "finished_at": null,
  "deleted_at": null,
  "task_version": 1,
  "assignment_version": 1,
  "last_feed_seq": 1,
  "last_task_output_seq": 0,
  "creation_date": "2026-11-30T02:00:00Z",
  "last_update_date": "2026-11-30T02:00:00Z"
}
```

**INSERT · `fin_ex_wb_task_member_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdee",
  "tenant_id": "demo",
  "user_id": "u-zhou",
  "display_name": "周复核",
  "creation_date": "2026-11-30T02:00:00Z",
  "last_update_date": "2026-11-30T02:00:00Z"
}
```

**INSERT · `fin_ex_wb_task_session_t`**

提交后：

```json
{
  "session_id": "session_00000000000000000000000000000051",
  "task_id": "task_0123456789abcdef0123456789abcdee",
  "tenant_id": "demo",
  "user_id": "u-lin",
  "relation_type": "SOURCE",
  "open_request_id": "chat-close-1",
  "creation_date": "2026-11-30T02:00:00Z",
  "last_update_date": "2026-11-30T02:00:00Z"
}
```

**INSERT · `fin_ex_wb_task_ext_value_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdee",
  "field_key": "currency",
  "tenant_id": "demo",
  "app_id": "finance",
  "schema_version": "1",
  "text_value": "CNY",
  "number_value": null,
  "time_value": null,
  "bool_value": null,
  "creation_date": "2026-11-30T02:00:00Z",
  "last_update_date": "2026-11-30T02:00:00Z"
}
```

**INSERT · `fin_ex_wb_task_event_t`**

提交后：

```json
{
  "task_id": "task_0123456789abcdef0123456789abcdee",
  "task_version": 1,
  "feed_seq": 1,
  "source_event_id": "create:chat-close-1",
  "payload_hash": "601ba79d1b78e6c03230c17679aba4991dd3006a53565561575cfae7af843af7",
  "changes_json": [
    {
      "type": "task.created",
      "objectId": "task_0123456789abcdef0123456789abcdee"
    }
  ],
  "ack_json": {
    "taskId": "task_0123456789abcdef0123456789abcdee",
    "status": "PENDING",
    "taskVersion": "1",
    "assignmentVersion": "1",
    "feedSeq": "1"
  },
  "creation_date": "2026-11-30T02:00:00Z",
  "last_update_date": "2026-11-30T02:00:00Z"
}
```

**INSERT · `fin_ex_wb_task_audit_t`**

提交后：

```json
{
  "audit_id": "audit_chat_001",
  "task_id": "task_0123456789abcdef0123456789abcdee",
  "actor_type": "USER",
  "actor_id": "u-lin",
  "object_type": "TASK",
  "object_id": "task_0123456789abcdef0123456789abcdee",
  "action": "CREATE",
  "source_id": "chat-close-1",
  "run_id": "run_00000000000000000000000000000051",
  "outcome": "APPLIED",
  "detail_json": {},
  "creation_date": "2026-11-30T02:00:00Z",
  "last_update_date": "2026-11-30T02:00:00Z"
}
```

</details>

Agent → 原 Run 的展示帧（不是再一次 create）；服务端校验 referenceToken 和任务来源会话，向前端只给 runtime.card 的公开 payload，不传签名：

```json
{"type":"task.reference","taskId":"task_0123456789abcdef0123456789abcdee","referenceToken":"<原Run短期展示凭据>"}
```

```json
{"source":"domain-agent","sourceType":"task.reference","cardType":"task.reference","taskId":"task_0123456789abcdef0123456789abcdee"}
```

### 17 · 独立分支：责任人在来源会话点击启动；只是向 Agent 下达指令

**前端（林）→ ChatService → Agent A** · `POST /v1/chat/runs`

请求：

```json
{"sessionId":"session_00000000000000000000000000000051","message":"请启动月结复核。","workbenchAction":{"action":"START","requestId":"ctl-chat-01","expectedTaskVersion":"1"}}
```

服务端处理：锁内核验责任人和状态/版本及原请求，选主责映射；控制审计与成功的 Run 准入绑定；网络调用在事务外。

事务提交后的回执 · 200（Run 启动回执，不是任务状态回执）：

```json
{"runId":"run_00000000000000000000000000000052","sessionId":"session_00000000000000000000000000000051","userMessageId":"msg_user_00000000000000000000000000000052","firstSeq":12002,"createdAt":"2026-11-30T02:01:00Z","streamTopicId":"chat-run-run_00000000000000000000000000000052"}
```

另有既有聊天准入写入；这里仅展示工作台表的全部字段。只有 Agent 后续 /sync 报告 RUNNING 才增加任务版本。

不产生工作台 topic 消息。

<details>
<summary>数据库行（1 项写入；点击展开全字段）</summary>

**INSERT · `fin_ex_wb_task_audit_t`**

提交后：

```json
{
  "audit_id": "audit_chat_002",
  "task_id": "task_0123456789abcdef0123456789abcdee",
  "actor_type": "USER",
  "actor_id": "u-lin",
  "object_type": "TASK",
  "object_id": "task_0123456789abcdef0123456789abcdee",
  "action": "START",
  "source_id": "ctl-chat-01",
  "run_id": "run_00000000000000000000000000000052",
  "outcome": "REQUESTED",
  "detail_json": {
    "expectedTaskVersion": "1",
    "assignmentVersion": "1",
    "agentId": "close-lead",
    "skillId": "skill-close-001"
  },
  "creation_date": "2026-11-30T02:01:00Z",
  "last_update_date": "2026-11-30T02:01:00Z"
}
```

</details>

ChatService → 原领域聊天入口，登录态按 Runs 的既有规则转发。以下为无附件、无短期记忆时的动作请求示例；sessionId 是真实下游会话，不是 taskId，可信控制参数不允许从普通 metadata 覆盖：

```json
{"skillId":"skill-close-001","sessionId":"domain_session_month_close_51","messageId":"msg_user_00000000000000000000000000000052","query":"请启动月结复核。","workbenchAction":{"action":"START","requestId":"ctl-chat-01","taskId":"task_0123456789abcdef0123456789abcdee","actorUserId":"u-lin","expectedTaskVersion":"1","assignmentVersion":"1"}}
```

Agent 应按任务、用户和 requestId 去重执行；Run 停止或 WS 退订不等价于整单终止。待 Agent 回报的事务结构与 03 相同。

## 前端读取与续传

## 3. 用户接口：查什么、能看到什么

以下路径中的 `{taskId}`、`{stepId}` 都是字符串。由前端向 ChatService 发起，复用对话实际选用的同一 `AuthContextProvider` Bean，无须实现工作台专用接口。普通 Provider 在 HTTP/SSE 请求或 WS 握手入口调用一次 `resolve()`；已接入 `resolveReactive()` 的 Provider 在 WebFlux 下仍使用订阅者上下文，取不到用户时不回退。浏览器的 `X-Tenant-Id`、自报 tenant/user、代理 Agent 凭据或 skillId 均不能提供或覆盖身份。缺少租户或用户时拒绝工作台访问（401）。默认开发 Provider 固定返回 `1111`，无法区分实际用户，生产必须接入真实登录身份。任务必须在该租户内、未删除，且用户是 owner 或当前参与人。个人会话额外按真实所有者过滤。无身份 401，无权/不存在统一不可见 404；已知可见任务但不允许的控制 403。GET 无请求体、不插访问行；成功 200，可重读。游标串绑定用户、任务、筛选和排序，不能在其他查询复用，非法 400；变更筛选从第一页开始。

| 方法与完整路径 | 输入条件 | 响应及失败处理 |
|---|---|---|
| GET /v1/chat/tasks | relation=ALL（默认）/OWNER/PARTICIPANT，可选 status、appId（字符串，精确匹配）、登记的扩展 filter/search/sort，cursor，limit 默认 50、1..200 | items 和 nextCursor；在当前租户“我负责或参与”的范围内再按条件筛选，ALL 下去重。默认创建时间倒序、taskId 打破平局；未登记字段/排序报 400 |
| GET /v1/chat/tasks/{taskId} | 可选 include=taskProcess，一致读任务、分组、有效步骤及业务版本 | 基线含 feedSeq、lastTaskOutputSeq、各步状态及 lastOutputSeq；不取步骤卡片或操作正文。需要任务级历史时可同一快照包含 taskProcess |
| GET /v1/chat/tasks/{taskId}/process | cursor、limit 同上；按操作 startedAt、operationId 排序 | 本任务 TASK 操作、正文、Parts、lastOutputSeq、nextCursor；同一范围操作互不合并 |
| GET /v1/chat/tasks/{taskId}/steps/{stepId}/process | cursor、limit；限定步骤归属 | 同一快照返回状态、stepVersion、当前等待轮次 waitEventId、摘要、分页操作及按用户授权过滤的 Parts、lastOutputSeq。同一步骤首次完成时有业务明细，则返回顶层 executionDetails，每页相同，不随 operations 分页；缺失时前端隐藏动作列表，不从正文推断。首次完成时提供的 `resultUrl` 同样在每页的步骤顶层返回，省略时隐藏结果链接。收到任务级完成通知后重读本接口，不从 WS/SSE 获得数组。即使无卡，执行过程仍可查看 |
| GET /v1/chat/tasks/{taskId}/events | afterFeedSeq 必传（不含该条），limit 同上 | 返回统一任务 feed（不是只返回状态），nextAfterFeedSeq/hasMore；范围缺失 410，取新基线，不绕过缺口 |
| GET /v1/chat/tasks/{taskId}/logs | cursor、limit 同上 | 可公开审计记录倒序分页；不返回私聊正文、凭据或未授权卡片业务参数 |
| GET /v1/chat/tasks/{taskId}/sessions | cursor、limit 同上 | 当前用户自己的有效会话数组，绝不列出其他参与人的私聊 |
| POST /v1/chat/tasks/{taskId}/sessions | JSON requestId（非空字符串，必填） | 新键新会话 201；同用户同任务同键 200 原关联；已有会话不阻止开另一私聊。失败回滚，不留孤立会话 |
| POST /v1/chat/runs | 任务私聊用已有 sessionId、message；快捷操作附 workbenchAction 对象 | 原 Run 启动回执与原 Run topic；不是任务终态。原聊天起流、Stop、Resume 协议见[前端联调说明](../../frontend-integration.md) |
| GET /v1/chat/tasks/{taskId}/events/stream | Accept: text/event-stream；scope=TASK 或 STEP；STEP 必传 stepId；afterSeq 或 Last-Event-ID | 一次请求只续一个 topic，200 流；详见 §4 |

**列表和详情的读模型。** items 是列表摘要，不是把任务主表直接序列化；未提供的可选属性可以省略。两者都在任务对象顶层返回 appId 和 appName。整单首次启动后，两处及详情的 `groups[]` 均返回 `elapsedSeconds`，从首次启动算至结束或当前，含等待和暂停。每组包含 `taskId`、`stepId`、`taskTitle`、`taskStatus` 和 `responsibleAgent.name`，步骤定位规则同分组摘要卡。同名但 appId 不同的应用不合并；不传 appId 只取消应用筛选，不扩大用户的可见范围。公开 Agent/Skill 展示名，不展示内部业务 ID；参与人与责任人只取业务授权所需身份。个人卡片的可见范围不是对卡片后端的业务授权。列表打开时读列表，可复用用户级“列表已变”提示重查；不要为了列表一次订阅每个任务。下面是事务 07 已提交、周复核看到的完整调用示例（未提供的可选值省略）。

`GET /v1/chat/tasks?relation=PARTICIPANT&appId=finance&status=RUNNING&limit=50` → `200`：

```json
{"items":[{"taskId":"task_0123456789abcdef0123456789abcdef","title":"十一月月结账差复核","status":"RUNNING","owner":{"id":"u-lin","name":"林会计"},"appId":"finance","appName":"财务工作台","progress":{"completed":0,"total":2},"responsibleAgent":{"name":"月结主责"},"createdAt":"2026-11-30T01:01:00Z","elapsedSeconds":240}],"nextCursor":null}
```

`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef` → `200`：

```json
{"taskId":"task_0123456789abcdef0123456789abcdef","title":"十一月月结账差复核","status":"RUNNING","owner":{"id":"u-lin","name":"林会计"},"appId":"finance","appName":"财务工作台","progress":{"completed":0,"total":2},"responsibleAgent":{"name":"月结主责"},"createdAt":"2026-11-30T01:01:00Z","locale":"zh","creator":{"type":"PRODUCT","id":"finance","name":"财务工作台"},"participants":[{"id":"u-zhou","name":"周复核"}],"collaboratingAgents":[{"name":"对账助手"}],"executingAgents":[{"name":"月结主责"}],"recommendedSkills":[],"tags":[],"extensions":{"currency":"CNY"},"startedAt":"2026-11-30T01:03:00Z","elapsedSeconds":240,"taskVersion":"3","assignmentVersion":"1","feedSeq":"5","lastTaskOutputSeq":"2","groups":[{"groupId":"g1","title":"复核","sortOrder":1,"progress":{"completed":0,"total":2},"taskId":"task_0123456789abcdef0123456789abcdef","stepId":"s1","taskTitle":"十一月月结账差复核","taskStatus":"RUNNING","responsibleAgent":{"name":"月结主责"},"elapsedSeconds":240}],"steps":[{"stepId":"s1","groupId":"g1","title":"核差","sortOrder":1,"status":"WAITING_HUMAN","waitEventId":"wait-1","stepVersion":"2","startedAt":"2026-11-30T01:03:00Z","lastOutputSeq":"5","plannedStart":"2026-11-30T09:03","plannedEnd":"2026-11-30T09:59","remainingSeconds":3120},{"stepId":"s2","groupId":"g1","title":"备款","sortOrder":2,"status":"RUNNING","stepVersion":"1","startedAt":"2026-11-30T01:03:00Z","lastOutputSeq":"0"}],"currentStepIds":["s1","s2"],"allowedActions":[],"plannedStart":"2026-11-30T00:00","plannedEnd":"2026-11-30T23:59","remainingSeconds":53520}
```

`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/process?limit=50` → `200`：

```json
{"scope":"TASK","operations":[{"operationId":"op-plan","status":"COMPLETED","content":"先核差，再登记。","startedAt":"2026-11-30T01:02:00Z","finishedAt":"2026-11-30T01:02:00Z","parts":[{"partOrder":1,"partType":"ANSWER","sourceType":"message.snapshot","contentText":"先核差，再登记。","title":"最终回答","status":"COMPLETED","channel":"answer","displayHint":"hidden","visible":false,"payload":{"content":"先核差，再登记。","serverTimestampMs":1796000520000}}]}],"lastOutputSeq":"2","nextCursor":null}
```

`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/steps/s1/process?limit=50` → `200`：

```json
{"scope":"STEP","stepId":"s1","summary":null,"operations":[{"operationId":"op-check","status":"COMPLETED","content":"差额 1,200 元。","startedAt":"2026-11-30T01:04:00Z","finishedAt":"2026-11-30T01:06:00Z","parts":[{"partOrder":1,"partType":"THINKING","sourceType":"think","contentText":"核对两份账表","title":"思考过程","status":"STREAMING","channel":"thinking","displayHint":"collapsible","visible":true,"payload":{"source":"domain-agent","sourceType":"think","type":"think","thinkTitle":"核对两份账表","serverTimestampMs":1796000640000}},{"partOrder":2,"partType":"CARD","sourceType":"workbench.step_card","contentText":null,"title":"账差明细","status":"COMPLETED","channel":"card","displayHint":"card","visible":true,"payload":{"source":"domain-agent","sourceType":"workbench.step_card","cardId":"case-page","purpose":"SAAS","action":"UPSERT","appId":"finance","url":"https://finance.example.invalid/cases/17","outputSeq":"3"}},{"partOrder":3,"partType":"CARD","sourceType":"workbench.step_card","contentText":null,"title":"在途款复核","status":"COMPLETED","channel":"card","displayHint":"card","visible":true,"payload":{"source":"domain-agent","sourceType":"workbench.step_card","cardId":"transit-17","purpose":"HUMAN","action":"UPSERT","appId":"finance","cardType":"transit-review","data":{"caseRef":"case-17"},"waitEventId":"wait-1","outputSeq":"4"}},{"partOrder":4,"partType":"ANSWER","sourceType":"message.snapshot","contentText":"差额 1,200 元。","title":"最终回答","status":"COMPLETED","channel":"answer","displayHint":"hidden","visible":false,"payload":{"content":"差额 1,200 元。","serverTimestampMs":1796000760000}}]}],"lastOutputSeq":"5","nextCursor":null,"status":"WAITING_HUMAN","stepVersion":"2","waitEventId":"wait-1"}
```

**步骤完成后的业务动作（独立示例）。** 即使没有流式操作，Agent 上报的动作也独立存在。前端在步骤详情按数组顺序展示一次，result 缺失就只显示标题。没有 executionDetails 时不展示动作列表；不改变原摘要、正文和 Parts。

```json
{"scope":"STEP","stepId":"s-review","status":"COMPLETED","stepVersion":"2","summary":"凭证已复核","executionDetails":[{"title":"查询凭证"},{"title":"复核","result":"账实相符"}],"operations":[],"lastOutputSeq":"0","nextCursor":null}
```

上例没有结果链接。对于[提供结果链接的完成回调](workbench-task-redesign.md#step-result-url)，同一 `GET /v1/chat/tasks/{taskId}/steps/{stepId}/process` 返回下面的 JSON，无须额外的查询参数。

```json
{"scope":"STEP","stepId":"s-review","status":"COMPLETED","stepVersion":"2","summary":"凭证已复核","resultUrl":"https://finance.example.invalid/reviews/J17","operations":[],"lastOutputSeq":"0","nextCursor":null}
```

`resultUrl` 和 `summary`、`executionDetails`、按需查询的 `humanConfirmations` 同属步骤顶层，跨操作分页只展示一次。有链接时显示“查看步骤结果”，缺少该字段时隐藏入口。

**如何从执行过程得到当前页签：**

1. **确定最新版。** 前端从空集合开始，取完同一快照的所有授权过程页，再应用实时增量；在本任务、本步骤内跨操作按十进制 outputSeq 数值排序、去重。同一 cardId 的 UPSERT 完整替换，REMOVE 撤下；不能因重放、分页或旧响应而复活。正文、其他卡和 message.completed 不撤卡。
2. **决定是否能办。** 有可见的有效 SaaS 卡才显示 SaaS 页签。人工页签还要求当前步骤为 WAITING_HUMAN，且卡片 waitEventId 匹配该步最近一次**实际进入**此状态的已提交事件（从任务事件的 source_event_id 和该步状态迁移取得，不以最新 taskVersion 代替）。同状态补充说明不重开等待。卡先到，只作待生效描述；状态先到，只显示“待人工”，不造空表单。步骤详情以 [humanConfirmations.pending](workbench-task-redesign.md#human-confirmations) 中的可办理卡为准，同一轮已办卡进入只读历史。产品侧收到提交时再校验登录用户、业务权限、本轮待办有效性及幂等。办理成功后由执行 Agent 上报回执，需要推进步骤时再提交 step.updated。
3. **失效与回顾。** 离开本轮等待即关闭人工入口；再次待人工必须有新轮次的卡。步骤移出/终态、执行授权或指派变化后禁用旧入口再取新过程。成员失权立即清缓存；不能用旧正文、卡片或历史 offset 重新办理。
4. **刷新不依赖流仍在线。** 默认过程只提供经授权过滤的 Parts。使用 `include=humanConfirmations` 时，服务端还返回当前待办和只读历史。刷新时丢弃本地旧集合，重取授权快照，再从对应水位续订。waitEventId 仅在本步当前等待时提供，由最近一次真实进入等待的事件推导，不新增列。

`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/events?afterFeedSeq=4&limit=50` → `200`：

```json
{"items":[{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"5","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"3","changes":[{"type":"step.updated","objectId":"s1","data":{"status":"WAITING_HUMAN","waitEventId":"wait-1"}}]}}}],"nextAfterFeedSeq":"5","hasMore":false}
```

`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/logs?limit=1` → `200`：

```json
{"items":[{"auditId":"audit_007","actorType":"AGENT","actorName":"月结主责","objectType":"TASK","objectId":"task_0123456789abcdef0123456789abcdef","action":"APPLY_CHANGES","outcome":"APPLIED","occurredAt":"2026-11-30T01:07:00Z"}],"nextCursor":"opaque-log-page-2"}
```

打开会话：`POST /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/sessions`，请求与 201 分别如下；同键重试 200，同一 sessionId。

```json
{"requestId":"open-zhou-1"}
```

```json
{"sessionId":"session_00000000000000000000000000000031","taskId":"task_0123456789abcdef0123456789abcdef","relationType":"PERSONAL"}
```
`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/sessions?limit=50` → `200`：

```json
{"items":[{"sessionId":"session_00000000000000000000000000000031","taskId":"task_0123456789abcdef0123456789abcdef","relationType":"PERSONAL"}],"nextCursor":null}
```

**普通追问（事务 08 之后的旁路，不改变月结版本）。** `POST /v1/chat/runs` 请求与启动回执：

```json
{"sessionId":"session_00000000000000000000000000000031","message":"为什么核差步骤要人工确认？"}
```

```json
{"runId":"run_00000000000000000000000000000041","sessionId":"session_00000000000000000000000000000031","userMessageId":"msg_user_00000000000000000000000000000041","firstSeq":12001,"createdAt":"2026-11-30T01:08:10Z","streamTopicId":"chat-run-run_00000000000000000000000000000041"}
```
按会话找可信任务关联，再选当前主责；不是调用参与人看到的任意技能。对话生成的私有 user/assistant 消息和 Run 事件沿用原有聊天表，不写工作台输出表。撤权、交接或任务归属失效须在发送前重新核实。无法找到租户映射时明确拒绝发给 Agent，不回退 Intent。

**快捷控制**的完整 START 示例见后面的独立 CHAT 分支。workbenchAction={action,requestId,expectedTaskVersion} 均必填；动作 START/PAUSE/RESUME/TERMINATE/DELETE，START 仅 PENDING，PAUSE 仅 RUNNING，RESUME 仅 PAUSED，TERMINATE 仅非终态，DELETE 仅 COMPLETED/TERMINATED。仅当前责任人可请求。终止/删除须经服务端确认的用户意图；自然语言猜测不能作为授权。快捷点击和自然语言确认复用同一受控入口，经校验才生成携带可信上下文的 Run；Agent 端也必须验证控制上下文，不能因参与人自由输入“终止任务”而执行。DELETE 的 Agent 回报须引用原受权 requestId（task.deleted.data.requestId），服务端核对任务、操作者、动作、指派和有效期。改变权限/状态/指派后旧请求不放行。Run 准入失败、版本冲突、技能缺失均不发下游；未知是否已执行时按 requestId 查已有 Run/日志，不因重连自动重发。

### 同时展示可办理卡和已办历史

打开步骤详情使用 `GET /v1/chat/tasks/{taskId}/steps/{stepId}/process?include=humanConfirmations`。按步骤展示 `humanConfirmations.pending` 和 `humanConfirmations.history.items`。每项都包含 `taskId`、`stepId` 和当前任务的 `taskTitle`、`taskStatus`、`responsibleAgent.name`。卡片自身的 `title`、`status` 保持原义，待办与历史均不返回 `elapsedSeconds`。两组卡片的 `cardUrl` 均为可选顶层字段，省略时按 `cardType` 默认渲染。办理资格以 `canHandle` 为准。待办卡的 `data` 和授权步骤事件的 `runtime.card` 载荷中保留原始字符串，包括换行和 Markdown 格式。所有历史项的 `displayData` 均为本轮该卡最后保存的完整发卡 `data`，含问题、选项与嵌套业务字段。已办项有结构化回执时，`resultData` 把这份问卷和办理结果合成一个对象。两个对象同名的子对象递归合并，其他同名值取回执中的值，包括显式 null；数组由回执整体替换。回执传 `{}` 得到完整原问卷。缺失结果时省略 `resultData`，前端只读渲染 `resultData ?? displayData`；办理摘要仍由 `resultSummary` 单独提供。省略 `include` 时保留原过程响应。

以下接上文同轮两张卡的例子。操作分页选取一条已结束的操作，卡片集合跨本步骤所有操作查询。即使旧操作的 Parts 中没有已办卡，仍可回看本轮已核实的登记号。

```json
{"scope":"STEP","stepId":"s1","status":"WAITING_HUMAN","stepVersion":"3","summary":null,"waitEventId":"wait-1","lastOutputSeq":"4","operations":[{"operationId":"op-a","status":"COMPLETED","content":"登记第一笔在途款","startedAt":"2026-11-30T01:04:00Z","finishedAt":"2026-11-30T01:05:00Z","parts":[]}],"nextCursor":"opaque-operation-cursor","humanConfirmations":{"pending":[{"taskId":"task_0123456789abcdef0123456789abcdef","stepId":"s1","taskTitle":"十一月月结账差复核","taskStatus":"RUNNING","responsibleAgent":{"name":"月结主责"},"cardId":"card-b","waitEventId":"wait-1","appId":"finance","cardType":"transit-review","title":"复核第二笔在途款","status":"PENDING","canHandle":true,"createdAt":"2026-11-30T01:06:00Z","data":{"caseRef":"case-18"}}],"history":{"items":[{"taskId":"task_0123456789abcdef0123456789abcdef","stepId":"s1","taskTitle":"十一月月结账差复核","taskStatus":"RUNNING","responsibleAgent":{"name":"月结主责"},"cardId":"card-a","waitEventId":"wait-1","appId":"finance","cardType":"transit-review","title":"复核第一笔在途款","status":"HANDLED","canHandle":false,"createdAt":"2026-11-30T01:04:00Z","handledAt":"2026-11-30T01:09:00Z","resultSummary":"登记号 J17 已核实","resultData":{"caseRef":"case-17","decision":"matched","checks":[{"itemCode":"VAT","passed":true}]},"displayData":{"caseRef":"case-17"}}],"nextCursor":null}}}
```

当前可办卡需同时满足当前任务可见、卡片受众可见、执行指派有效、等待轮次匹配、未办结、未撤回。前端仅对 pending 中 `canHandle=true` 的卡启用产品办理组件；业务提交时产品再校验权限与重复办理。历史按轮次和卡号区分，同轮重复更新卡面只展示一项。所有历史项只读，可展示授权的 `displayData`；办理摘要和结构化结果仅随已办项返回。`HANDLED` 有业务回执，`WITHDRAWN` 表示已撤回，`CLOSED_UNCONFIRMED` 表示该卡已无法办理且没有办理回执（包括等待结束或执行授权变更）。旧任务只能依据已有卡片和状态事件还原，不能据此推断办理人或时间。

随步骤进入待人工一起提交的卡片使用相同的读取方式。任务 topic 的 `STATE_CHANGE` 指出受影响的步骤并提示刷新，实际进入等待时会带上状态和 waitEventId。打开步骤的前端从 `task:{taskId}:step:{stepId}` 接收 `STEP_OUTPUT`，授权用户在 `runtime.card` 的 `payload.data` 中取得办理选项，在 `payload.cardUrl` 中取得可选的渲染地址。任务成员如果不在卡片受众中，只收到该步骤相同 offset 的 `refresh:true` 提示。首次打开、重连或收到刷新提示时，查询 `GET /v1/chat/tasks/{taskId}/steps/{stepId}/process?include=humanConfirmations`；当前用户可办理的卡在 `humanConfirmations.pending`，逐卡回执后在 `humanConfirmations.history.items` 只读展示。每张随状态提交的卡占一个步骤输出序号，独立于任务的 feedSeq；这些卡不新增前端执行历史中的 operation。

`cursor/limit` 只控制执行过程分页。`confirmationCursor/confirmationLimit` 只控制历史卡分页，须与 `include=humanConfirmations` 一起使用；后者默认 50，范围 1–200。将 `humanConfirmations.history.nextCursor` 原样传给下一次查询；每次均重新校验当前成员和卡片受众，失权的用户不再看到相应历史。换执行方或主责指派会关闭旧办理入口，仍有读取权限的用户可继续查看旧卡的完整只读内容。待办列表不会被历史分页截断。历史游标失效时重新读取第一页。收到步骤状态、卡片或办理回执刷新通知后重取详情；WS/SSE 不推送历史办理摘要或结构化结果。

### 3.1 破坏性动作的确认

以下为独立的契约示例，不接入月结主线。责任人在可信确认界面核对任务、版本和动作，明确确认后由服务端集成签发 5 分钟有效的 confirmationToken；没有公开签发 URL。前端在同一 Runs 请求的 workbenchAction 中提交凭据。下列示例只有格式，没有有效签名。不能用布尔值、自然语言、普通 metadata 或聊天问卷的 approved 替代。START/PAUSE/RESUME 不带此字段。

已运行的任务，确认终止：

```json
{"sessionId":"session_owner_close","message":"确认终止本任务","workbenchAction":{"action":"TERMINATE","requestId":"ctl-stop-01","expectedTaskVersion":"3","confirmationToken":"1796001120.AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}}
```

已完成的任务，确认逻辑删除：

```json
{"sessionId":"session_owner_close","message":"确认删除已完成任务","workbenchAction":{"action":"DELETE","requestId":"ctl-delete-01","expectedTaskVersion":"8","confirmationToken":"1796001600.BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA"}}
```

签名绑定租户、责任人、真实 sessionId、taskId、动作、requestId、任务版本、指派代数和过期时刻。新请求缺失、过期、篡改或绑定不符返回 403 INVALID_CONTROL_CONFIRMATION；无可用签名配置则不投递。准入后审计只保存核验结果、有效期与关联 Run，不记录 token 原文，不发给下游。出站前复核归属、动作、指派和有效期。同键同内容的已准入请求仍须核验原绑定与签名，只取原 Run 回执，不重发；同键异内容返回 409。Agent 的删除回报引用原 requestId 供核验。受理 Run 不等于已经终止或删除。

## 4. 一个 WS、两种订阅；SSE 只做同一游标的替代传输

| 值 | 分配单位 | 增长条件 | 不是 |
|---|---|---|---|
| taskVersion | 一份任务 | 接受一个业务变化批次，建单=1 | 原始帧数或 task topic offset |
| assignmentVersion | 整单指派 | 主责交接才加 1；授权步骤另记发放时的代数 | 随每次输出变化的版本 |
| frameNo | 一次操作 | 每个已接受原始输入，包括心跳；批内从 firstFrameNo 连续编号 | 展示序号 |
| outputSeq | 一份任务的 TASK 范围或某个步骤 | 每个归一化展示事件加 1；同一步多操作共用 | 跨步全局号 |
| feedSeq | 一份任务的统一详情 topic | 一个业务批或一个任务级展示事件加 1 | 步骤级输出游标 |

**为什么可以合并。** 任务页订阅 `task:{taskId}` 即可同时接收 STATE_CHANGE 和 TASK_OUTPUT，外层 offset **永远**是 feedSeq。事务 01 建单 F1/V1；事务 02 连续两个展示事件 F2、F3，业务仍 V1；事务 03 一个含四个变化的批 F4/V2。步骤首批只走 `task:{taskId}:step:s1`，其 offset=该步 outputSeq，与 F4 无关。后续人工待办状态即使未展开 s1 也从 F5 可见；受限卡片取详情后按权限渲染。

**快照、订阅与恢复示例（同笔作业，不是第三种 topic）**：

1. 读任务详情，取得同一数据库快照的状态及 feedSeq；需无步骤历史则 include=taskProcess。展开 s1 时独立读步骤过程和 lastOutputSeq。订阅从已应用基线之后（不含基线），在开始读回放前注册唤醒并持续按序拉取，避免快照与订阅之间漏事件。
2. 示例：建单基线 F1 已应用，原 `/v1/chat/ws` 上发送，服务端应答，再发首个展示事件与下一业务批（中间 F3 也列出）：

```json
{"id":"sub-main","type":"subscribe","topicId":"task:task_0123456789abcdef0123456789abcdef","afterSeq":"1"}
```

```json
{"id":"sub-main","type":"reply","reply":{"type":"subscribe","topicId":"task:task_0123456789abcdef0123456789abcdef"}}
```

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"2","details":{"event":{"kind":"TASK_OUTPUT","operationId":"op-plan","outputSeq":"1","type":"message.delta","payload":{"sourceType":"domain-agent-content","delta":"先核差，再登记。"}}}}
```

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"3","details":{"event":{"kind":"TASK_OUTPUT","operationId":"op-plan","outputSeq":"2","type":"message.completed","payload":{"status":"MESSAGE_COMPLETED","sourceType":"domain-agent-end"}}}}
```

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"4","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"2","changes":[{"type":"task.updated","objectId":"task_0123456789abcdef0123456789abcdef","data":{"status":"RUNNING"},"refresh":true},{"type":"group.upsert","objectId":"g1","data":{"groupId":"g1","title":"复核","sortOrder":1}},{"type":"step.upsert","objectId":"s1","data":{"groupId":"g1","title":"核差","sortOrder":1,"status":"RUNNING"},"refresh":true},{"type":"step.upsert","objectId":"s2","data":{"groupId":"g1","title":"备款","sortOrder":2,"status":"RUNNING"},"refresh":true}]}}}
```
3. 展开 s1 后以其基线 0 订阅，服务端回复后推第一段展示过程。收起时仅退订该步，任务继续运行：

```json
{"id":"sub-step","type":"subscribe","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","afterSeq":"0"}
```

```json
{"id":"sub-step","type":"reply","reply":{"type":"subscribe","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1"}}
```

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","offset":"1","details":{"event":{"kind":"STEP_OUTPUT","operationId":"op-check","outputSeq":"1","type":"runtime.thinking","payload":{"source":"domain-agent","sourceType":"think","type":"think","thinkTitle":"核对两份账表"}}}}
```

```json
{"id":"unsub-step","type":"unsubscribe","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1"}
```
4. 若 WS 在应用 F4 后断开，任务详情降级到同一个 HTTP 路径，不并行消费 WS 与 SSE 的同一 topic。首连 GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef/events/stream?scope=TASK&afterSeq=4；以后用 Last-Event-ID: 4 优先于查询参数。服务器返回 Content-Type: text/event-stream，原业务信封不变：

```text
id: 5
event: task-event
data: {"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"5","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"3","changes":[{"type":"step.updated","objectId":"s1","data":{"status":"WAITING_HUMAN","waitEventId":"wait-1"}}]}}}

```

步骤降级只改查询为 scope=STEP&stepId=s1&afterSeq=1；其下一条 id 为 2，不沿用主 topic 的 5。游标仅在应用事件成功后保存；收到重复 offset 跳过，缺口从原游标补，不能跳过未收到的正文。WS 恢复后先关闭同范围 SSE，再以最后应用的位置订阅。慢消费者限队列，超限发 TASK_REFRESH_REQUIRED 后断开；SSE 已发送 200 时用 refresh-required 控制事件而非改状态码。回放请求的有效范围有缺失则 410（含需重读的 scope），从新快照及其游标重建，不以最新序号硬跳。

**后端发送**：状态写和任务级输出写在同一任务行上分配互不重叠的 feedSeq；读取时把 event 表的单点和 TASK 输出批的序号区间按数值合并。对多展示事件的批，可从批中间回放，过滤已应用的 offset。步骤仅从该步输出范围取帧。首次订阅、断线及每次发送前复核当前成员可见性；撤权立即终止，不再返回内容，401/403 不切换 SSE 绕过。跨实例唤醒只携任务/范围提示；发不出去也可用持久化水位恢复，连接闲置不占事务/行锁。任务 topic 不发步骤卡片，即便卡片是全员可见。Run 的个人回答走原 Run topic，使用它自己的 afterSeq。

**步骤卡片如何送达、撤下和恢复：**

收到既有步骤的 executorsChanged:true 时先禁用该步受旧授权约束的卡，再从授权过程重建。refresh:true 只表示公开变化不完整，不能代替这个安全标记；若两者同在则既使旧授权失效，也重读快照。

- 提交输出批后，卡片只走步骤 topic。在线 WS、SSE、历史回放与持久化 Parts 均按当前用户、任务成员和步骤卡片授权过滤，不原样返回存储行，也不公开接收人名单。整个步骤的输出序号不因用户不同而重编。
- 对有权看步骤但无权看卡片的用户，同一 offset 只送下面的无内容刷新提示；同 ID 新版缩窄受众也适用。前端先禁用并清空旧入口，再重读所有授权过程页并从快照水位续订。不可见 Part 不给出卡片 ID、标题、URL 或业务数据。整份任务撤权时终止订阅并清缓存，不发此提示。

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","offset":"4","details":{"event":{"kind":"STEP_OUTPUT","outputSeq":"4","refresh":true}}}
```

- 两条 topic 不保证跨流顺序。卡先到只暂存，状态先到只展示等待；步骤快照中的 waitEventId 与卡相符后才可办理。同状态描述更新不重开等待。状态、移除或指派变化先禁用受影响入口，再读过程。用 stepVersion 和 lastOutputSeq 拒绝过期响应；只浏览列表或未展开步骤时无须订阅步骤。

### 4.1 变化通知中的刷新与执行授权

事务 13 提交后，`GET /v1/chat/tasks/{taskId}/events?afterFeedSeq=7&limit=1` 的一页如下。两个变化都要重读，但只有既有 s2 真正换了执行授权。判断依据是执行者 ID 集合或授权代数变化，不是数组顺序或显示名。不能把普通 refresh 当成授权变化，也不能从通知得到执行者名单。

```json
{"items":[{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"8","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"6","changes":[{"type":"step.updated","objectId":"s2","refresh":true,"executorsChanged":true},{"type":"task.updated","objectId":"task_0123456789abcdef0123456789abcdef","refresh":true}]}}}],"nextAfterFeedSeq":"8","hasMore":false}
```

事务 03 同时给新步骤上报标题和执行方，通知保留标题等公开 data 并标 refresh:true，但不标 executorsChanged。事务 10 的 status 与 statusDescription 混合上报：data 只含 status，仍须 refresh。类似地，task.updated 同时改变 title 和 participants 时，data 保留 title，顶层 refresh:true；成员名单只从授权快照读取。

### 4.2 撤卡旁路：同一游标在实时与回读中的含义

接 §2.2 的 REMOVE 备选批：它替换事务 06 的位置，不与主线的 S5 尾帧同时发生。有权看原卡的用户收到 S5 撤卡，只移除 case-page；transit-17 的状态仍由本轮等待决定。撤卡不重发旧 URL、标题或表单内容。

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","offset":"5","details":{"event":{"kind":"STEP_OUTPUT","operationId":"op-check","outputSeq":"5","type":"runtime.card","payload":{"source":"domain-agent","sourceType":"workbench.step_card","cardId":"case-page","purpose":"SAAS","action":"REMOVE","outputSeq":"5"}}}}
```

刷新时同一个 CARD Part 的公开 payload 如下。撤回标记继承原受众，不是给新用户的内容授权；未获准的用户只能收到相同 offset 的无内容刷新。按步骤游标取最新描述，不按相邻 Part 或最新操作猜测。

```json
{"source":"domain-agent","sourceType":"workbench.step_card","cardId":"case-page","purpose":"SAAS","action":"REMOVE","outputSeq":"5"}
```
