# 领域 Agent 对接指南：登记日程与到点建单（POC）

## 接口

**Agent → EX：`POST /v1/internal/calendars/{calendarId}/activities`**（拟议）

一次 EX 对话中，领域 Agent 可以规划同一日历下的一条或多条日程，**一次 POST 全部登记**。只建一条也传数组，不需要改用另一个接口。每条日程有自己的标题、起止时间、参与人和计划项。不同日历分开提交。

**登记不等于建任务。** EX 在每个计划项的 `triggerAt` 按该项的 `taskDetail` 发起工作台任务创建。POC 不提供日程修改、取消或手动补发接口。

### 请求参数

请求头：`Content-Type: application/json`。沿用已有服务间接入鉴权，无需额外传递对话凭据。

**从哪里取日历 ID？** 用户在 EX 选好日历后，Agent 从本轮普通聊天请求的**顶层**读取 `calendarId`。下面是 Agent 收到的业务字段片段：

```json
{
  "skillId":"skill_tax_chat",
  "query":"安排 12 月 21 日的申报准备，上午核账、下午汇总；再安排 12 月 23 日归档申报资料。",
  "calendarId":"cal_tax_01"
}
```

将这个 ID 原样放入登记路径。不要从日历名称、`skillId` 或对话文字猜 ID。没有收到有效 ID 时，不调用登记接口，提示用户在 EX 创建或选择日历后重新发起安排。Agent 不负责建卡或查询卡片列表。

| 位置 / 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| 路径 `calendarId` | string | 是 | 本批所有日程所属的日历卡片 ID，正文不用重复传。 |
| `requestId` | string | 是 | **整批登记**的唯一请求号，不是对话 ID、日程 ID 或定时触发号。回执丢失时保留原号及整个请求内容。 |
| `activities` | object[] | 是 | 至少一条。以下字段均属于其中一条日程。 |

| 每条日程的字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `name` | string | 是 | 这条日程的标题。 |
| `startTime`、`endTime` | string | 均是 | 日历展示的起止时间，带时区偏移；不是建任务的触发时间。 |
| `participant` | string[] | 是 | 可查看这条日程的用户 ID 列表，不自动应用到同批其他日程。 |
| `activityowner` | string | 联调时显式传 | 这条日程的负责人；正式必填性待确认。 |
| `createdBy` | string | 是 | 创建方标识，本例为登记日程的业务 Agent ID。 |
| `content` | string | 否 | 这条日程的说明，不替代计划项的任务详情。 |
| `extensions` | object | 否 | 业务自定义标签，例如税种、税期。 |
| `planItems` | object[] | 是 | 这条日程下的计划项，至少一项；每项在约定时间触发一次。 |
| `planItems[].agentId` | string | 是 | 这项任务的目标业务 Agent ID，不填聊天技能 ID。 |
| `planItems[].triggerAt` | string | 是 | 该项发起建单的日期和时间，带时区偏移。 |
| `planItems[].taskDetail` | string | 是 | 该项的具体工作，非空；到点调用 Agent 时作为 query。 |

### 示例：一次请求创建两条日程

用户说：“安排 12 月 21 日的申报准备，上午核账、下午汇总；再安排 12 月 23 日归档申报资料。”EX 调用税务 Agent 一次，Agent 将规划好的两条日程放在同一个请求中。

**请求：** `POST /v1/internal/calendars/cal_tax_01/activities`

```json
{
  "requestId": "reg_tax_dec_batch_01",
  "activities": [
    {
      "name": "12 月纳税申报准备",
      "startTime": "2026-12-21T09:00:00+08:00",
      "endTime": "2026-12-21T17:00:00+08:00",
      "participant": [
        "u_chen",
        "u_lin"
      ],
      "activityowner": "u_chen",
      "createdBy": "agent_tax",
      "content": "核对本期底表并汇总差异。",
      "extensions": {
        "税种": "增值税",
        "税期": "2026-12"
      },
      "planItems": [
        {
          "agentId": "agent_tax",
          "triggerAt": "2026-12-21T09:30:00+08:00",
          "taskDetail": "核对本期申报底表与总账金额。"
        },
        {
          "agentId": "agent_tax",
          "triggerAt": "2026-12-21T14:00:00+08:00",
          "taskDetail": "汇总本期申报差异，生成复核清单。"
        }
      ]
    },
    {
      "name": "12 月申报资料归档",
      "startTime": "2026-12-23T10:00:00+08:00",
      "endTime": "2026-12-23T12:00:00+08:00",
      "participant": [
        "u_chen"
      ],
      "activityowner": "u_chen",
      "createdBy": "agent_tax",
      "planItems": [
        {
          "agentId": "agent_tax",
          "triggerAt": "2026-12-23T10:00:00+08:00",
          "taskDetail": "归档本期已复核的申报底表和凭证。"
        }
      ]
    }
  ]
}
```

**响应：** 首次登记成功返回 `201`。EX 按请求顺序返回各条日程的 `activityId`，并在各自的 `planItems` 内按原顺序返回计划项 ID。

```json
{
  "calendarId": "cal_tax_01",
  "activities": [
    {
      "activityId": "act_tax_202612_01",
      "version": 1,
      "planItems": [
        {
          "planItemId": "pi_check",
          "version": 1,
          "dispatchStatus": "PENDING",
          "taskId": null
        },
        {
          "planItemId": "pi_summary",
          "version": 1,
          "dispatchStatus": "PENDING",
          "taskId": null
        }
      ]
    },
    {
      "activityId": "act_tax_202612_02",
      "version": 1,
      "planItems": [
        {
          "planItemId": "pi_archive",
          "version": 1,
          "dispatchStatus": "PENDING",
          "taskId": null
        }
      ]
    }
  ]
}
```

| 响应字段 | 类型 | 说明 |
| --- | --- | --- |
| `calendarId` | string | 本批登记到的日历。 |
| `activities[].activityId`、`activities[].version` | string、integer | EX 分配的日程 ID 和登记时的日程版本。 |
| `activities[].planItems[].planItemId`、`version` | string、integer | 该日程下各计划项的 ID 和登记时的计划项版本。 |
| `activities[].planItems[].dispatchStatus`、`taskId` | string、string 或 null | 原登记回执中分别为 `PENDING`（待触发）和 `null`（尚未建单）。 |

日历现在展示 **2 条日程**。EX 分别在 21 日 09:30、21 日 14:00、23 日 10:00 发起建单。两条日程一起登记，不代表三项任务要同时执行。

### 失败和重试

- 整批要么全部登记，要么一条都不登记。例如第二条遗漏 `triggerAt`，返回 `400`，第一条也不创建；修正后提交完整批次。
- 路径中的日历 ID 不是授权凭据。日历不存在或本次调用无权写入时，EX 拒绝整批，不返回之前的登记回执；不要自行改用其他日历重发。
- 未收到回执时，用原 `requestId`、原路径和相同的完整正文（含数组顺序）重发，不拆批也不换号。已成功登记的请求返回 `200` 和原整批回执，不重复安排任务。
- 同一租户、应用内，若用已成功登记的请求号改传其他日历、日程或顺序，返回 `409`；不覆盖原日程。

## 到点调用、异步建单与日程关联

下面两跳发生在日程已经登记之后。第一跳复用领域聊天入口，定时触发参数与受理回执为拟议契约；第二跳复用工作台现有建单接口。计划项自动关联是本次日历设计，不是现行工作台接口单独提供的能力。

#### 第一步：09:30，EX 调用税务 Agent

沿用“税务日历”的上午核账计划项。登记日程时它还没有任务。**在发起 HTTP 请求之前**，EX 已保存下面的对应关系：

| 租户 / 应用 | 触发号 | 日历 → 日程 → 计划项 | 当前任务 |
| --- | --- | --- | --- |
| `demo` / `finance` | `trg_check_01` | `cal_tax_01` → `act_tax_202612_01` → `pi_check` | `null` |

**EX → Agent 请求：** `POST /api/chat`（本例使用领域聊天入口的默认路径）。`Content-Type: application/json`，本例协商 SSE 响应。EX 按安排人的离线委托调用，不复用浏览器 Cookie；委托凭据的传输方式须由企业身份平台与 Agent 联调确定。以下是本场景拟议的完整业务请求体：

```json
{
  "skillId": "skill_tax_017",
  "sessionId": "sched_session_check_01",
  "messageId": "sched_msg_check_01",
  "query": "核对本期申报底表与总账金额。",
  "scheduleTrigger": {
    "triggerId": "trg_check_01",
    "activityId": "act_tax_202612_01",
    "planItemId": "pi_check"
  }
}
```

- `skillId` 是本次实际调用的技能，本例由业务 Agent `agent_tax` 映射取得。`query` 原样取自该计划项的 `taskDetail`。
- `sessionId`、`messageId` 是本例定时调用专用的下游会话和消息标识，不借用用户原对话，也不用于关联工作台任务。本例不创建聊天 Run，不传 `runId` 或私聊历史。
- `scheduleTrigger` 是拟新增的定时场景字段。`activityId` 和 `planItemId` 指明业务对象；**Agent 必须把 `triggerId` 连同任务详情和业务归属保存到后台作业**，不能在 SSE 结束时丢弃它。

**Agent → EX 响应示例：** `HTTP 200`，`Content-Type: text/event-stream`。以下是一条完整的 SSE 受理事件，以空行结束；发送后可关闭连接，无须等到任务创建：

```text
data: {"type":"schedule.accepted","triggerId":"trg_check_01","status":"ACCEPTED"}

```

`schedule.accepted` 是**本方案拟议、待联调**的定时受理帧，不是普通聊天已有的工作台建单回执。Agent 在可靠保存作业后才确认；EX 核对回传的触发号。此时 `taskId` 仍可为空。若未收到有效受理帧，不能仅凭 HTTP 200 判定成功；重投仍用原触发号，Agent 不为同一触发另起作业。

#### 第二步：Agent 异步调用工作台创建任务

**Agent → EX 请求：** `POST /v1/internal/tasks`（现有接口），`Content-Type: application/json`，沿用工作台服务间鉴权。以下是后台作业的完整建单请求体。本例租户为 `demo`、应用为 `finance`，按该应用登记为产品创建、陈某负责；租户、应用与用户归属来自获授权的业务上下文，不从 `query` 猜测。

```json
{
  "requestId": "trg_check_01",
  "channel": "SCHEDULED",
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

**日程触发的建单必须使用 `requestId = scheduleTrigger.triggerId`，并填 `channel=SCHEDULED`。** 不要使用批量登记日程时的请求号，也不要另生成随机号。建单不再传 `triggerId`、`activityId` 或 `planItemId`，也不传聊天 `sessionId` 或 `taskCreationContext`。`responsibleAgent.id` 填工作台业务 Agent ID，不填聊天技能 ID。

**EX → Agent 响应：** 首次创建 `HTTP 201`。同租户、同应用下以原请求号和相同内容重试，返回 `HTTP 200` 和同一份原始回执；同键不同内容返回 `409 CREATE_KEY_CONFLICT`，不能靠换号再建。

```json
{
  "taskId": "task_22222222222222222222222222222222",
  "status": "PENDING",
  "taskVersion": "1",
  "assignmentVersion": "1",
  "feedSeq": "1"
}
```

#### 第三步：EX 把已提交的任务关联回计划项

EX 用**已提交的工作台建单记录**核对渠道和归属：在相同租户、应用下，用该记录的 `requestId` 匹配先前保存的 `triggerId`。本例用 `(demo, finance, trg_check_01)` 唯一找到 `pi_check`；其父日程早已是 `act_tax_202612_01`。EX 将真实 `taskId` 写到该计划项，不需要 Agent 再发一次绑定回调。

| 09:30 建单确认后 | 投递状态 | 关联的工作台任务 |
| --- | --- | --- |
| 申报准备 / 上午核账 `pi_check` | `TASK_CREATED` | `task_22222222222222222222222222222222` |
| 同一日程 / 下午汇总 `pi_summary` | `PENDING` | `null`（14:00 才触发，使用另一个触发号） |

计划项的 `TASK_CREATED` 表示“已建单”，不是“任务已完成”；任务本身仍可为 `PENDING`。如果建单成功但回执丢失或关联写入中断，EX 按原键核对并补写。重复关联同一任务不产生变化；查不到匹配触发、归属不符或已关联另一任务时不写、不覆盖，不按标题或时间猜测。触发号不是授权凭据。本规则只用于日历触发，不改变其他工作台建单的请求号约定。
