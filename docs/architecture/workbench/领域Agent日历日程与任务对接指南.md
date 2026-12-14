# 领域 Agent 登记日程与到点建单指南（POC）

**一条日程对应一个待创建的任务和一个触发时间。** Agent 在同一张日历下可一次登记多条日程。若核账和汇总需要分别建单，就登记两条日程，即使两者触发时间相同也应分开。

| 阶段 | Agent 的动作 | EX 的处理 |
| --- | --- | --- |
| 登记日程 | 为每条日程提供目标 Agent、任务内容和触发时间。登记成功后逐条告知用户。 | 返回日程 ID，暂不创建工作台任务。 |
| 到点受理 | 保存该日程的触发号和建单所需信息，确认已受理。 | 按日程的 `triggerAt` 发起调用，重试沿用原触发号。 |
| 异步建单 | 任选工作台支持的渠道，用触发号作为建单请求号。 | 核实任务已提交，直接将 `taskId` 写入对应日程。 |

日程登记、定时受理和自动关联均为拟议能力。POC 暂不提供改期、取消或手动补发接口。

## 1. 批量登记日程

Agent 调用 `POST /v1/internal/calendars/{calendarId}/activities`，请求头为 `Content-Type: application/json`。沿用服务间鉴权，无需传递用户的对话凭据。每次请求只对应一张日历。只登记一条日程也使用 `activities[]`。

### 获取日历 ID

用户在 EX 选好日历后，Agent 从本轮普通聊天请求的**顶层**读取 `calendarId`。本例的聊天业务字段如下。

```json
{
  "skillId": "skill_tax_chat",
  "query": "在税务日历安排 12 月 21 日 09:30 核账、14:00 汇总差异，12 月 23 日 10:00 归档申报资料。核账和汇总这两条日程也让林某查看。",
  "calendarId": "cal_tax_01"
}
```

将这个 ID 原样放入登记路径。不要从日历名称、`skillId` 或对话文字猜 ID。没有收到有效 ID 时，提示用户在 EX 创建或选择日历后重新发起安排。Agent 不负责建卡或查询卡片列表。若任务内容或触发时间不明确，先向用户确认，再登记日程。

### 请求参数

| 位置 / 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| 路径 `calendarId` | string | 是 | 本批所有日程所属的日历卡片 ID，正文不用重复传。 |
| `requestId` | string | 是 | **整批登记**的唯一请求号。回执丢失时保留原号及整个请求内容。 |
| `activities` | object[] | 是 | 至少一条。每条日程独立填写下表中的字段。 |

| 每条日程的字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `name` | string | 是 | 日程标题。 |
| `startTime`、`endTime` | string | 均是 | 日历展示的起止时间，带时区偏移。EX 不从中推算触发时间。 |
| `participant` | string[] | 是 | 可查看这条日程的用户 ID 列表，不自动应用到同批其他日程。 |
| `activityowner` | string | 联调时显式传 | 日程负责人。正式必填性待确认。 |
| `createdBy` | string | 是 | 创建方标识，本例为登记日程的业务 Agent ID。 |
| `content` | string | 否 | 日程说明，供展示使用。 |
| `extensions` | object | 否 | 自定义标签，例如税种、税期。 |
| `agentId` | string | 是 | 目标业务 Agent ID，非空。不填聊天技能 ID。 |
| `triggerAt` | string | 是 | 发起创建任务的日期和时间，非空，带时区偏移。每条日程仅触发一次。 |
| `taskDetail` | string | 是 | 这条日程对应的待创建任务内容，非空。到点调用 Agent 时原样作为 `query`。 |

### 一次登记三条日程

本例中，陈某已确认展示区间，林某的用户 ID 已核实为 `u_lin`。税务 Agent 将三条日程一次提交至 `POST /v1/internal/calendars/cal_tax_01/activities`。

```json
{
  "requestId": "reg_tax_dec_batch_01",
  "activities": [
    {
      "name": "申报核账",
      "startTime": "2026-12-21T09:00:00+08:00",
      "endTime": "2026-12-21T11:00:00+08:00",
      "participant": ["u_chen", "u_lin"],
      "activityowner": "u_chen",
      "createdBy": "agent_tax",
      "content": "申报前核对基础数据。",
      "extensions": {
        "税种": "增值税",
        "税期": "2026-12"
      },
      "agentId": "agent_tax",
      "triggerAt": "2026-12-21T09:30:00+08:00",
      "taskDetail": "核对本期申报底表与总账金额。"
    },
    {
      "name": "差异汇总",
      "startTime": "2026-12-21T14:00:00+08:00",
      "endTime": "2026-12-21T17:00:00+08:00",
      "participant": ["u_chen", "u_lin"],
      "activityowner": "u_chen",
      "createdBy": "agent_tax",
      "agentId": "agent_tax",
      "triggerAt": "2026-12-21T14:00:00+08:00",
      "taskDetail": "汇总本期申报差异，生成复核清单。"
    },
    {
      "name": "资料归档",
      "startTime": "2026-12-23T10:00:00+08:00",
      "endTime": "2026-12-23T12:00:00+08:00",
      "participant": ["u_chen"],
      "activityowner": "u_chen",
      "createdBy": "agent_tax",
      "agentId": "agent_tax",
      "triggerAt": "2026-12-23T10:00:00+08:00",
      "taskDetail": "归档本期已复核的申报底表和凭证。"
    }
  ]
}
```

首次登记成功返回 `201`。EX 按请求顺序返回每条日程的回执。

```json
{
  "calendarId": "cal_tax_01",
  "activities": [
    {
      "activityId": "act_tax_202612_01",
      "version": 1,
      "triggerAt": "2026-12-21T09:30:00+08:00",
      "taskDetail": "核对本期申报底表与总账金额。",
      "dispatchStatus": "PENDING",
      "taskId": null
    },
    {
      "activityId": "act_tax_202612_02",
      "version": 1,
      "triggerAt": "2026-12-21T14:00:00+08:00",
      "taskDetail": "汇总本期申报差异，生成复核清单。",
      "dispatchStatus": "PENDING",
      "taskId": null
    },
    {
      "activityId": "act_tax_202612_03",
      "version": 1,
      "triggerAt": "2026-12-23T10:00:00+08:00",
      "taskDetail": "归档本期已复核的申报底表和凭证。",
      "dispatchStatus": "PENDING",
      "taskId": null
    }
  ]
}
```

| 响应字段 | 类型 | 说明 |
| --- | --- | --- |
| `calendarId` | string | 本批登记到的日历。 |
| `activities[].activityId`、`activities[].version` | string、integer | EX 分配的日程 ID 和登记时的日程版本。 |
| `activities[].triggerAt`、`activities[].taskDetail` | string、string | EX 已保存的触发时间和待创建任务内容。 |
| `activities[].dispatchStatus`、`activities[].taskId` | string、string 或 null | 原登记回执中分别为 `PENDING`（待触发）和 `null`（尚未建单）。 |

### 创建日程后回复用户

Agent 拿到整批成功回执后，按请求顺序将日程标题与回执中的任务内容和触发时间对应起来，在原对话中逐条说明。下面是本例的回复。

> 已在税务日历创建 3 条日程。以下均为北京时间，到点后将分别发起任务创建。
>
> | 日程 | 待创建的任务 | 触发创建时间 |
> | --- | --- | --- |
> | 申报核账 | 核对本期申报底表与总账金额。 | 2026 年 12 月 21 日 09:30 |
> | 差异汇总 | 汇总本期申报差异，生成复核清单。 | 2026 年 12 月 21 日 14:00 |
> | 资料归档 | 归档本期已复核的申报底表和凭证。 | 2026 年 12 月 23 日 10:00 |

### 失败和重试

- 整批原子提交。例如第二条遗漏 `triggerAt`，EX 返回 `400`，三条日程均不创建。修正后提交完整批次。
- EX 在处理登记和重放前均校验日历写权限。日历不存在或无权写入时，EX 拒绝整批，也不返回之前的登记回执。不要自行改用其他日历重发。
- 未收到回执时，用原 `requestId`、原路径和相同的完整正文（含数组顺序）重发，不拆批也不换号。已成功登记的请求返回 `200` 和原整批回执。回执中的 `PENDING`、`null` 只反映登记时的状态，不能据此重复发起建单。
- 同一租户、应用内，若用已成功登记的请求号改传其他日历、日程或顺序，返回 `409`，原日程不变。

## 2. 到点受理

12 月 21 日 09:30，EX 首次认领“申报核账”日程，生成 `triggerId`。**在发起 HTTP 请求前，EX 已将触发号及投递参数持久化到日程。** 不同日程独立触发，分别生成自己的触发号。同一日程重试或由其他实例接管时，沿用原号和原业务参数。

| 租户 / 应用 | 触发号 | 日历 → 日程 | 当前任务 |
| --- | --- | --- | --- |
| `demo` / `finance` | `trg_check_01` | `cal_tax_01` → `act_tax_202612_01` | `null` |

EX 调用领域聊天入口，本例为 `POST /api/chat`，使用 `Content-Type: application/json` 并协商 SSE 响应。EX 使用安排人的离线委托，不复用浏览器 Cookie。委托凭据的传输方式须由企业身份平台与 Agent 联调确定。

```json
{
  "skillId": "skill_tax_017",
  "sessionId": "sched_session_check_01",
  "messageId": "sched_msg_check_01",
  "query": "核对本期申报底表与总账金额。",
  "scheduleTrigger": {
    "triggerId": "trg_check_01",
    "activityId": "act_tax_202612_01"
  }
}
```

- `skillId` 是本次实际调用的技能，本例由业务 Agent `agent_tax` 映射取得。`query` 原样取自日程的 `taskDetail`。
- `sessionId`、`messageId` 是本例定时调用专用的下游会话和消息标识，不借用用户原对话，也不用于关联工作台任务。本例不创建聊天 Run，不传 `runId` 或私聊历史。
- `scheduleTrigger` 只含日程标识 `activityId` 和触发号 `triggerId`。Agent 必须将二者连同任务详情和可信业务归属保存到后台作业，确保 SSE 结束后仍能建单。按租户、应用及触发号去重，重复投递相同内容可重复确认受理，不另起作业。同号异内容应返回冲突。

Agent 可靠保存作业后，返回 `HTTP 200`、`Content-Type: text/event-stream`，发送以下 SSE 受理事件并以空行结束。随后可关闭连接，无须等到任务创建。

```text
data: {"type":"schedule.accepted","triggerId":"trg_check_01","status":"ACCEPTED"}

```

`schedule.accepted` 是本方案拟议、待联调的定时受理帧。EX 核对事件类型、状态和触发号。受理时 `taskId` 仍可为空。若未收到有效受理帧，不能仅凭 HTTP 200 判定成功。EX 先按原建单键核对任务，需重投时仍用原触发号。

## 3. Agent 异步创建工作台任务

后台作业通过现有 `POST /v1/internal/tasks` 接口建单，使用 `Content-Type: application/json` 并沿用工作台服务间鉴权。**POC 允许每条日程自行选择建单渠道。所有渠道都用 `requestId = scheduleTrigger.triggerId`。** 建单时仍必填 `channel`，无需在日程登记请求中增加该字段。

| 可选渠道 | 建单时如何传参 |
| --- | --- |
| `AGENT`、`EXTERNAL`、`SCHEDULED` | 显式传 `owner` 和 `creator`，建议直接传 `tenantId`。省略 `sessionId` 和 `taskCreationContext`。 |
| `CHAT` | 使用有效的平台来源会话 `sessionId` 或原有签名凭据 `taskCreationContext`。可省略 `owner`、`creator`，显式传入时须匹配会话用户，且 `creator.type=USER`。 |

定时调用示例中的 `sched_session_check_01` 是下游会话，不能作为 `CHAT` 的平台来源会话。同一平台会话已绑定任务时，不能再用它为另一条日程创建新任务。没有合适来源会话或凭据时，可选其他三个渠道。各渠道完整示例见[工作台机机接口第 2 节](domain-agent-machine-api.md)。

下面以 `AGENT` 建单。租户为 `demo`、应用为 `finance`，由产品创建任务，陈某负责。租户、应用与用户归属来自获授权的业务上下文，不从 `query` 猜测。

```json
{
  "requestId": "trg_check_01",
  "channel": "AGENT",
  "tenantId": "demo",
  "appId": "finance",
  "appName": "财务工作台",
  "locale": "zh",
  "title": "核对本期申报底表与总账金额",
  "owner": {"id": "u_chen", "name": "陈某"},
  "creator": {"type": "PRODUCT", "id": "finance", "name": "财务工作台"},
  "responsibleAgent": {"id": "agent_tax", "name": "税务助手"},
  "executingAgents": [],
  "status": "PENDING",
  "agentExecutionStatus": "IDLE"
}
```

示例中的 `trg_check_01` 来自本条日程的触发上下文。不要使用整批登记请求号或另生成随机号。建单无需额外传 `triggerId` 或 `activityId`。`responsibleAgent.id` 填工作台业务 Agent ID。

首次创建返回 `HTTP 201`。**同一次建单重试必须保留原渠道。** 工作台将 `channel` 计入请求内容。同租户、同应用下以原请求号和相同内容重试，返回 `HTTP 200` 和原建单结果。成功后将上例改为 `EXTERNAL` 并用原号重发，会返回 `409 CREATE_KEY_CONFLICT`。

```json
{
  "taskId": "task_22222222222222222222222222222222",
  "status": "PENDING",
  "taskVersion": "1",
  "assignmentVersion": "1",
  "feedSeq": "1"
}
```

## 4. EX 直接关联日程与任务

EX 读取已提交的建单记录，在相同租户、应用下，用建单 `requestId` 匹配日程的 `triggerId` 并核对业务归属。**首次关联和对账补写均不按 `channel` 过滤。** 本例用 `(demo, finance, trg_check_01)` 唯一定位到日程 `act_tax_202612_01`。EX 将真实 `taskId` 写到该日程，Agent 无需再发绑定回调。

| 12 月 21 日 09:30 建单确认后 | 日程的投递状态 | 关联的工作台任务 |
| --- | --- | --- |
| 申报核账 `act_tax_202612_01` | `TASK_CREATED` | `task_22222222222222222222222222222222` |
| 差异汇总 `act_tax_202612_02` | `PENDING` | `null`（当日 14:00 触发） |
| 资料归档 `act_tax_202612_03` | `PENDING` | `null`（12 月 23 日 10:00 触发） |

日程的 `TASK_CREATED` 表示工作台已建单，任务本身仍可为 `PENDING`。后续进度按现有工作台协议上报。同批日程各自到点触发，彼此不等待任务完成。

建单成功后若回执丢失或关联写入中断，EX 按原键核对并补写。重复关联同一任务不产生变化。查不到匹配触发、归属不符、日程已关联另一任务或任务已绑定其他日程时，EX 不写入、不覆盖，不按标题或时间猜测。触发号只用于幂等和匹配，不授予权限。本规则只用于日历触发，其他工作台建单的请求号约定不变。
