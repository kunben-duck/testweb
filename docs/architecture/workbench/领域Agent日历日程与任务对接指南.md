# 领域 Agent 登记日程与到点建单指南（POC）

**一条日程对应一个待创建的任务和一个触发时间。** Agent 在同一张日历下可一次登记多条日程。若核账和汇总需要分别建单，就登记两条日程，即使两者触发时间相同也应分开。

| 阶段 | Agent 的动作 | EX 的处理 |
| --- | --- | --- |
| 登记日程 | 为每条日程提供目标 Agent、任务内容和触发时间。登记成功后逐条告知用户。 | 返回日程 ID，暂不创建工作台任务。 |
| 到点对话 | 保存触发号以便幂等建单，按普通聊天协议返回实际回答。 | 到 `triggerAt` 为安排人新建会话和 Run；用任务详情提问，保存真实回答。 |
| 异步建单 | 任选工作台支持的渠道，用触发号作为建单请求号。 | 核实任务已提交，直接将 `taskId` 写入对应日程。 |

日历只有一个机机写入口，见[独立 OpenAPI](../../openapi/workbench-calendar-v1.json)。已存在的任务创建与同步不属于新增日历接口。POC 不提供改期、取消、绑定回调或手动补发。

## 1. 批量登记日程

Agent 通过受控网关调用 `POST /v1/internal/calendars/{calendarId}/activities`，请求头为 `Content-Type: application/json`。首次登记和重放均由内部服务在请求体顶层提供租户和安排人，EX 不再调用单独的登记授权服务。每批只对应一张日历和一位安排人。只登记一条日程也使用 `activities[]`。

**登记成功只表示日程已保存。** 如需到点自动建单，首次提交时请带上有效的 `delegationRef`。省略它也能登记，但在目标技能可用时，到点将进入 `AUTH_REQUIRED`，不会调用 Agent。请勿使用 Cookie 或访问令牌代替业务引用。

### 获取日历 ID

用户在 EX 选好日历后，Agent 从本轮普通聊天请求的**顶层**读取 `calendarId`。本例的聊天业务字段如下。

```json
{
  "skillId": "skill_tax_chat",
  "chatSessionId": "session_tax_01",
  "runId": "run_tax_arrange_01",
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
| `tenantId` | string | 是 | 日历所属租户，1–64 字符。 |
| `userId` | string | 是 | 安排人的平台用户 ID，1–64 字符。到点为该用户发起对话，任务创建时的 `owner.id` 须与其一致。 |
| `appId` | string | 否 | EX 从日历记录取得。如传入，必须与记录一致。 |
| `delegationRef` | string | 否 | 用于离线派发的非空委托业务引用。重放不更新已保存的引用。 |
| `sessionId` | string | 否 | 取普通聊天请求的 `chatSessionId`，1–64 字符。不要填下游会话号。 |
| `runId` | string | 否 | 取登记日程的那轮平台 Run ID，1–64 字符。 |
| `activities` | object[] | 是 | 至少一条。每条日程独立填写下表中的字段。 |

`sessionId` 和 `runId` 仅用于查询来源技能。EX 在同一租户、安排人、日历下匹配 `DOMAIN_AGENT` 对话。传 `runId` 时按该轮查找，同时传 `sessionId` 时还须属于该会话。仅传 `sessionId` 时只查该会话处于 `RUNNING` 的对话。省略两者或查不到匹配记录时来源技能留空，仍可按已配置的业务 Agent 映射派发。请勿传 `creationChatSkillId`。

| 每条日程的字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `name` | string | 是 | 日程标题。 |
| `startTime`、`endTime` | string | 均是 | 日历展示的起止时间，带时区偏移。EX 不从中推算触发时间。 |
| `participant` | string[] | 是 | 这条日程的业务参与人，不是共享提醒的可见名单。同租户登录用户均可查看名称和计划时间；标题不要包含敏感明细。 |
| `activityowner` | string | 否 | 日程业务负责人。省略时不推定负责人，不能凭此字段代替安排人授权。 |
| `createdBy` | string | 是 | 记录实际登记方，本例为 Agent。登记方、目标 `agentId` 和安排人 `userId` 可以不同。 |
| `content` | string | 否 | 日程说明，供展示使用。 |
| `extensions` | object | 否 | 自定义标签，例如税种、税期。 |
| `agentId` | string | 是 | 目标业务 Agent ID，非空。不填聊天技能 ID。 |
| `triggerAt` | string | 是 | 发起创建任务的日期和时间，非空，带时区偏移。每条日程仅触发一次。 |
| `taskDetail` | string | 是 | 这条日程对应的待创建任务内容，非空。到点调用 Agent 时原样作为 `query`。 |

### 一次登记三条日程

请求体和日程对象只接受上表字段，`extensions` 可携带业务字段。`participant` 必传，可为 `[]`。日程内的 ID 非空白且至多 128 字符，标题至多 300 字符。`endTime` 必须晚于 `startTime`，三种时间均带偏移且精度不细于微秒，不要求 `triggerAt` 落在展示区间内。请求体超过工作台限额返回 `413 BATCH_TOO_LARGE`。

本例中，陈某已确认展示区间，林某的用户 ID 已核实为 `u_lin`。税务 Agent 将三条日程一次提交至 `POST /v1/internal/calendars/cal_tax_01/activities`。

```json
{
  "requestId": "reg_tax_dec_batch_01",
  "tenantId": "demo",
  "userId": "u_chen",
  "appId": "finance",
  "delegationRef": "deleg_tax_01",
  "sessionId": "session_tax_01",
  "runId": "run_tax_arrange_01",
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

Agent 拿到整批成功回执后，按请求顺序将日程标题与回执中的任务内容和触发时间对应起来，在原对话中逐条说明。未提供 `delegationRef` 时应说明“日程已保存，缺少离线委托，暂时无法自动建单”。下面的示例假设已提供有效委托。

> 已在税务日历创建 3 条日程。以下均为北京时间，到点后将分别发起任务创建。
>
> | 日程 | 待创建的任务 | 触发创建时间 |
> | --- | --- | --- |
> | 申报核账 | 核对本期申报底表与总账金额。 | 2026 年 12 月 21 日 09:30 |
> | 差异汇总 | 汇总本期申报差异，生成复核清单。 | 2026 年 12 月 21 日 14:00 |
> | 资料归档 | 归档本期已复核的申报底表和凭证。 | 2026 年 12 月 23 日 10:00 |

### 失败和重试

- 整批原子提交。例如第二条遗漏 `triggerAt`，EX 返回 `400`，三条日程均不创建。修正后提交完整批次。
- 日历不存在、与 `tenantId` 不匹配或传入的 `appId` 与日历不一致时，返回 `404 CALENDAR_NOT_FOUND`。请核对请求路径和批次参数。
- 未收到回执时，用原 `requestId`、原路径和相同的完整正文（含数组顺序）重发，不拆批也不换号。已成功登记的请求返回 `200` 和原整批回执。回执中的 `PENDING`、`null` 只反映登记时的状态，不能据此重复发起建单。
- 在同一租户和日历应用内，使用原请求号更换日历、`userId`、`sessionId`、`runId`、日程内容或顺序，返回 `409 CALENDAR_REQUEST_CONFLICT`。`delegationRef` 不计入请求指纹，仅补传或换传该值仍返回原回执，不会修改原日程。

## 2. 到点后在新会话中调用 Agent

12 月 21 日 09:30，EX 首次认领“申报核账”日程，生成 `triggerId`。**在发起 HTTP 请求前，EX 已将触发号及投递参数持久化到日程。** 不同日程独立触发，分别生成自己的触发号。同一日程重试或由其他实例接管时，沿用原号和原业务参数。

| 租户 / 应用 | 触发号 | 日历 → 日程 | 当前任务 |
| --- | --- | --- | --- |
| `demo` / `finance` | `trg_40e84e7f9f8646ce84dedaa2d757d5a8` | `cal_tax_01` → `act_tax_202612_01` | `null` |

成功准入时，EX 为安排人新建带日历应用 ID 的平台会话并发起普通 Run，用户消息保存为 `taskDetail`。EX 用受保护的委托引用向可信 HTTPS 交换服务申请短期 Bearer，仅用于冻结技能的一次 HTTPS 领域聊天请求（如 `POST /api/chat`），不恢复 Cookie，不把凭据放入消息或数据库。下游须接受并校验这份受限凭据、支持触发去重；只接受浏览器 Cookie 的 Agent 不支持此方式。默认身份、无有效委托或不允许留存问答时不可作为真实自动派发环境。[部署前置](README.md#日历部署前置)列出需要联调的配置。

```json
{
  "runId": "run_check_01",
  "messageId": "msg_check_user_01",
  "sessionId": "domain_session_check_01",
  "chatSessionId": "session_check_01",
  "skillId": "skill_tax_017",
  "query": "核对本期申报底表与总账金额。",
  "scheduleTrigger": {
    "triggerId": "trg_40e84e7f9f8646ce84dedaa2d757d5a8",
    "activityId": "act_tax_202612_01"
  }
}
```

- `skillId` 是本次实际调用的技能，本例由业务 Agent `agent_tax` 映射取得。`query` 原样取自日程的 `taskDetail`。
- `runId` 是本次真实聊天 Run，`messageId` 是保存了 `taskDetail` 的用户消息 ID。本例工作台已启用，`chatSessionId` 指向新建的平台会话，`sessionId` 按普通聊天规则取下游会话。任务关联不使用这些聊天 ID。
- `scheduleTrigger` 只含日程标识 `activityId` 和触发号 `triggerId`。Agent 必须将二者连同任务详情和可信业务归属保存到后台作业，确保 SSE 结束后仍能建单。按租户、应用及触发号去重，重复投递相同内容不另起作业。同号异内容应返回冲突。

响应使用普通聊天的 `HTTP 200`、`Content-Type: text/event-stream`。例如下面两帧的正文拼成“正在核对本期申报底表与总账金额。”，作为本轮助手的真实回答进入会话历史：

```text
data: {"content":"正在核对本期申报底表"}

data: {"content":"与总账金额。","endFlag":true}

```

不用发专用受理帧。日程只由第 1 节的批量登记接口创建，到点对话不得重复登记。聊天流和工作台建单互不等待：即使文字写着“已创建”，也不能代替第 3 节的接口提交；反之，建单已成功但聊天中途断开，也不会撤销任务。

## 3. Agent 异步创建工作台任务

后台作业通过现有 `POST /v1/internal/tasks` 接口建单，使用 `Content-Type: application/json` 并沿用工作台服务间鉴权。**POC 允许每条日程自行选择建单渠道。所有渠道都用 `requestId = scheduleTrigger.triggerId`。** 建单时仍必填 `channel`，无需在日程登记请求中增加该字段。

| 可选渠道 | 建单时如何传参 |
| --- | --- |
| `AGENT`、`EXTERNAL`、`SCHEDULED` | 显式传 `owner` 和 `creator`，建议直接传 `tenantId`。省略 `sessionId` 和 `taskCreationContext`。 |
| `CHAT` | 使用有效的平台来源会话 `sessionId` 或原有签名凭据 `taskCreationContext`。可省略 `owner`、`creator`，显式传入时须匹配会话用户，且 `creator.type=USER`。 |

本例若选择 `CHAT`，可按现有建单规则提供平台 `chatSessionId=session_check_01`，不能拿 `domain_session_check_01` 当平台来源会话。同一平台会话已绑定任务时，不能再用它为另一条日程创建新任务。没有合适来源会话或凭据时，可选其他三个渠道。各渠道完整示例见[工作台机机接口第 2 节](domain-agent-machine-api.md)。

下面以 `AGENT` 建单。租户为 `demo`、应用为 `finance`，由产品创建任务，陈某负责。租户、应用与用户归属来自获授权的业务上下文，不从 `query` 猜测。

```json
{
  "requestId": "trg_40e84e7f9f8646ce84dedaa2d757d5a8",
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

示例中的 `trg_40e84e7f9f8646ce84dedaa2d757d5a8` 来自本条日程的触发上下文。不要使用整批登记请求号或另生成随机号。建单无需额外传 `triggerId` 或 `activityId`。`responsibleAgent.id` 填工作台业务 Agent ID。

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

EX 读取已提交的建单记录，在相同租户、应用下，用建单 `requestId` 匹配日程的 `triggerId` 并核对业务归属。**首次关联和对账补写均不按 `channel` 过滤。** 本例用 `(demo, finance, trg_40e84e7f9f8646ce84dedaa2d757d5a8)` 唯一定位到日程 `act_tax_202612_01`。EX 将真实 `taskId` 写到该日程，Agent 无需再发绑定回调。

| 12 月 21 日 09:30 建单确认后 | 日程的投递状态 | 关联的工作台任务 |
| --- | --- | --- |
| 申报核账 `act_tax_202612_01` | `TASK_CREATED` | `task_22222222222222222222222222222222` |
| 差异汇总 `act_tax_202612_02` | `PENDING` | `null`（当日 14:00 触发） |
| 资料归档 `act_tax_202612_03` | `PENDING` | `null`（12 月 23 日 10:00 触发） |

日程的 `TASK_CREATED` 表示工作台已建单，任务本身仍可为 `PENDING`。后续进度按现有工作台协议上报。同批日程各自到点触发，彼此不等待任务完成。

回执丢失或写回中断时按原键补写，重复关联同一任务无变化。首次关联与补写都比较**建单 CREATE 审计中的原 owner、原 responsibleAgent** 和认领时冻结的安排人、目标业务 Agent。任一不符，日程保持无任务关联，记 `FAILED` / `TASK_OWNERSHIP_CONFLICT`；不能用后来改派的负责人或 Agent 补过授权，也不回滚已提交的任务。无匹配触发或已有关联不覆盖，不按标题、时间或聊天内容猜测。聊天准入提交后即使崩溃在真正发 HTTP 之前，EX 也不会自动重发该 Run，只做核实。触发号不是授权凭据。
