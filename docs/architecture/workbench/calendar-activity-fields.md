# 工作台日历与日程字段设计指南

本文供产品、领域 Agent、EX 和前端核对拟议的 POC 设计。第 1、2 节保留原始业务字段名和必填口径，包括 `calendarname` 和 `activityowner` 的原始拼写。第 3 节说明定时建单所需的日程字段。接口与存储仍待实现。

**一张日历可以有多条日程，每条日程只安排一个任务、一个触发时间。** 用户创建并选择日历，Agent 在选中的日历下批量登记日程。需要独立建单的工作分成不同日程，即使它们的触发时间相同。EX 到点发起建单，确认建单后把真实 `taskId` 直接写回对应日程。

## 1. 日历卡片字段

| 原始字段 | 中文名 | 必填 | 建议类型 | 来源与用途 | 示例 |
| --- | --- | --- | --- | --- | --- |
| `calendarId` | 日历 ID | 是 | 字符串 | 前端建卡时不传。EX 保存成功后生成并返回，后续可从当前用户的可见列表取得。 | `cal_tax_01` |
| `calendarname` | 日历名称 | 是 | 字符串 | 用户建卡时填写的展示标题。同名卡片以各自 ID 区分。 | 税务日历 |

日历创建人来自建卡时的登录身份，与 Agent 登记日程时的 `createdBy` 分开。日历 ID 只用于标识卡片，EX 另行核验写入权限。

## 2. 日程基本字段

| 原始字段 | 中文名 | 必填 | 建议类型 | 来源与用途 | 示例 |
| --- | --- | --- | --- | --- | --- |
| `activityId` | 日程主键 ID | 是 | 字符串 | 由 EX 首次登记时分配并返回，全局唯一。Agent 登记时不传。 | `act_tax_202612_01` |
| `name` | 日程名称 | 是 | 字符串 | 创建方提供，用作日历时间轴和日程详情的标题。 | 申报核账 |
| `startTime` | 日程开始时间 | 是 | 带时区的时间字符串 | 日程展示区间起点，不自动触发建单。 | `2026-12-21T09:00:00+08:00` |
| `endTime` | 日程结束时间 | 是 | 带时区的时间字符串 | 日程展示区间终点，不改变任务的执行状态。 | `2026-12-21T11:00:00+08:00` |
| `participant` | 参与人 | 是 | 用户 ID 数组（建议） | 创建方提供参与人。EX 按登录用户及租户校验日程可见性，前端只展示获准读取的日程。参与不授予管理权。 | `["u_chen","u_lin"]` |
| `activityowner` | 日程负责人 | **未指定** | 主体 ID（可用主体类型待定） | 拥有日程管理权。原需求没有标注必填性，缺省时不推定为创建人。 | `u_chen` |
| `createdBy` | 创建人／创建方 | 是 | 主体 ID 字符串 | 记录实际创建日程的用户、系统或 Agent 的 ID。用于说明来源，不授予日程管理权或离线执行权限。 | `agent_tax` |
| `content` | 日程描述 | 否 | 字符串 | 日程详情页展示的说明。定时调用的 `query` 取自 `taskDetail`。 | 申报前核对基础数据。 |
| `/`（原表占位） | 业务扩展字段预留 | 否 | JSON 对象（建议） | 用于税种、子公司、税期等标签。原需求尚未命名，本文示例暂用 `extensions`，不把 `/` 作为出站字段。 | `{"税种":"增值税","税期":"2026-12"}` |

本期移除日程类型编码 `activityCategoryCode`，不传、不存，也不要求在扩展字段中补填。

例如，陈某通过对话请税务 Agent 登记日程，林某只参与查看。`createdBy=agent_tax` 表示 Agent 执行登记，`activityowner=u_chen` 表示陈某管理日程，`participant=["u_chen","u_lin"]` 表示两人可见。到点调用 Agent 使用**安排日程的用户**的离线委托，不能从创建方、负责人或参与人推定授权。查看关联任务的权限仍由工作台独立校验。

## 3. 日程上的任务与触发字段

### 3.1 Agent 提交的字段

前端通过 Runs 的 `metadata.calendarId` 传递用户选中的日历。领域 Agent 从聊天报文顶层读取 `calendarId`，调用 `POST /v1/internal/calendars/{calendarId}/activities`。整批共用一个登记 `requestId`。在 `activities[]` 中，每条日程除基本字段外还需要填写以下三个非空字段。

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
| `creationChatSkillId` | EX 从创建日程那轮对话的实际出站路由取得。无可信来源时为空，后续编辑不改变此值。 |
| `dispatchSkillId` | 首次投递按租户内的 `agentId` 映射选择技能。仅在没有映射时使用 `creationChatSkillId`，两者均无则不投递。首次确定后重试不换技能。 |
| `triggerId` | 登记时为空。EX 到点首次认领时为每条日程独立生成并持久化。Agent 在任一渠道建单时均以此作为 `requestId`，重试及接管沿用原号、原渠道和业务参数。 |
| `taskId` | 初始为 `null`。EX 核对已提交任务的租户、应用、业务归属和触发号后写入。首次写入和对账补写均不按 `channel` 过滤。重复关联同一任务不产生变化，已有关联时不能覆盖为其他任务。 |

POC 不提供日程改期或取消。后续扩展时，仅允许在认领前变更触发时间或取消。已发出的指令不能通过修改、删除日程撤回。

## 4. 日程展示示例

以下示意有权查看这三条日程和关联任务的用户在 **12 月 21 日 10:00（北京时间）** 看到的数据。EX 在 09:30 首次认领“申报核账”时生成 `trg_check_01`，Agent 用 `requestId=trg_check_01` 成功建单。此时另外两条日程仍待触发。POC 的日历卡片列表只返回卡片 ID 和名称，未包含下列详情。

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

## 5. 接口定稿前需确认

- `activityowner` 是否必填？系统或 Agent 创建时由谁指定负责人？负责人是否须列入 `participant`，参与人列表能否为空？在这些规则确认前，不新增默认授权。
- 用户、系统和 Agent 的 ID 可能重名时，如何区分主体类型？
- 业务扩展对象的正式字段名、允许的数据类型和标签展示规则是什么？
- 时间格式和时区如何统一？起止时间能否相同？`triggerAt` 是否必须落在展示区间内？示例不额外限定这些校验。
