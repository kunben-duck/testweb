# 工作台日历与日程字段设计指南

本文供产品、领域 Agent、EX 和前端核对 POC 字段。第 1、2 节保留原始业务字段名，包括 `calendarname` 和 `activityowner` 的原始拼写。请求/回执与提醒的可解析类型见[日历 OpenAPI](../../openapi/workbench-calendar-v1.json)；部署前置和迁移入口见[README](README.md#日历部署前置)。

**一张日历可以有多条日程，每条日程只安排一个任务、一个触发时间。** 用户创建并选择日历，Agent 在选中的日历下批量登记日程。需要独立建单的工作分成不同日程，即使它们的触发时间相同。EX 到点发起建单，确认建单后把真实 `taskId` 直接写回对应日程。

## 1. 日历卡片字段

| 原始字段 | 中文名 | 必填 | 建议类型 | 来源与用途 | 示例 |
| --- | --- | --- | --- | --- | --- |
| `calendarId` | 日历 ID | 是 | 字符串 | EX 建卡时生成；同租户任一登录用户都可从列表取得，不限定创建人。 | `cal_tax_01` |
| `calendarname` | 日历名称 | 是 | 字符串 | 用户建卡时填写的展示标题。同名卡片以各自 ID 区分。 | 税务日历 |

日历创建人来自建卡时的登录身份，与 Agent 登记日程时的 `createdBy` 分开。EX 按登记请求中的 `tenantId` 和路径 `calendarId` 查找日历及所属应用。

## 2. 日程基本字段

| 原始字段 | 中文名 | 必填 | 建议类型 | 来源与用途 | 示例 |
| --- | --- | --- | --- | --- | --- |
| `activityId` | 日程主键 ID | 是 | 字符串 | 由 EX 首次登记时分配并返回，全局唯一。Agent 登记时不传。 | `act_tax_202612_01` |
| `name` | 日程名称 | 是 | 字符串 | 创建方提供，用作日历时间轴和日程详情的标题。 | 申报核账 |
| `startTime` | 计划开始时间 | 是 | 带时区的时间字符串 | 日程展示区间起点，提醒列表必返，不自动触发建单。 | `2026-12-21T09:00:00+08:00` |
| `endTime` | 日程结束时间 | 是 | 带时区的时间字符串 | 日程展示区间终点，不改变任务的执行状态。 | `2026-12-21T11:00:00+08:00` |
| `participant` | 参与人 | 是 | 用户 ID 数组（建议） | 创建方提供的业务参与人。共享提醒不按此名单过滤，也不向其他用户公开该名单。参与不授予管理权或任务读取权。 | `["u_chen","u_lin"]` |
| `activityowner` | 日程负责人 | 原需求未指定，POC 可省略 | 非空白主体 ID | 业务负责人，不授予接口权限，不用作冻结的任务 owner；缺省时不推定为创建人。 | `u_chen` |
| `createdBy` | 创建人／创建方 | 是 | 主体 ID 字符串 | 记录实际创建日程的用户、系统或 Agent 的 ID。用于说明来源，不授予日程管理权或离线执行权限。 | `agent_tax` |
| `content` | 日程描述 | 否 | 字符串 | 日程详情页展示的说明。定时调用的 `query` 取自 `taskDetail`。 | 申报前核对基础数据。 |
| `/`（原表占位） | 业务扩展字段预留 | 否 | JSON 对象 | POC 接口名为 `extensions`，用于税种、子公司、税期等标签，不接受 `/` 作为字段名。 | `{"税种":"增值税","税期":"2026-12"}` |

本期移除日程类型编码 `activityCategoryCode`，不传、不存，也不要求在扩展字段中补填。

例如，陈某通过对话请税务 Agent 登记日程。`createdBy=agent_tax` 表示 Agent 执行登记，`activityowner=u_chen` 表示陈某管理日程，`participant=["u_chen","u_lin"]` 表示陈某和林某参与，不表示只有两人能看提醒。到点调用 Agent 使用安排人的离线委托；查看任务详情由工作台独立授权。

## 3. 日程上的任务与触发字段

### 3.1 Agent 提交的字段

前端通过 Runs 的 `metadata.calendarId` 传递用户选中的日历。领域 Agent 从聊天报文顶层读取 `calendarId`，经受控网关调用 `POST /v1/internal/calendars/{calendarId}/activities`。批次顶层参数见下表。

| 字段 | 必填 | 含义 | 示例 |
| --- | --- | --- | --- |
| `requestId` | 是 | 整批共用的登记请求号。 | `reg_tax_dec_batch_01` |
| `tenantId` | 是 | 日历所属租户，1–64 字符。 | `demo` |
| `userId` | 是 | 安排人和预期任务 owner 的用户 ID，1–64 字符。 | `u_chen` |
| `appId` | 否 | 省略时取日历所属应用，提供时须与日历一致。 | `finance` |
| `delegationRef` | 否 | 非空的离线委托业务引用。登记可省略，到点派发需有有效委托。 | `deleg_tax_01` |
| `sessionId` | 否 | 原对话的平台 `chatSessionId`，1–64 字符。 | `session_tax_01` |
| `runId` | 否 | 原对话的 Run ID，1–64 字符。 | `run_tax_arrange_01` |
| `activities` | 是 | 至少一条日程，按请求顺序返回回执。 | 见下文 |

在 `activities[]` 中，每条日程除基本字段外还需要填写以下三个非空字段。

| 字段 | 必填 | 类型 | 含义 | 示例 |
| --- | --- | --- | --- | --- |
| `agentId` | 是 | 字符串 | 到点接受建单指令的目标业务 Agent ID，与聊天技能 ID 分开。 | `agent_tax` |
| `taskDetail` | 是 | 字符串 | 待创建任务的具体内容。EX 到点将原文作为 `query` 发给 Agent。 | 核对本期申报底表与总账金额。 |
| `triggerAt` | 是 | 带时区偏移的时间字符串 | EX 发起建单的约定时间。任务实际创建时间以工作台提交记录为准。 | `2026-12-21T09:30:00+08:00` |

登记成功后，EX 按请求顺序返回各日程的 `activityId`、`version`、`taskDetail`、`triggerAt`、`dispatchStatus` 和 `taskId`。Agent 逐条告知用户已安排的工作和触发时间。任一条缺少必要信息时整批不登记。完整请求见[领域 Agent 对接指南](领域Agent日历日程与任务对接指南.md)。

### 3.2 EX 维护的字段

| 日程字段 | 产生时机与用途 |
| --- | --- |
| `version` | 日程版本，初始值为 `1`。并发认领时与投递状态一起校验。 |
| `dispatchStatus` | 日程的建单投递状态。登记时为 `PENDING`，确认真实任务后为 `TASK_CREATED`。任务进展由工作台维护。 |
| `creationChatSkillId` | EX 按同一租户、安排人和日历查询 `DOMAIN_AGENT` 来源技能。传 `runId` 时按该轮查询，若还传 `sessionId` 则须匹配该会话。仅传 `sessionId` 时查该会话的 `RUNNING` 对话。无匹配来源时为空，调用方不能直接填写。 |
| `dispatchSkillId` | 首次投递按租户内的 `agentId` 映射选择技能。仅在没有映射时使用 `creationChatSkillId`，两者均无则不投递。首次确定后重试不换技能。 |
| `triggerId` | 登记时为空。EX 到点首次认领时为每条日程独立生成并持久化。Agent 在任一渠道建单时均以此作为 `requestId`，重试及接管沿用原号、原渠道和业务参数。 |
| 触发会话引用 `sessionId/runId`（内部） | 到点首次启动普通聊天时关联安排人名下的新会话与本轮 Run；同一触发接管时复用。消息原文和助手输出保存在普通聊天历史，不复制进日程，也不随共享提醒返回。 |
| `taskId` | 初始为 `null`。核对已提交任务的租户、应用、触发号及创建审计的原 owner/原 Agent，不读当前可变指派。如与冻结的安排人/业务 Agent 不符则不绑定，记 `FAILED` / `TASK_OWNERSHIP_CONFLICT`。首次关联和补写均不筛 `channel`，不覆盖已有任务。 |
| `taskCreated`（提醒列表只读） | boolean，必返。依据持久关联的 `taskId` 是否非空计算，不新增存储列、不由 Agent 上报。先计算，再按查看者的任务权限决定是否返回 ID。true 表示已确认建单，不代表任务已完成。 |

POC 不提供日程改期或取消。后续扩展时，仅允许在认领前变更触发时间或取消。已发出的指令不能通过修改、删除日程撤回。

## 4. 业务数据与前端提醒的区别

下例是 **12 月 21 日 10:00（北京时间）的业务数据示意，不是共享提醒接口的响应**。第一条日程已绑定真实任务，另外两条仍待触发。日历卡片列表仅返回 ID 和名称；选中卡片后，提醒接口只投影 `activityId/name/startTime/endTime/triggerAt/taskCreated/taskId`，不含下例中的人员名单、任务正文或扩展数据。已建单但无任务权限时，提醒返回 `taskCreated:true, taskId:null`。分页响应和示例见[前端日历对接指南](前端日历对接指南.md)。

```json
{
  "calendarId": "cal_tax_01",
  "calendarname": "税务日历",
  "activities": [
    {
      "activityId": "act_tax_202612_01",
      "name": "申报核账",
      "startTime": "2026-12-21T09:00:00+08:00",
      "endTime": "2026-12-21T11:00:00+08:00",
      "participant": ["u_chen", "u_lin"],
      "activityowner": "u_chen",
      "createdBy": "agent_tax",
      "content": "申报前核对基础数据。",
      "extensions": {"税种": "增值税", "税期": "2026-12"},
      "agentId": "agent_tax",
      "triggerAt": "2026-12-21T09:30:00+08:00",
      "taskDetail": "核对本期申报底表与总账金额。",
      "dispatchStatus": "TASK_CREATED",
      "taskId": "task_22222222222222222222222222222222"
    },
    {
      "activityId": "act_tax_202612_02",
      "name": "差异汇总",
      "startTime": "2026-12-21T14:00:00+08:00",
      "endTime": "2026-12-21T17:00:00+08:00",
      "participant": ["u_chen", "u_lin"],
      "activityowner": "u_chen",
      "createdBy": "agent_tax",
      "agentId": "agent_tax",
      "triggerAt": "2026-12-21T14:00:00+08:00",
      "taskDetail": "汇总本期申报差异，生成复核清单。",
      "dispatchStatus": "PENDING",
      "taskId": null
    },
    {
      "activityId": "act_tax_202612_03",
      "name": "资料归档",
      "startTime": "2026-12-23T10:00:00+08:00",
      "endTime": "2026-12-23T12:00:00+08:00",
      "participant": ["u_chen"],
      "activityowner": "u_chen",
      "createdBy": "agent_tax",
      "agentId": "agent_tax",
      "triggerAt": "2026-12-23T10:00:00+08:00",
      "taskDetail": "归档本期已复核的申报底表和凭证。",
      "dispatchStatus": "PENDING",
      "taskId": null
    }
  ]
}
```

## 5. POC 校验口径

- `participant` 必传数组，可为空，不要求包含负责人。显式传 `activityowner` 时必须是非空白 ID。两者均不授予写权限、任务读权或下游离线权限。
- 内部登记按日程保存 `createdBy` 和 `agentId`，不比对登记主体或 Agent 白名单。预期任务 owner 取批次的 `userId`。到点仍需核验离线委托，技能已确定但缺少 `delegationRef` 时进入 `AUTH_REQUIRED`。
- 标题最多 300 字符，业务 ID 最多 128 字符。`extensions` 是可选 JSON 对象，不在共享提醒中展示。未知顶层字段和未知日程字段返回 400。
- 三种时间输入须带偏移，精度不细于微秒。`endTime > startTime`，不限制 `triggerAt` 是否在展示区间内。提醒返回 UTC，登记回执保留该批请求的触发时间文本。
