# 工作台日历与日程设计（POC）

**一条日程安排一个任务，只触发一次。** 一个日历可以有多条日程。每条日程直接保存目标 Agent、待创建的任务内容和触发创建时间。到点前工作台没有占位任务。实际建单成功后，EX 把唯一的 `taskId` 写回这条日程。

需要独立建单的工作拆成多条日程，哪怕它们在同一时间触发。若只是同一任务里的多个执行步骤，仍建一条日程，建单后由工作台管理分组和步骤。

本 POC 的四个 HTTP 操作见[独立 OpenAPI](../../openapi/workbench-calendar-v1.json)，启用条件见[部署前置](README.md#日历部署前置)。字段见[日历与日程字段指南](calendar-activity-fields.md)，联调分别看[前端日历对接指南](前端日历对接指南.md)和[领域 Agent 日程登记与建单指南](领域Agent日历日程与任务对接指南.md)。既有 Runs、任务详情、建单与任务同步不计入日历操作数。

```mermaid
sequenceDiagram
    participant U as 前端
    participant E as EX
    participant A as 领域 Agent
    participant W as 工作台
    U->>E: 选择日历并发起对话
    E->>A: 传递 calendarId 和用户要求
    A->>E: 批量登记日程、任务内容和触发时间
    E-->>A: 返回每条日程的登记回执
    A-->>E: 逐条说明待创建任务与触发时间
    E-->>U: 展示对话回答
    loop 每条日程独立到点
        E->>E: 保存该日程的 triggerId
        E->>E: 为安排人新建会话和 Run，用户消息取 taskDetail
        E->>A: 按 skillId 直连，附上 activityId 和 triggerId
        A-->>E: 普通聊天流写入本次会话的助手回答（不作为创建回执）
        A->>W: 选择建单渠道，requestId 取 triggerId
        W-->>A: 返回 taskId
        E->>W: 按触发号与归属核对已提交记录
        W-->>E: 确认 taskId
        E->>E: 将 taskId 写回该日程
    end
    U->>E: 按所选 calendarId 查询提醒（无需原对话在线）
    E-->>U: 名称、计划开始时间、是否已建单；有权查看才返回任务 ID
    U->>W: 按 taskId 打开对应任务，重新校验工作台权限
```

## 1. 用户在一次对话里安排三件事

陈某选择自己创建的“税务日历”，告诉税务助手“在税务日历安排 12 月 21 日 09:30 核账、14:00 汇总差异，12 月 23 日 10:00 归档申报资料。我负责核账和归档，林某负责汇总，核账和汇总都通知我们两人。”

本例假设陈某已确认三段展示区间，Agent 将三件需要独立建单的工作拆成三条日程。安排成功后，Agent 向用户逐条说明**要创建什么任务、何时发起创建**。以下时间均为北京时间。

| 日程 | 日历展示区间 | 待创建的任务 | 触发创建时间 |
| --- | --- | --- | --- |
| 申报核账 | 12 月 21 日 09:00–11:00 | 核对本期申报底表与总账金额。 | 12 月 21 日 09:30 |
| 差异汇总 | 12 月 21 日 14:00–17:00 | 汇总本期申报差异，生成复核清单。 | 12 月 21 日 14:00 |
| 资料归档 | 12 月 23 日 10:00–12:00 | 归档本期已复核的申报底表和凭证。 | 12 月 23 日 10:00 |

“申报核账”在日历上占用 12 月 21 日 09:00 至 11:00 的时段，09:30 才触发建单。假设 10:00 核账任务已创建，只有第一条日程有 `taskId`。即使核账任务仍在执行，14:00 的汇总也会按时触发。POC 仅支持指定时间触发一次，不处理周期和前后依赖。日程展示结束不改变任务进度。

## 2. 登记日程

### 2.1 选择日历并发起对话

1. 前端调用 `POST /v1/chat/calendars`，提交 `{"calendarname":"税务日历","appId":"finance"}`。EX 从登录上下文取得租户和建卡人，保存前端指定的应用。选择已有日历时，前端通过 `GET /v1/chat/calendars` 获取当前租户的**全部**日历。列表只返回卡片 ID 和名称，不按应用、建卡人、日程负责人或参与人过滤，不跨租户、不开放匿名读取。
2. 前端调用现有 `POST /v1/chat/runs`，将所选 ID 放入 `metadata.calendarId`。本例通过 `targetType=DOMAIN_AGENT`、`targetId=skill_tax_chat` 指定普通聊天技能。已绑定任务的会话继续遵循工作台路由。
3. EX 将 `calendarId` 传到普通领域聊天请求顶层。缺少有效 ID 时请用户选卡，任务或触发时间不清楚时先向用户确认。Run 回执只表示对话已开始。

### 2.2 一次提交日程、任务内容和触发时间

Agent 通过受控网关调用 `POST /v1/internal/calendars/{calendarId}/activities`。同一张日历下可一次提交多位负责人各自的日程。批次顶层只需填写 `requestId` 和 `activities`，并在每条日程中填写 `activityowner`。EX 从日历读取租户和应用。每条日程除基本字段外还需填写下列三个字段。

| 日程字段 | 含义 | 取值规则 |
| --- | --- | --- |
| `agentId` | 到点负责建单的业务 Agent | 非空业务 ID。EX 负责解析实际调用的技能。 |
| `taskDetail` | 待创建的任务内容 | 非空文本。EX 到点将其原样作为 `query`，日程的 `content` 只作展示。 |
| `triggerAt` | 触发创建时间 | 明确日期、时间和时区偏移，与展示区间 `startTime`、`endTime` 分开保存。 |

下面是只登记“申报核账”的独立示例。路径为 `POST /v1/internal/calendars/cal_tax_01/activities`。三条一起登记的完整报文见[领域 Agent 指南](领域Agent日历日程与任务对接指南.md)。

```json
{
  "requestId": "reg_tax_check_01",
  "activities": [
    {
      "name": "申报核账",
      "startTime": "2026-12-21T09:00:00+08:00",
      "endTime": "2026-12-21T11:00:00+08:00",
      "participant": ["u_chen", "u_lin"],
      "activityowner": "u_chen",
      "createdBy": "agent_tax",
      "content": "申报前核对基础数据。",
      "extensions": {"税种": "增值税", "税期": "2026-12"},
      "agentId": "agent_tax",
      "taskDetail": "核对本期申报底表与总账金额。",
      "triggerAt": "2026-12-21T09:30:00+08:00"
    }
  ]
}
```

EX 按日历 ID 读取建卡时保存的应用，校验整批数据后一次提交。首次成功返回 `201`，日程与请求顺序一致。每条日程只分配一个 `activityId`，此时还没有触发号或真实任务。

```json
{
  "calendarId": "cal_tax_01",
  "activities": [
    {
      "activityId": "act_tax_202612_01",
      "version": 1,
      "taskDetail": "核对本期申报底表与总账金额。",
      "triggerAt": "2026-12-21T09:30:00+08:00",
      "dispatchStatus": "PENDING",
      "taskId": null
    }
  ]
}
```

**创建日程成功后，Agent 在原对话逐条回复。** 例如“已在税务日历创建‘申报核账’日程。北京时间 12 月 21 日 09:30 将发起任务创建，内容是核对本期申报底表与总账金额。”前端沿用聊天回答展示，用户可以关闭页面。

### 2.3 登记失败或回执丢失

- 缺少批次必填字段或任一日程字段不合法，返回 `400`，整批不写入。日历不存在时，返回 `404 CALENDAR_NOT_FOUND`。
- 登记 `requestId` 标识整批。回执丢失时，沿用原路径、请求号和有序请求体重发。EX 在同一租户、应用内按登记请求号去重，重放成功返回 `200` 和原始回执。即使日程已触发，原始回执也不会变成实时状态。
- 同一登记键下，EX 按日历、解析后的安排人和有序日程内容比对请求。任一项不同，返回 `409 CALENDAR_REQUEST_CONFLICT`。重放不会修改已登记的日程。调度重试不重新登记日程。

### 2.4 按日历查可见提醒，按工作台权限打开任务（本期）

调用 `GET /v1/chat/calendars/{calendarId}/activities` 时，EX 在当前租户内逐条判断日程可见性。**日历创建人**（`fin_ex_wb_calendar_t.created_by`）可查看该日历的全部提醒。其他用户只能查看自己是**安排人**（`arranger_id`）或列入该条 **`participant`** 数组的日程。参与人按完整用户 ID 匹配。仅是日程的登记方（`createdBy`）、负责人（`activityowner`）或关联任务成员不会额外获得日程查看权限。

- 先筛选当前用户可见的日程，再按 `(startTime, activityId)` 升序分页，不按日期或建单状态过滤。可选 `limit` 默认 50，范围 1–200。`cursor` 绑定租户、日历和当前用户，取完返回 `nextCursor:null`。未知或跨租户日历统一返回 `404`，非法参数或错配游标返回 `400`。日历存在但没有可见日程时返回 `200`、空 `items` 和 `nextCursor:null`。
- 响应为 `{calendarId, items, nextCursor}`。每行包括 `activityId/name/startTime/endTime/triggerAt/taskCreated/taskId`。`startTime` 是计划开始，`triggerAt` 是建单触发时刻。有查看权限的用户可在登记后立即查到未到点的日程。
- `taskCreated` 是**是否已确认创建关联任务**的布尔值。从同一次读取的持久关联派生：原始 `taskId` 非空为 true，否则为 false；不新增布尔列，不按时间、Agent 受理帧或任务是否完成推断。若工作台已建单但回填暂未确认，对账完成后查询才变为 true。
- 对本页已关联的任务统一校验当前用户读取权限，再投影响应 `taskId`，不逐条加载任务详情。已建单但无任务权限时返回 `true/null`，不要因权限过滤把标识误算为 false。可访问的非空 ID 用现有 `GET /v1/chat/tasks/{taskId}` 打开，工作台仍独立鉴权。读提醒不产生建单、重试或同步操作。

## 3. 会话归属和技能选择

**逐条确定安排人。** 若内部调用方提供有效的顶层 `userId`，整批沿用该值。若未传、为空或无效，EX 分别取每条日程的 `activityowner`。将解析结果写入该条的 `arranger_id` 和 `task_owner_id`。日历的 `created_by`、日程的 `createdBy` 及 `participant` 均不决定安排人。

**登记和重放。** 内部服务通过网关接入。登记去重、到点会话和预期的任务 `owner.id` 均以每条日程解析出的安排人为准。重放已有回执不改变原有日程的归属。登记时不调用专用授权服务，不比对 `createdBy` 与调用主体，也不校验 `agentId` 白名单。前端接口仍使用登录身份，工作台独立校验任务权限。

**定时派发。** 登记完成后无需用户保持在线。EX 用日程的租户和安排人建立会话身份，检查本地聊天权限和历史持久化条件，按首次认领时确定的 `skillId` 直接调用 DomainAgent 问答接口。调度过程不恢复浏览器 Cookie，不签发日历专用令牌。下游按现有接入规则鉴权。参见[领域聊天出站规则](../../agent-runtime-forwarding.md)。

**定时对话的留存。** 即使已开启 `financeex.agent-data-persistence.enabled`，定时派发也跳过技能配置缓存和 Admin 查询，不读取技能的 `isSaveSession`。新会话默认保存完整回答，已有的占位留存策略仍然生效。问答不复制到日程中。用户在普通对话中选择日历时仍按原规则查询技能配置。

**来源技能。** EX 逐条匹配来源技能，要求来源 `DOMAIN_AGENT` 对话的租户、用户和日历与该条日程的租户、安排人和日历一致。匹配后将实际技能保存为只读的 `creationChatSkillId`，对话后续切换技能不影响已登记日程。只传 `requestId` 和 `activities` 的登记请求不含来源会话信息，需提前[配置业务 Agent 到技能的映射](README.md#日历部署前置)。

| 首次投递时的条件 | EX 如何选定 `dispatchSkillId` |
| --- | --- |
| 本租户配置了 `agent_tax → skill_tax_017` | 优先采用 `financeex.workbench.agent-skill-mappings` 中的 `skill_tax_017`。 |
| 无映射，可信来源技能为 `skill_tax_chat` | 使用 `skill_tax_chat`，保留日程的业务身份 `agent_tax`。 |
| 无映射且无可信来源 | 记录 `FAILED / MISSING_DISPATCH_SKILL`，停止发送。不能把业务 ID 当作技能 ID。 |

所选技能须支持定时建单及触发去重。命中映射后若无权限、调用失败或超时，不切换到其他技能。首次认领后，EX 保存实际选择结果和来源，重试沿用原值。前端和 Agent 均不得设置这两个只读技能字段。

## 4. 到点触发和任务关联

### 4.1 每条日程独立认领

调度器筛选到期且可投递的日程。首次认领时，EX 在同一短事务中校验日程版本和状态，生成唯一 `triggerId`，保存目标技能、原始任务内容及业务归属，标记 `DISPATCHING`。事务提交后再调用外部服务。即使同一对话、同一批次或同一秒触发，每条日程也各有自己的触发号。

以“申报核账”为例，EX 在发送前已保存以下映射。登记整批的 `requestId` 不参与建单匹配。

| 租户 | 应用 | 日程 | 触发号 | 关联任务 |
| --- | --- | --- | --- | --- |
| `demo` | `finance` | `act_tax_202612_01` | `trg_40e84e7f9f8646ce84dedaa2d757d5a8` | `null` |

### 4.2 定时调用与异步建单

**每条成功准入的日程都在安排人名下新建一条平台会话和一轮 Run**，不复用登记日程的对话。EX 将已选技能作为 `DOMAIN_AGENT` 的 `targetId`，用户消息和出站 `query` 原样取自 `taskDetail`。Run 准入并持久化后由后台消费 SSE，调度器无需等待整段回答。

出站时使用 `financeex.domain-agent` 配置的问答地址，默认路径为 `POST /api/chat`。只有已准入的内部调用才能写入 `scheduleTrigger`，前端 metadata 不得指定它。`runId`、`messageId` 来自实际聊天记录。`chatSessionId` 是可查历史的平台新会话，`sessionId` 是路由选用的下游会话，两者不要求相同。

```json
{
  "runId": "run_check_01",
  "messageId": "msg_check_user_01",
  "sessionId": "domain_session_check_01",
  "chatSessionId": "session_check_01",
  "skillId": "skill_tax_017",
  "globalUserId": "u_chen",
  "query": "核对本期申报底表与总账金额。",
  "scheduleTrigger": {
    "triggerId": "trg_40e84e7f9f8646ce84dedaa2d757d5a8",
    "activityId": "act_tax_202612_01"
  }
}
```

Agent 按普通领域聊天协议返回输出。下面两帧形成一条助手回答；EX 复用普通 Run 的解析、消息及 Parts 保存、历史读取和断线恢复规则。

```text
data: {"content":"正在核对本期申报底表"}

data: {"content":"与总账金额。","endFlag":true}

```

历史中，用户看到自己的问题“核对本期申报底表与总账金额。”和助手的实际回答“正在核对本期申报底表与总账金额。”。不把 query 复制为 answer，不用固定受理文案替代空回复；报错或中断按普通 Run 记录失败及已收到的内容。

**三件事独立提交**：日程在 Agent 调用 `POST /v1/internal/calendars/{calendarId}/activities` 成功时就已登记，到点不再重复创建；SSE 只用于本轮对话展示和留存，不要求专用受理帧；工作台任务则由 Agent 调用 `POST /v1/internal/tasks` 创建，EX 按触发号关联。建单可早于或晚于流结束，均不互相等待。**POC 允许每条日程独立选择建单渠道，日程关联不按渠道过滤。** 完整请求和回执见[领域 Agent 指南](领域Agent日历日程与任务对接指南.md)。

| 建单字段 | 取值 |
| --- | --- |
| `channel` | 首次建单时由调用方选择 `AGENT`、`EXTERNAL`、`SCHEDULED` 或 `CHAT`。日程登记时无需指定。 |
| `requestId` | 所有渠道均取 `scheduleTrigger.triggerId`，本例为 `trg_40e84e7f9f8646ce84dedaa2d757d5a8`。同一次建单重试保持原渠道、原请求号和业务内容。 |
| `owner.id` | 与定时问答请求体顶层的 `globalUserId` 一致。首次认领时 EX 将该日程的 `arranger_id` 保存为 `dispatch_owner_id`，并以字符串发送。CHAT 渠道可从来源会话解析。 |
| `tenantId`、`appId`、`creator` | 按所选渠道的工作台规则提供或解析。租户、应用及业务归属必须与触发记录一致。 |
| `responsibleAgent.id` | 日程上的业务 `agentId`，本例为 `agent_tax`。 |

建单请求不增加 `activityId` 或 `triggerId` 字段。选择 `CHAT` 时需要有效的平台来源会话或原有签名凭据，可按现有规则使用本轮平台 `chatSessionId`，不能使用仅标识下游会话的 `sessionId`。其他渠道不传 `sessionId` 或 `taskCreationContext`。工作台原有字段校验不变。

### 4.3 将真实任务直接写回日程

1. 工作台提交建单事务后，EX 按已提交任务的 `tenantId + appId + requestId` 匹配已准入日程上的 `tenantId + appId + triggerId`。从已提交的 CREATE 审计取**原 owner、原 responsibleAgent**，分别与投递时冻结的 owner、业务 Agent 比较，不使用后来可修改的负责人、Agent 或技能 ID。任一归属不符：日程不绑定，记 `FAILED` / `TASK_OWNERSHIP_CONFLICT`，不撤销工作台任务。首次关联和对账补写均不以 `channel` 为条件。触发号不能代替授权。
2. 对匹配的日程原子写入 `taskId` 和 `dispatchStatus=TASK_CREATED`。本例把 `task_22222222222222222222222222222222` 直接写到 `act_tax_202612_01`。重复写入同一个任务无变化。若日程已有其他任务、任务已关联其他日程或归属不符，拒绝覆盖并记录冲突。没有匹配日程的普通建单不受影响。
3. 若建单成功但写回中断，EX 按原键对账并补写，无需 Agent 另发绑定请求。晚到的聊天回复、Run 失败或超时不能把已建单的日程退回投递中；先结束聊天也不能提前标为已建单。
4. `TASK_CREATED` 仅表示已建单。任务进度、人工确认、输出与完成结果由 Agent 通过现有 `POST /v1/internal/tasks/{taskId}/sync` 更新，前端依工作台权限读取。现有全局建单通知保持不变，日历关联不依赖 WebSocket 送达。

## 5. 数据存储与异常恢复

### 5.1 日历域保留两个业务实体

| 业务表 | 存储内容 | 约束和查询 |
| --- | --- | --- |
| `fin_ex_wb_calendar_t` | 日历 ID、租户、应用、名称、创建用户和审计时间 | 日历 ID 全局唯一。创建人字段记录谁创建了日历。列表按登录租户查询，不按建卡人过滤，允许同名卡片。 |
| `fin_ex_wb_activity_t` | 日程 ID、所属日历、租户与应用、展示和参与人信息、安排人和预期任务负责人、`agentId`、`taskDetail`、`triggerAt`、创建对话技能、版本、投递状态、`triggerId`、投递快照、触发后创建的平台 `sessionId/runId` 引用、租约、重试时间、错误分类、`taskId` | 日程 ID 唯一。非空触发号、非空任务 ID 分别唯一。提醒列表建议索引（租户、日历、计划开始时间、日程 ID）；到期扫描仍按投递状态及触发时刻。 |

日程表直接保存任务引用，工作台主表无需增加日历列。登记请求号属于整批，不能对每条日程的登记请求号施加唯一约束。第三张物理表 `fin_ex_wb_calendar_reg_t` 单独保存批次回执，以租户、应用、登记请求号组成唯一键。回执保存原响应，以及由目标日历、解析后的安排人和有序日程内容计算的指纹。回执与整批日程同事务提交。

时间按绝对时点计算。展示区间、约定触发时刻和工作台实际创建时刻不同。聊天准入不证明下游收到请求；无可靠发送证据时不能填报实际发送时刻。前端如需显示实际建单时间，从工作台读取。

### 5.2 日程的投递状态

| 情况 | 日程状态与处理 |
| --- | --- |
| 登记成功，等待到点 | `PENDING`，`triggerId` 和 `taskId` 均为空。 |
| 到点认领成功 | `DISPATCHING`。冻结本次输入；它不证明 Agent 已收到请求或任务已存在。 |
| 准入后请求可能已送达，流中断或建单结果超时 | `VERIFYING`。按原键对账，查不到任务不代表从未发送。即使进程崩溃在准入提交和真正发送之间，也不自动重发、重建 Run；无已提交任务可供核对时须人工核实。 |
| 本地聊天权限检查拒绝安排人 | `FAILED / CHAT_ACCESS_DENIED`，不调用 Agent。 |
| 关闭了聊天历史持久化 | `FAILED / HISTORY_REQUIRED`，不调用 Agent。 |
| 服务恢复时已超过首次发送宽限期 | 仅在确认从未发送时置 `MISSED`。期内复核权限后发起投递。 |
| 技能缺失或准入前认领次数耗尽 | 分别记录 `FAILED / MISSING_DISPATCH_SKILL` 或 `FAILED / CLAIM_LIMIT`，停止自动投递。 |
| 已提交任务的原 owner 或原 Agent 与投递快照不符 | `FAILED` / `TASK_OWNERSHIP_CONFLICT`，不绑定。共同的触发号不构成授权。 |
| 已核对并关联真实任务 | `TASK_CREATED`，保留原任务 ID，不重复建单。 |

EX 按日程版本和租约条件认领。只有**尚未准入、无可能发送证据**的过期租约才可在宽限期和认领次数限制内接管，复用原触发号和原快照，重新检查聊天权限。聊天准入将新私有会话、用户消息、Run 和日程引用置于同一事务，失去租约则回滚。已有会话、Run 或其他可能发送的证据时，只核对结果。数据库事务内不等待 Agent 网络响应或整段回答。

## 6. 验收和后续范围

| POC 验收场景 | 预期结果 |
| --- | --- |
| 建卡请求缺少 `appId` 或格式无效 | 返回 `400 INVALID_appId`，不创建日历。 |
| 同租户为两个应用各建一张日历，再分别登记日程 | 两张卡片均可从列表选取。登记无需重传应用，日程各自继承所在日历的应用。 |
| 同一轮对话安排三件独立工作 | 选中的日历新增三条日程。Agent 逐条确认任务与时间。到点前新增工作台任务数为零。 |
| 陈某创建日历，林某参与核账、安排汇总，与归档无关 | 陈某可查三条，林某只可查核账和汇总。同租户无关用户可见日历卡片，查询提醒返回空页。 |
| 同一开始时间有多条日程，分页期间切换用户 | 同一用户翻页不遗漏可见日程。换用户后复用原游标返回 `400`，须从首页重新查询。 |
| 核账任务回填前后刷新同一日历 | 可见的核账行由 false/null 变为 true/真实 ID，能查看日程但无任务权限的用户看到 true/null。有权限者可打开现有工作台详情，撤权后不能打开。 |
| 仅登记两项顶层字段，租户已配置技能映射，具备聊天权限和历史持久化条件 | 到点直连映射的技能，问答请求包含 `skillId`、原始 `query` 和 `scheduleTrigger`，无浏览器 Cookie。 |
| 无映射且无来源技能 | 登记成功，到点记录 `FAILED / MISSING_DISPATCH_SKILL`，不发出聊天请求。 |
| 同批未传 `userId`，两条日程的 `activityowner` 分别为陈某和林某 | 登记返回 `201`。两条日程分别归陈某和林某，到点分别以各自的 `globalUserId` 调用 Agent。 |
| 批次传入有效 `userId`，各条 `activityowner` 不同或未填 | 所有日程的安排人和预期任务 owner 均取该 `userId`。 |
| 批次缺少有效的 `userId` 且某条遗漏 `activityowner` | 返回 `400 INVALID_activityowner`，整批不写入。 |
| 缺少 `requestId`、`activities` 或第二条的触发时间 | 返回 `400`，整批不落库，Agent 不回复已安排。 |
| 日历不存在 | 返回 `404 CALENDAR_NOT_FOUND`，不写入也不返回历史回执。 |
| 登记回执丢失后整批重发 | 返回同一组三个日程 ID。更改顺序或目标日历后用原号提交，返回冲突。 |
| 关闭浏览器，三条日程依次到点或同一时间到点 | 各有独立触发号。全部成功后得到三个不同任务，每条日程只指向自己的那一个。 |
| 无人在线时触发，Agent 只返回普通正文和结束帧 | 安排人稍后能在会话历史看到 taskDetail 和实际回复。只有聊天而没有建单提交时仍显示任务未创建；建单先完成时不必等待流结束。其他日历读者不能读取该私聊。 |
| 四条日程使用不同触发号，分别通过 `AGENT`、`EXTERNAL`、`SCHEDULED`、`CHAT` 合法建单 | 四条日程均可关联各自任务。模拟写回中断，对账也能按原键补齐任一渠道的关联。 |
| 已成功建单后保留原键，将 `AGENT` 改成 `EXTERNAL` 重发 | 工作台返回 `409 CREATE_KEY_CONFLICT`，原有关联不变。 |
| 双实例认领或准入后崩溃、聊天流中断、建单回执丢失 | 同一触发至多一条新会话、一轮 Run、一组问答和一个关联任务。按原键核对，确认建单后即使聊天失败也不回退。 |
| 聊天权限被拒、跨租户访问或重试前映射变化 | 本地权限被拒时不派发。重试沿用认领时的技能。不能跨租户读取共享提醒，仅有日程查看权限也不能读取任务详情。 |

**POC 包含共享日历列表、按日历读取当前用户可见的提醒、展示建单标识与打开获授权任务，也包含登记、定时建单及直接关联。** 按日期区间筛选、完整日程详情、改期、取消及手动补发不在本期。后续变更以预期版本提交，改展示区间不自动改触发时间，已认领日程不可撤回。

**联调前待确认。** 核对技能映射、下游在无浏览器 Cookie 时的接入方式、触发号去重能力，以及宽限期、重试上限和幂等保留期。其余字段口径见[字段指南](calendar-activity-fields.md)。按租户、应用和技能灰度，监测触发延迟与未关联建单数，不记录任务正文或凭据。
