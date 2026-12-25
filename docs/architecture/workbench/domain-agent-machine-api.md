# 领域 Agent 建单与同步接口手册

适用分支：`202611/fin_ex_web_v1`。读者：负责工作台任务接入的领域 Agent、业务产品和定时服务。**Agent 主动向 ChatService 发 HTTP POST**；“回调”是多次提交新增事实，不是让 ChatService 回连 Agent，也不是聊天 Run 的异步完成接口。

| 我要做什么 | 调用方式 | 成功意味着什么 |
|---|---|---|
| 建立任务，取得正式 taskId | `POST /v1/internal/tasks` | 首次 201；同内容重发 200。任务为待处理，可没有分组、步骤或会话。 |
| 更新任务、分组、步骤或指派；进入待人工时发卡或在当前等待轮补卡 | `POST /v1/internal/tasks/{taskId}/sync`，`kind=STATE_CHANGE` | 200，整批已提交，一批只产生一个任务版本。 |
| 追加任务或某一步的执行过程、展示卡片 | 同一 `/sync`，`kind=OUTPUT_FRAMES` | 200，已接受到某个输入帧号，不代表步骤完成、前端已收到或人工已办理。 |

**使用顺序**：[接入条件](#access) → [建单字段与四种示例](#create) → [回调字段和变更类型](#sync) → [月结完整回调链](#happy) → [换组、删除等备选场景](#variants) → [错误与重试](#retry)。[可导入 Swagger UI 的 Agent OpenAPI](../../openapi/workbench-agent-v1.json) 与本手册使用相同的 HTTP 字段。

<a id="access"></a>
## 1. 接入条件与公共约定

| 位置 | 参数 | 必填 | 要求 |
|---|---|---|---|
| 传输 | 服务 HTTPS 地址 | 是 | 使用部署方提供的地址，开通两个路径；工作台默认关闭。普通建单无需预先登记应用或字典；严格模式下，使用扩展字段前须在相应租户和应用下登记字段定义。 |
| HTTP 头 | `Content-Type: application/json` | 是 | 请求体为一个 JSON 对象；不是表单，也不传 `data: …` 格式的 SSE 文本。 |
| 路径 | `taskId` | 只在同步时必填 | 原样使用建单 ACK 的 ID；不能用 requestId、Run ID 或 sessionId 替代。 |

调用方通过企业网关提交 JSON。独立建单将企业 SDK 使用的租户值放在请求体顶层的 `tenantId`，无需传 `X-Tenant-Id`。网关负责调用方鉴权。如需限制每个服务可以代表哪些应用建单，在网关配置调用方与允许的 `appId`。

| 请求 | 服务端如何确定租户 |
|---|---|
| `CHAT` 建单 | Agent 将本轮 ChatService 请求顶层的 `chatSessionId` 填入建单请求的 `sessionId`。服务端取来源会话的租户。若同时传入 `tenantId`，必须与会话租户一致。 |
| `AGENT`、`EXTERNAL`、`SCHEDULED` 建单 | 使用调用方提交的 `tenantId`。旧请求省略时，按 `appId` 查已有登记，合并同一租户的多个字典版本。缺少归属或归属有歧义时，需要补传 tenantId。 |
| 状态或输出回调 | 仅用建单回执中的 `taskId` 定位任务，沿用已保存的租户。回调请求体禁止携带 tenantId。新批次继续校验 Agent 指派和版本。 |

所有示例均为完整 HTTP body；路径和 HTTP 方法按每个示例指定。`id` 表示 1–128 个 ASCII 字母、数字、下划线、点或连字符。`身份对象` 为 `{"id":"…","name":"…"}`：两项必填，name 非空白、最多 256 个 Unicode 码点。身份数组最多 128 项，数组内 ID 不得重复。版本、帧号和水位都是**十进制字符串**，不是 JSON 数字；正序号从 `"1"` 起，水位可为 `"0"`。sortOrder 才是 JSON 整数。枚举大小写敏感。

<a id="create"></a>
## 2. 创建任务：POST /v1/internal/tasks

### 2.1 请求字段

| 字段 | JSON 类型 | 建单必填 | 用途与限制 |
|---|---|---|---|
| tenantId | string | 独立建单传入，CHAT 可省略 | 企业 SDK 使用的原始 Unicode 字符串，非空且不能全为空白，最多 128 个 Unicode 码点，不得包含 NUL（U+0000）或未配对的代理码元。已有唯一登记的独立建单方可省略。 |
| requestId | id | 是 | 调用方生成的稳定业务请求号；幂等键为（租户、appId、requestId）。网络重发用原号，同一定时作业的下一次业务触发用新号。 |
| channel | string | 是 | `EXTERNAL` 外部应用或人工在应用内发起；`AGENT` Agent 自主发起；`SCHEDULED` 定时触发；`CHAT` 在已有聊天 Run 中发起。 |
| locale | string | 是 | `zh` 中文；`en` 英文。 |
| appId / appName | id / string | 都是 | 归属应用的稳定 ID 和展示名（≤256）；不是租户、Agent 或多级分类。 |
| owner | 身份对象 | 非 CHAT 必填 | 任务责任人。CHAT 可省略，使用来源会话用户。 |
| creator | object | 非 CHAT 必填 | 显式传入时 `type/id/name` 全必填。`PRODUCT` 的 id 必须等于 appId；CHAT 只允许来源会话用户，类型为 `USER`。 |
| responsibleAgent | 身份对象 | 是 | 整单责任 Agent，使用工作台业务 agentId，不是聊天 skillId。任务交接要用 `task.assigned`。 |
| executingAgents | 身份对象数组 | 是 | 当前执行方；无人执行传 `[]`，不要省略。不是给各步骤授予执行权限。 |
| title | string | 是 | 任务名，非空白，≤300。 |
| status | string | 是 | 首次只能 `PENDING`；启动要另报 `task.updated`。 |
| agentExecutionStatus | string | 是 | 产品机机状态，非空白、≤128；例如 IDLE、BUSY，它们不是 ChatService 枚举，不代替 status。 |
| sessionId | id | CHAT 推荐 | 来源平台会话 ID，取 Agent 请求顶层的 `chatSessionId`，建单时关联该会话。其他渠道省略。 |
| taskCreationContext | string | CHAT 兼容 | 缺少 `sessionId` 时使用旧的原 Run 签名凭据，最多 4096 个字符。同时提交两个字段时，以 `sessionId` 为准。其他渠道省略。 |
| participants | 身份对象数组 | 否 | 任务参与人；仅列协作人，责任人已由 owner 表达。 |
| collaboratingAgents / recommendedSkills | 身份对象数组 | 否 | 分别是协作 Agent、推荐技能；都不自动授予步骤执行权限。 |
| description / progressSummary | string 或 null | 否 | 任务说明 / 当前进展简述，各 ≤1000。 |
| statusDescription | string 或 null | 否 | 本次状态的业务说明，≤8192。 |
| businessCode | string 或 null | 否 | 外部业务编号，≤128；不是幂等键。 |
| tags | string 数组 | 否 | 最多 128 项，元素非空白；重复标签保留首次顺序。 |
| plannedStart / plannedEnd | string 或 null | 否 | 北京时间，严格 `YYYY-MM-DDTHH:mm`，不带秒或时区后缀；都有值时开始不能晚于结束。步骤同规则。 |
| taskContext | object 或 null | 否 | 任务业务上下文；不是 CHAT 凭据，勿填 Cookie、登录令牌等秘密。 |
| extensions | object | 否 | 可省略或传 {}，此时无需字典。最多 64 个键。建单与 `task.updated` 默认要求非空扩展有字典。开启 `financeex.workbench.relaxed-workflow-validation` 后，未绑定字典的任务在该租户和应用无字典时原样保存扩展对象，详情可读，不建扩展索引。发布字典后，下次成功写入非空扩展时绑定最新版本。有字典时两种模式均按登记的字段和类型校验并建索引。字典类型 `TEXT`（字符串≤300）、`NUMBER`（JSON 数字）、`BOOLEAN`（布尔）、`TIME`（可解析为 Instant 的时间，例如 `2026-11-30T01:00:00Z`）；可传字段值 null，此值不建查询索引。 |

### 2.2 成功响应

| 字段 | 类型 | 返回条件 | 含义 |
|---|---|---|---|
| taskId | string | 总是 | ChatService 生成的任务 ID，后续放进同步路径。 |
| status / taskVersion / assignmentVersion / feedSeq | string | 总是 | 分别为初始 `PENDING`、业务版本 `"1"`、责任指派版本 `"1"`、任务订阅游标 `"1"`。重发返回建单时的值，并非当前任务详情。 |
| referenceToken | string | 仅 CHAT | 用于在对应的 Run 展示任务入口。按会话建单时，平台须已配置签名密钥，且建单时来源会话正在执行的 Run 在返回回执时仍活跃。 |

### 2.3 四种建单请求

四例独立。AGENT 例是下文主线；假设应用已登记 `currency` 为 TEXT。示例中的 demo 应替换为企业 SDK 的实际租户值。样例任务 ID 仅用于说明，实际取响应。CHAT 示例中的平台会话 ID 请替换为实际收到的 `chatSessionId`。

<a id="ex-tx01"></a>
### 2.3.1 AGENT：领域 Agent 自主建单

月结主线。产品 finance 作为创建者；close-lead 为整单主责，周复核是参与人。

请求：

```json
{
  "requestId": "close-1130",
  "tenantId": "demo",
  "channel": "AGENT",
  "locale": "zh",
  "appId": "finance",
  "appName": "财务工作台",
  "title": "十一月月结账差复核",
  "status": "PENDING",
  "owner": {"id":"u-lin","name":"林会计"},
  "creator": {"type":"PRODUCT","id":"finance","name":"财务工作台"},
  "responsibleAgent": {"id":"close-lead","name":"月结主责"},
  "executingAgents": [],
  "participants": [{"id":"u-zhou","name":"周复核"}],
  "collaboratingAgents": [{"id":"recon-agent","name":"对账助手"}],
  "agentExecutionStatus": "IDLE",
  "extensions": {"currency":"CNY"},
  "plannedStart": "2026-11-30T00:00",
  "plannedEnd": "2026-11-30T23:59"
}
```

HTTP 201：

```json
{"taskId":"task_0123456789abcdef0123456789abcdef","status":"PENDING","taskVersion":"1","assignmentVersion":"1","feedSeq":"1"}
```

<a id="ex-EXTERNAL"></a>
### 2.3.2 EXTERNAL：产品内人工建单

业务用户在 SaaS 点击创建，由产品调用 `POST /v1/internal/tasks`。这个完整示例显式传 `tenantId`，省略 `extensions`，无需预先执行应用登记 SQL 即可建单。`AGENT` 自主建单和 `SCHEDULED` 定时建单也适用同一规则。

请求：

```json
{
  "requestId": "manual-close-01",
  "tenantId": "demo",
  "channel": "EXTERNAL",
  "locale": "zh",
  "appId": "finance",
  "appName": "财务工作台",
  "title": "十一月月结账差复核",
  "status": "PENDING",
  "owner": {"id":"u-lin","name":"林会计"},
  "creator": {"type":"USER","id":"u-lin","name":"林会计"},
  "responsibleAgent": {"id":"close-lead","name":"月结主责"},
  "executingAgents": [],
  "participants": [{"id":"u-zhou","name":"周复核"}],
  "collaboratingAgents": [{"id":"recon-agent","name":"对账助手"}],
  "agentExecutionStatus": "IDLE",
  "plannedStart": "2026-11-30T00:00",
  "plannedEnd": "2026-11-30T23:59"
}
```

HTTP 201：

```json
{"taskId":"task_11111111111111111111111111111111","status":"PENDING","taskVersion":"1","assignmentVersion":"1","feedSeq":"1"}
```

<a id="ex-SCHEDULED"></a>
### 2.3.3 SCHEDULED：定时服务建单

固定本次触发号。若 HTTP ACK 丢失，重发同一请求；不要把重试时刻拼入 requestId。

请求：

```json
{
  "requestId": "job-close-20261130",
  "tenantId": "demo",
  "channel": "SCHEDULED",
  "locale": "zh",
  "appId": "finance",
  "appName": "财务工作台",
  "title": "十一月月结账差复核",
  "status": "PENDING",
  "owner": {"id":"u-lin","name":"林会计"},
  "creator": {"type":"PRODUCT","id":"finance","name":"财务工作台"},
  "responsibleAgent": {"id":"close-lead","name":"月结主责"},
  "executingAgents": [],
  "participants": [{"id":"u-zhou","name":"周复核"}],
  "collaboratingAgents": [{"id":"recon-agent","name":"对账助手"}],
  "agentExecutionStatus": "IDLE",
  "extensions": {"currency":"CNY"},
  "plannedStart": "2026-11-30T00:00",
  "plannedEnd": "2026-11-30T23:59"
}
```

HTTP 201：

```json
{"taskId":"task_22222222222222222222222222222222","status":"PENDING","taskVersion":"1","assignmentVersion":"1","feedSeq":"1"}
```

<a id="ex-tx16"></a>
### 2.3.4 CHAT：在已有对话中建单

取 Agent 入参的 `chatSessionId` 作为建单的 `sessionId`，而非领域侧续接会话 ID。可同时省略 owner 和 creator，服务端用来源会话用户 ID 作为两者的身份及显示名。只提供一项时缺省项复用其显示名；显式传入的 ID 必须匹配会话用户，creator.type 须为 USER。使用旧签名凭据时同样允许省略。幂等重试保留首次提交的字段。

请求：

```json
{
  "requestId": "chat-close-1",
  "channel": "CHAT",
  "locale": "zh",
  "appId": "finance",
  "appName": "财务工作台",
  "title": "十一月月结账差复核",
  "status": "PENDING",
  "owner": {"id":"u-lin","name":"林会计"},
  "creator": {"type":"USER","id":"u-lin","name":"林会计"},
  "responsibleAgent": {"id":"close-lead","name":"月结主责"},
  "executingAgents": [],
  "participants": [{"id":"u-zhou","name":"周复核"}],
  "collaboratingAgents": [{"id":"recon-agent","name":"对账助手"}],
  "agentExecutionStatus": "IDLE",
  "extensions": {"currency":"CNY"},
  "sessionId": "session_00000000000000000000000000000051"
}
```

HTTP 201：

```json
{"taskId":"task_0123456789abcdef0123456789abcdee","status":"PENDING","taskVersion":"1","assignmentVersion":"1","feedSeq":"1","referenceToken":"<原Run短期展示凭据>"}
```

CHAT 建单成功且回执含 `referenceToken` 时，Agent 可在**对应 Run 的响应流**中发送下列帧，使用回执中的值展示已创建的任务。省略展示凭据时，任务和来源会话绑定仍已创建。

```json
{"type":"task.reference","taskId":"task_0123456789abcdef0123456789abcdee","referenceToken":"<原Run短期展示凭据>"}
```

<a id="sync"></a>
## 3. 同步回调：POST /v1/internal/tasks/{taskId}/sync

每次二选一。业务状态和执行过程分开上报；`task.created` 是服务端建单通知，**不是**调用方可传的变更类型。更新只提交确实变化的字段：省略保留旧值；标注可空的字段用 null 清除；数组给出新的完整名单，空数组清空。不要把读接口的整份快照原样写回。

### 3.1 状态批的请求与回执

| 请求字段 | JSON 类型 | 必填 | 用途 |
|---|---|---|---|
| kind | string | 是 | 固定 `STATE_CHANGE`。 |
| eventId | id | 是 | 调用方生成，整份任务内唯一，包括不同 Agent 的上报；同一事实原样重发使用同一 ID。 |
| agentId | id | 是 | 此批上报者的业务 Agent ID。绝大多数变化由当前任务主责上报，步骤执行方例外见下表。 |
| assignmentVersion | 正整数字符串 | 是 | 当前整单指派代数，初始 1，实际更换主责后增加。 |
| expectedTaskVersion | 正整数字符串 | 是 | 提交所基于的当前任务版本；多个 Agent 并行写不同步骤仍需协调这个任务级版本。 |
| changes | object 数组 | 是 | 1–128 项，按数组顺序在同一事务应用。任一项失败整批不提交。 |
| changes[].type / data | string / object | 都是 | type 为下列九种之一。data 只接受相应字段；无通用 `update`、`move` 或 `delete` 动作。 |

`200` 回执四项全部必返：`eventId`（原事件号）、`taskVersion`（提交后的任务版本）、`assignmentVersion`（提交后的指派代数）、`feedSeq`（任务订阅的结果游标），都是字符串。整批只增长一次任务版本和一次 feed；多个步骤同时变化不多算。回执不含更新后的完整对象。

| changes[].type | 谁能报 | data 必填；选填项与效果 |
|---|---|---|
| `task.updated` | 整单主责 | 至少一个字段。可改 `title, description, businessCode, tags, owner, participants, progressSummary, statusDescription, executingAgents, collaboratingAgents, recommendedSkills, taskContext, plannedStart, plannedEnd, agentExecutionStatus, extensions, status`。类型和用途见建单表；状态见下表。extensions 整个对象替换。不能改 appId、creator 或在此换主责。 |
| `task.assigned` | 原主责 | 只传必填 `responsibleAgent` 身份对象；必须是本批最后一项。真正换人前不可有未结束操作。以 ACK 的新 assignmentVersion 继续；旧步骤执行者名单不会自动获得新代授权。 |
| `task.deleted` | 当前主责 | 只传必填 `requestId`，指向责任人本人已明确确认的 DELETE 控制请求，非本批 eventId。必须单独成批，任务已完成或终止，确认仍在有效期（5 分钟）且任务版本、指派未变。是逻辑删除，不是终止。 |
| `group.upsert` | 整单主责 | `groupId` 必填。新建还必填 `title`（非空白≤100）和 `sortOrder`（非负 32 位整数）；新建和更新可传 `summary`（非空白字符串，最多 65,536 个 Unicode 码点）。更新仅传要变的字段；省略 `summary` 保留，显式 `null` 清空。分组没有独立状态。 |
| `group.removed` | 整单主责 | 只传必填 `groupId`。批结束时必须不再有未移除步骤归属该组；可在同批把步骤移走或合法移除，不会级联删除。 |
| `step.upsert` | 整单主责 | `stepId` 必填。新步骤还必填 `title, sortOrder, status`；初始状态仅 PENDING 或 RUNNING。已有步骤按补丁更新，字段见下表。 |
| `step.updated` | 主责；或本代明确指派的该步执行者 | `stepId` 必填，只修改已存在步骤。主责可改下表字段，执行者仅能传 `stepId/status/statusDescription/summary/executionDetails/resultUrl/humanConfirmations`，不能改组、排序或给自己授权。 |
| `step.removed` | 整单主责 | 只传必填 `stepId`。仅可移除无执行历史的 PENDING 步骤，或 COMPLETED、TERMINATED、SKIPPED 步骤。移除不等于跳过。被移除的组或步骤 ID 不能重新 upsert。 |
| `step.card_handled` | 该步骤当前明确指派的执行方 | 必填 `stepId/waitEventId/cardId/receiptId`；可选 `handledAt/handledBy/resultSummary/resultData`。`resultData` 是与摘要独立的业务 JSON 对象，允许 `{}`，顶层须为对象。授权用户在已办历史的 `resultData` 读取发卡问卷与回执字段合并后的对象。省略回执结果时，历史只通过 `displayData` 提供完整问卷。内部内容由 Agent 与前端约定，示例见[逐卡回执](workbench-task-redesign.md#human-card-receipt)。业务产品确认一张卡已办理后登记回执。每张卡独立办结，其他卡及步骤状态可继续等待。 |

| 步骤 data 字段 | 类型 | 新增要求 | 对已有步骤的含义 |
|---|---|---|---|
| stepId | id | 必填 | 不变；换组、改名或重排使用原 ID，保留执行历史。 |
| title / sortOrder | string / integer | 都必填 | 标题≤100；展示顺序 0–2147483647。要交换两个位置，在同一批中更新两个步骤。 |
| status | string 枚举 | 必填 | 本步骤的业务状态，不是整单 status。 |
| groupId | id 或 null | 可省略 | 目标组须已存在且未移除。同一批时先建目标组；`null` 移出原组变为未分组；不传保持原组。 |
| executingAgents | 身份对象数组 | 可省略，默认空 | 显式授予本代步骤执行资格；替换名单或更新授权代数前，先结束该步的开放操作。 |
| description / statusDescription | string 或 null | 可省略 | 步骤说明 / 状态原因，各≤8192。 |
| summary | string 或 null | 可省略 | 步骤独立摘要，≤65536。申请转 COMPLETED 时必须已有或同时给出非空白摘要，不能拿操作正文替代。 |
| humanConfirmations | object 数组 | 可省略；新建不可传 | 用于 step.updated 进入或维持本轮 WAITING_HUMAN，卡片格式与完整请求见[同时发卡示例](#ex-inline-human-confirmations)。 |
| executionDetails | object 数组 | 可省略；新建不可传 | 仅本步首次 RUNNING → COMPLETED 时可传。最多 128 项，按业务动作顺序；每项只含非空白字符串 title（必填≤100 个 Unicode 码点）和 result（可选≤1000 个码点）。未传或 [] 不显示列表。错误类型、null 或非法项返回 400，整批不提交。 |
| resultUrl | string | 可省略；新建不可传 | 本步首次 RUNNING → COMPLETED 时可写入的可信 HTTPS 结果页链接，最多 2048 个 Unicode 码点；与 executionDetails 独立。首次完成时非法返回 400 INVALID_resultUrl，其他时机写入返回 409 RESULT_URL_NOT_AT_COMPLETION。见[带链接的原始 JSON](workbench-task-redesign.md#step-result-url)。 |
| plannedStart / plannedEnd | string 或 null | 可省略 | 北京时间到分钟，语义同任务计划时间。 |

### 3.2 状态枚举和流转限制

| 当前值 | 含义 | 可转至不同状态 |
|---|---|---|
| PENDING | 待启动 | RUNNING、TERMINATED；步骤另可 SKIPPED |
| RUNNING | 处理中 | WAITING_HUMAN、PAUSED、FAILED、COMPLETED、TERMINATED |
| WAITING_HUMAN | 待人工输入或办理 | RUNNING、FAILED、TERMINATED |
| PAUSED | 已暂停 | RUNNING、FAILED、TERMINATED |
| FAILED | 执行异常，可显式重启 | RUNNING、TERMINATED；步骤另可 SKIPPED |
| COMPLETED | 正常完成 | 不可再转 |
| TERMINATED | 已终止 | 不可再转 |
| SKIPPED | 该步骤已跳过；不是整单状态 | 不可再转 |

一个步骤暂停或待人工不自动暂停整单和其他并行步骤；需要整单变化时另外传 `task.updated`。进入 FAILED 会中断相应范围的开放操作。整单 TERMINATED 会中断开放操作并终止仍未收口的步骤。整单 COMPLETED 要求所有未移除步骤为 COMPLETED/SKIPPED，且不再有开放操作（TERMINATED 的步骤也不满足“成功完成”）。即使所有步骤已完成，未上报整单完成则整单保持原状态。批中结束整单的变化必须放最后；整单已完成或已终止后不再接受普通新状态批。

### 3.3 执行过程批的请求与回执

| 请求字段 | 类型 | 必填 | 用途 |
|---|---|---|---|
| kind | string | 是 | 固定 `OUTPUT_FRAMES`，不要带 eventId、expectedTaskVersion 或 changes。 |
| agentId / assignmentVersion | id / 正整数字符串 | 都是 | 当前业务上报者和有效指派代数。任务级只允许主责；普通步骤输出允许主责或现行该步执行者。 |
| scope | string | 是 | `TASK` 无步骤归属的规划等过程；`STEP` 归属于一个具体步骤。 |
| stepId | id | STEP 必填；TASK 禁传 | 须属于路径任务；不是分组 ID。 |
| operationId | id | 是 | 本次执行操作，整份任务内唯一，不可跨步骤、Agent 或代数复用。网络续批沿用；业务重做或已结束后新一轮必须换 ID。 |
| firstFrameNo | 正整数字符串 | 是 | 本批首个**原始输入帧号**；每个操作从 1 开始，下批取上一 ACK 的 lastAcceptedFrameNo + 1。 |
| frames | object 数组 | 是 | 非空，顺序敏感，每项一个完整原始 JSON 对象。可在一轮执行中多次 POST；默认每批最多 128 帧、批体最多 5 MiB、每操作累计输入最多 16 MiB，以部署配置为准。 |

| 200 回执字段 | 类型 | 是否必返 | 含义 |
|---|---|---|---|
| lastAcceptedFrameNo | 正整数字符串 | 是 | 此操作已接收至哪个输入帧；心跳也占输入帧号。 |
| lastOutputSeq | 非负整数字符串 | 是 | 此输出范围已归一化到的展示事件序号；同一步多个操作共享，换步从该步自己的水位算。心跳可能不增长。 |
| lastFeedSeq | 非负整数字符串 | 仅 TASK | 任务 feed 合并了状态与任务级展示事件的游标，不含步骤级输出。不是 expectedTaskVersion。 |

TASK 新操作允许在任务 PENDING/RUNNING 时开始；STEP 新操作要求整单和本步均为 RUNNING。已开启的操作与新开操作不同：进入暂停/待人工不等同于结束该操作。正常结束用 `{"endFlag":true}`，后面不能再附帧。先取尾批 ACK，再上报步骤完成，最后由主责上报整单完成。

普通帧沿用领域聊天展示解析：`content` 正文、`think` 思考展示、`tool` 工具、`heartbeat` 心跳、`endFlag` 操作输出结束；并可产出运行进度、引用、业务卡等。允许的**归一化输出类型**为 `message.delta`（正文增量）、`message.snapshot`（正文快照）、`message.completed`（输出结束）、`runtime.thinking`（思考展示）、`runtime.tool`（工具）、`runtime.progress`（进度）、`runtime.card`（卡片）、`runtime.reference`（引用）、`runtime.agent`（Agent 信息）；这些不是 `changes[].type`。原始帧格式见[领域 Agent 转发协议](../../agent-runtime-forwarding.md)。不要用聊天异步受理或聊天问卷来代替工作台业务变更。

### 3.4 用 OUTPUT_FRAMES 独立提交步骤卡片

| 帧字段 | 类型 | 必填条件 / 用途 |
|---|---|---|
| type / cardId | string / id | 都必填。type 固定 `workbench.step_card`；同一步同一张卡用固定 cardId 更新或撤回。 |
| purpose / action | string 枚举 | 都必填。`SAAS` 展示应用页、`HUMAN` 人工办理；用途不能切换。`UPSERT` 创建或完整替换描述、`REMOVE` 撤回已有卡。 |
| appId / title | id / string | UPSERT 必填 appId，须等于任务 appId；title 可选，≤256。 |
| url | string | 仅 SAAS UPSERT 必填，安全的 HTTPS 地址，不放凭据。 |
| cardUrl | string | HUMAN UPSERT 可选。与 cardId 同层，指定人工确认项的 HTTPS 渲染地址，最长 2048。 |
| visibleUserIds | id 数组 | HUMAN UPSERT 在严格模式必填且非空，每项须为当前责任人或参与人；开启 `financeex.workbench.relaxed-workflow-validation` 后可省略，忽略无效项，未匹配到成员时无人可见。SAAS UPSERT 仍可省略，但显式提供时仍须是非空有效名单。 |
| waitEventId / cardType / data | id / id / object | HUMAN UPSERT 三项均必填：进入本步本轮 WAITING_HUMAN 的状态批 eventId、产品办理类型（无全局枚举）、产品展示数据。data 是产品自定义的 JSON 对象，允许 {}。两种模式下都可以使用任意业务字段，包括 description、模板文件名、嵌套对象和数组。Markdown 表格、换行和中文标点原样传递。 |

只有**本代明确列入该步 executingAgents 的 Agent**能发特殊卡，包括整单主责也须在名单内。REMOVE 只传 type、cardId、purpose、action 四个字段。人工卡可先到，只有步骤进入匹配 waitEventId 的 WAITING_HUMAN 且用户有权看时才展示；退出或换轮后旧卡不能重新生效。用户在产品侧办理后，Agent 可用 `step.card_handled.data.resultData` 登记允许此卡受众查看的答案或上传记录，再用步骤更新报告恢复。

<a id="ex-inline-human-confirmations"></a>
### 3.5 用一次 step.updated 进入待人工并发卡

本例从月结规划完成后的 V2/F4 开始。s1 正在运行，close-lead 是该步骤本代执行方，u-zhou 是当前任务参与人。将以下请求一次提交到 `POST /v1/internal/tasks/{taskId}/sync`，替换路径中的 taskId。步骤状态和待办卡在同一事务提交。

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "wait-review-1",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "2",
  "changes": [{
    "type": "step.updated",
    "data": {
      "stepId": "s1",
      "status": "WAITING_HUMAN",
      "humanConfirmations": [{
        "cardId": "review-17",
        "cardType": "transit-review",
        "title": "确认在途款",
        "visibleUserIds": ["u-zhou"],
        "data": {
          "caseRef": "J17",
          "prompt": "请选择处理方式",
          "options": [
            {"value": "confirm", "label": "确认"},
            {"value": "return", "label": "退回"}
          ]
        }
      }]
    }
  }]
}
```

HTTP 200。

```json
{"eventId":"wait-review-1","taskVersion":"3","assignmentVersion":"1","feedSeq":"5"}
```

在 `step.updated` 中，步骤从 RUNNING 进入 WAITING_HUMAN 时可填 `changes[].data.humanConfirmations`。步骤已经处于本轮 WAITING_HUMAN 时也可发卡，此时省略 status 或传 WAITING_HUMAN。每项必填 `cardId`、`cardType` 和对象 `data`，严格模式还必须提供非空 `visibleUserIds`，可选 `title`（最多 256 个码点）和 `cardUrl`。将人工确认项的 HTTPS 渲染地址放在与 `cardId` 同层的 `cardUrl`，最长 2048 个字符。省略时按 `cardType` 默认渲染；完整替换已有待办时若需沿用地址，请再次传入。同一次更新中的 cardId 必须各不相同。联调时无效接收人不阻塞同步，但也不会获得权限；无人匹配时不会生成任何人的可见待办。上报 Agent 必须在该步骤当前指派的执行者名单内。该数组可省略；传入时至少一张。同一 STATE_CHANGE 事件所有步骤携带的卡片数量总计不能超过 `financeex.workbench.max-frames`（默认 128），超限返回 HTTP 413。

服务端从任务取得 appId。首次进入等待时，服务端以该状态批的 eventId 作为 waitEventId；后续补卡沿用原等待轮次。卡片项只传上述业务字段，调用方无需填写操作号、帧号或另发同一张卡。两种发卡方式均透传业务对象。前端从待办卡的 `data` 或获授权步骤卡事件的 `payload.data` 取得 Markdown 原文。示例中的 options 由业务产品解释。

如果本轮等待还未结束，要再发一张卡，使用新的状态批 eventId 和最新任务版本。下面接着上例发送补充待办，省略 status。回执中的 eventId 是本次变更号；两张卡的 waitEventId 均为最初的 `wait-review-1`。

```json
{
  "kind": "STATE_CHANGE", "eventId": "add-review-2", "agentId": "close-lead",
  "assignmentVersion": "1", "expectedTaskVersion": "3",
  "changes": [{"type":"step.updated","data":{"stepId":"s1","humanConfirmations":[
    {"cardId":"review-18","cardType":"transit-review","visibleUserIds":["u-zhou"],
     "data":{"caseRef":"J18","prompt":"请核对第二笔在途款"}}
  ]}}]
}
```

HTTP 200。

```json
{"eventId":"add-review-2","taskVersion":"4","assignmentVersion":"1","feedSeq":"6"}
```

同一等待轮中，新 cardId 追加一张卡；重用未办理的 cardId 会按完整卡面更新内容和受众。已办理的卡不能再改（409 `HUMAN_CARD_ALREADY_HANDLED`）。一次状态批中应让本次发卡的步骤保有明确的等待轮次与执行授权；同一批内为该步建立两次等待，或发卡后又退出等待或改变有效执行授权，返回 409 `HUMAN_CONFIRMATIONS_AMBIGUOUS_WAIT`。

网络重试沿用原 eventId 及完整请求体。产品实际办理成功后，继续用 `step.card_handled` 上报逐卡回执，本例的 `waitEventId` 为 `wait-review-1`，`cardId` 为 `review-17`。现有 `OUTPUT_FRAMES(scope=STEP)` 发卡、更新和撤回接口继续可用。

任务 topic 的 `STATE_CHANGE` 指出受影响的步骤并提示刷新，实际进入等待时会带上状态和 waitEventId。打开步骤的前端从 `task:{taskId}:step:{stepId}` 接收 `STEP_OUTPUT`，授权用户在 `runtime.card` 的 `payload.data` 中取得办理选项，在 `payload.cardUrl` 中取得可选的渲染地址。步骤详情中的 `humanConfirmations.pending[]` 和 `humanConfirmations.history.items[]` 也在卡片顶层返回已提供的 `cardUrl`。任务成员如果不在卡片受众中，只收到该步骤相同 offset 的 `refresh:true` 提示。首次打开、重连或收到刷新提示时，查询 `GET /v1/chat/tasks/{taskId}/steps/{stepId}/process?include=humanConfirmations`；当前用户可办理的卡在 `humanConfirmations.pending`，逐卡回执后在 `humanConfirmations.history.items` 只读展示。每张随状态提交的卡占一个步骤输出序号，独立于任务的 feedSeq；这些卡不新增前端执行历史中的 operation。

<a id="happy"></a>
## 4. 月结主线：从任务规划到显式完成

办理产品应返回稳定的业务回执。需要在步骤详情展示“已办理”时，按[逐卡回执请求和响应](workbench-task-redesign.md#human-card-receipt)提交 `step.card_handled`。主线也展示了仅上报恢复步骤的老客户端；此时历史显示“已关闭，办理结果未确认”。最后一张卡办理完成时可将回执和步骤恢复同批提交。任务事件只发送步骤刷新提示。

以下请求全部为 `POST /v1/internal/tasks/task_0123456789abcdef0123456789abcdef/sync`，生产中替换为实际 taskId。按顺序执行，起点为第 2 节 AGENT 建单的 ACK。V 表示 taskVersion，F 表示 feedSeq。

<a id="ex-tx02"></a>
### 4.1 建单后先上报任务级规划

无需预造步骤。两个原始帧分别产生正文和操作完成事件；任务业务版本仍为 1。 起点：[AGENT：领域 Agent 自主建单](#ex-tx01)的成功回执。

请求：

```json
{
  "kind": "OUTPUT_FRAMES",
  "scope": "TASK",
  "operationId": "op-plan",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "firstFrameNo": "1",
  "frames": [
    {"content":"先核差，再登记。"},
    {"endFlag":true}
  ]
}
```

HTTP 200：

```json
{"lastAcceptedFrameNo":"2","lastOutputSeq":"2","lastFeedSeq":"3"}
```

<a id="ex-tx03"></a>
### 4.2 启动整单，新增分组，规划两个并行步骤

同批先建 g1，再将 s1、s2 加入。两个步骤均 RUNNING；该批只有一个任务版本。 起点：[建单后先上报任务级规划](#ex-tx02)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "plan-1",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "1",
  "changes": [
    {"type":"task.updated","data":{"status":"RUNNING","executingAgents":[{"id":"close-lead","name":"月结主责"}],"agentExecutionStatus":"BUSY"}},
    {"type":"group.upsert","data":{"groupId":"g1","title":"复核","sortOrder":1}},
    {"type":"step.upsert","data":{"stepId":"s1","groupId":"g1","title":"核差","sortOrder":1,"status":"RUNNING","executingAgents":[{"id":"close-lead","name":"月结主责"}],"plannedStart":"2026-11-30T09:03","plannedEnd":"2026-11-30T09:59"}},
    {"type":"step.upsert","data":{"stepId":"s2","groupId":"g1","title":"备款","sortOrder":2,"status":"RUNNING","executingAgents":[{"id":"close-lead","name":"月结主责"}]}}
  ]
}
```

HTTP 200：

```json
{"eventId":"plan-1","taskVersion":"2","assignmentVersion":"1","feedSeq":"4"}
```

<a id="ex-tx04"></a>
### 4.3 步骤首批：心跳和思考

s1 新操作 op-check 从帧 1 开始；心跳计入输入帧号但不计入展示水位。 起点：[启动整单，新增分组，规划两个并行步骤](#ex-tx03)的成功回执。

请求：

```json
{
  "kind": "OUTPUT_FRAMES",
  "scope": "STEP",
  "stepId": "s1",
  "operationId": "op-check",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "firstFrameNo": "1",
  "frames": [
    {"type":"heartbeat"},
    {"type":"think","thinkTitle":"核对两份账表"}
  ]
}
```

HTTP 200：

```json
{"lastAcceptedFrameNo":"2","lastOutputSeq":"1"}
```

<a id="ex-tx05"></a>
### 4.4 步骤续批：正文、SaaS 页面、待人工卡

首帧是 3 而不是上一展示水位加一。待人工卡先报，预先约定状态事件 wait-1；此时尚未使步骤进入待人工。 起点：[步骤首批：心跳和思考](#ex-tx04)的成功回执。

请求：

```json
{
  "kind": "OUTPUT_FRAMES",
  "scope": "STEP",
  "stepId": "s1",
  "operationId": "op-check",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "firstFrameNo": "3",
  "frames": [
    {"content":"差额 1,200 元。"},
    {"type":"workbench.step_card","cardId":"case-page","purpose":"SAAS","action":"UPSERT","appId":"finance","url":"https://finance.example.invalid/cases/17"},
    {"type":"workbench.step_card","cardId":"transit-17","purpose":"HUMAN","action":"UPSERT","appId":"finance","cardType":"transit-review","data":{"caseRef":"case-17"},"waitEventId":"wait-1","visibleUserIds":["u-zhou"]}
  ]
}
```

HTTP 200：

```json
{"lastAcceptedFrameNo":"5","lastOutputSeq":"4"}
```

<a id="ex-tx06"></a>
### 4.5 提交尾帧：只结束本次操作

等待本批 ACK 再收口业务状态。当前 s1、s2、整单仍然 RUNNING。 起点：[步骤续批：正文、SaaS 页面、待人工卡](#ex-tx05)的成功回执。

请求：

```json
{
  "kind": "OUTPUT_FRAMES",
  "scope": "STEP",
  "stepId": "s1",
  "operationId": "op-check",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "firstFrameNo": "6",
  "frames": [
    {"endFlag":true}
  ]
}
```

HTTP 200：

```json
{"lastAcceptedFrameNo":"6","lastOutputSeq":"5"}
```

<a id="ex-tx07"></a>
### 4.6 s1 独立进入待人工；s2 继续执行

eventId 与人工卡的 waitEventId 匹配。仅有权限的周复核可在本轮等待中看到办理入口；s2 不随之等待。 起点：[提交尾帧：只结束本次操作](#ex-tx06)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "wait-1",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "2",
  "changes": [
    {"type":"step.updated","data":{"stepId":"s1","status":"WAITING_HUMAN"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"wait-1","taskVersion":"3","assignmentVersion":"1","feedSeq":"5"}
```

<a id="ex-tx10"></a>
### 4.7 人工已在产品办理，Agent 恢复 s1

待办答案传给产品，不是发给本接口。此处同步已办理的业务事实和登记号；不必重传原卡、历史输出或答案。 起点：[s1 独立进入待人工；s2 继续执行](#ex-tx07)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "resume-1",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "3",
  "changes": [
    {"type":"step.updated","data":{"stepId":"s1","status":"RUNNING","statusDescription":"已确认，登记号 J17"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"resume-1","taskVersion":"4","assignmentVersion":"1","feedSeq":"6"}
```

<a id="ex-tx11"></a>
### 4.8 同一步的新操作：登记结果并结束输出

新 operationId 的 firstFrameNo 重新从 1 开始，步骤展示序号则从 5 之后接着增长。 起点：[人工已在产品办理，Agent 恢复 s1](#ex-tx10)的成功回执。

请求：

```json
{
  "kind": "OUTPUT_FRAMES",
  "scope": "STEP",
  "stepId": "s1",
  "operationId": "op-post",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "firstFrameNo": "1",
  "frames": [
    {"content":"已登记在途款 J17。"},
    {"endFlag":true}
  ]
}
```

HTTP 200：

```json
{"lastAcceptedFrameNo":"2","lastOutputSeq":"7"}
```

<a id="ex-tx12"></a>
### 4.9 写步骤摘要、完成 s1，并更换整单责任 Agent

该步的三个业务动作按数组顺序冻结；executionDetails 不代替 summary，也不代表三轮 operation。所有当前任务成员可从步骤过程接口读取，同一事件原样重发返回原回执；即使首次未传，后续新事件也不能补录、覆盖或清空（409 EXECUTION_DETAILS_NOT_AT_COMPLETION）。不要上报受限问卷答案或凭据。没有开放操作后，原主责把交接放本批最后。一笔 ACK 给出新 assignmentVersion=2；操作结束没有自动替它写摘要。 起点：[同一步的新操作：登记结果并结束输出](#ex-tx11)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "handoff-1",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "4",
  "changes": [
    {"type":"step.updated","data":{"stepId":"s1","status":"COMPLETED","summary":"1,200 元已按在途款登记 J17。","executionDetails":[{"title":"核对账表","result":"确认差额 1,200 元"},{"title":"登记在途款","result":"凭证 J17"},{"title":"归档复核记录"}]}},
    {"type":"task.assigned","data":{"responsibleAgent":{"id":"recon-agent","name":"对账助手"}}}
  ]
}
```

HTTP 200：

```json
{"eventId":"handoff-1","taskVersion":"5","assignmentVersion":"2","feedSeq":"7"}
```

<a id="ex-tx13"></a>
### 4.10 新主责在新一代重新指派 s2 执行方

显式更新步骤名单才授权该步；task.updated 的 executingAgents 仅更新整单展示。 起点：[写步骤摘要、完成 s1，并更换整单责任 Agent](#ex-tx12)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "accept-2",
  "agentId": "recon-agent",
  "assignmentVersion": "2",
  "expectedTaskVersion": "5",
  "changes": [
    {"type":"step.updated","data":{"stepId":"s2","executingAgents":[{"id":"recon-agent","name":"对账助手"}]}},
    {"type":"task.updated","data":{"executingAgents":[{"id":"recon-agent","name":"对账助手"}]}}
  ]
}
```

HTTP 200：

```json
{"eventId":"accept-2","taskVersion":"6","assignmentVersion":"2","feedSeq":"8"}
```

<a id="ex-tx14"></a>
### 4.11 完成 s2

已有或同批提交的摘要不能为空。两个步骤均完成后，整单仍在 RUNNING。 起点：[新主责在新一代重新指派 s2 执行方](#ex-tx13)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "done-s2",
  "agentId": "recon-agent",
  "assignmentVersion": "2",
  "expectedTaskVersion": "6",
  "changes": [
    {"type":"step.updated","data":{"stepId":"s2","status":"COMPLETED","summary":"备款核对完成。"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"done-s2","taskVersion":"7","assignmentVersion":"2","feedSeq":"9"}
```

<a id="ex-tx15"></a>
### 4.12 显式完成整单

新主责单独确认整单完成；任务最终 V8/F10，核差步骤的独立展示水位为 7。 起点：[完成 s2](#ex-tx14)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "done-task",
  "agentId": "recon-agent",
  "assignmentVersion": "2",
  "expectedTaskVersion": "7",
  "changes": [
    {"type":"task.updated","data":{"status":"COMPLETED","progressSummary":"账差已处理，备款已复核。","executingAgents":[],"agentExecutionStatus":"DONE"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"done-task","taskVersion":"8","assignmentVersion":"2","feedSeq":"10"}
```

<a id="variants"></a>
## 5. 备选回调：维护计划、异常流转、委派与卡片

**不要接在主线最终 V8 后依次发送。** 每个示例都链接到自己的前置回执；相同起点的不同例子是备选分支，完整请求的版本号也按该分支取值。

| 场景 | 示例 |
|---|---|
| 分组与步骤维护 | [换组并删除原组（不重建步骤）](#ex-move)；[修改已有分组：改名、调整顺序](#ex-edit-group)；[修改步骤字段](#ex-edit-step)；[向已有组新增待处理步骤](#ex-add-draft)；[删除尚无执行历史的步骤](#ex-drop-draft) |
| 任务详情字段 | [仅更新任务资料、成员和计划](#ex-edit-meta) |
| 暂停、人工、失败、跳过、终止与删除 | [整单与指定步骤暂停](#ex-pause-all)；[整单及步骤恢复](#ex-unpause-all)；[整单也需要等待人工](#ex-human-all)；[人工办理后整单及该步恢复](#ex-from-human-all)；[步骤失败并上报整单异常](#ex-failure)；[失败后重启](#ex-retry-failed)；[跳过异常步骤，而不是删除步骤](#ex-skip-failed)；[只终止一个步骤](#ex-stop-step)；[上报整单已终止](#ex-terminated)；[已完成后，按用户已确认的删除请求逻辑删除](#ex-deleted) |
| 步骤执行方委派 | [主责将一步授权给协作 Agent](#ex-grant-step)；[由被指派 Agent 上报该步的进展](#ex-delegated) |
| 心跳、卡片修改和撤回 | [只报心跳：收到输入但没有新增展示事件](#ex-heartbeat)；[撤回 SaaS 卡片](#ex-remove)；[更新既有卡片（不是发送第二张卡）](#ex-edit-cards)；[撤回人工办理卡](#ex-remove-human) |

<a id="ex-move"></a>
### 5.1 换组并删除原组（不重建步骤）

从主线“启动整单、创建 g1/s1/s2”后分支。先建 g2，保留 s1、s2 的 ID，改 groupId 并重排，再移除已空的 g1。 起点：[启动整单，新增分组，规划两个并行步骤](#ex-tx03)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "2",
  "eventId": "plan-move",
  "changes": [
    {"type":"group.upsert","data":{"groupId":"g2","title":"月结复核（二组）","sortOrder":2}},
    {"type":"step.upsert","data":{"stepId":"s1","groupId":"g2","sortOrder":2}},
    {"type":"step.upsert","data":{"stepId":"s2","groupId":"g2","sortOrder":1}},
    {"type":"group.removed","data":{"groupId":"g1"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"plan-move","taskVersion":"3","assignmentVersion":"1","feedSeq":"5"}
```

<a id="ex-edit-group"></a>
### 5.2 修改已有分组：改名、调整顺序

接上例，复用 g2；不会新增第二个分组。 起点：[换组并删除原组（不重建步骤）](#ex-move)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "edit-group",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "3",
  "changes": [
    {"type":"group.upsert","data":{"groupId":"g2","title":"月结终审","sortOrder":5,"summary":"账差复核结果已汇总"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"edit-group","taskVersion":"4","assignmentVersion":"1","feedSeq":"6"}
```

<a id="ex-edit-step"></a>
### 5.3 修改步骤字段，移出分组并调整顺序

接上例。s2 仍存在；显式 groupId:null 变成未分组，不是删除；plannedEnd:null 清空截止时间。 起点：[修改已有分组：改名、调整顺序](#ex-edit-group)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "edit-step",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "4",
  "changes": [
    {"type":"step.updated","data":{"stepId":"s2","groupId":null,"title":"备款核对","sortOrder":3,"description":"核对余额及在途凭证","statusDescription":"等待最新清单","plannedStart":"2026-11-30T09:30","plannedEnd":null}}
  ]
}
```

HTTP 200：

```json
{"eventId":"edit-step","taskVersion":"5","assignmentVersion":"1","feedSeq":"7"}
```

<a id="ex-add-draft"></a>
### 5.4 向已有组新增待处理步骤

接上例。s3 是尚未实际执行的草案。 起点：[修改步骤字段，移出分组并调整顺序](#ex-edit-step)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "add-draft",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "5",
  "changes": [
    {"type":"step.upsert","data":{"stepId":"s3","groupId":"g2","title":"打印差异表","sortOrder":6,"status":"PENDING"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"add-draft","taskVersion":"6","assignmentVersion":"1","feedSeq":"8"}
```

<a id="ex-drop-draft"></a>
### 5.5 删除尚无执行历史的步骤

接上例。只传 stepId；不会清除其他步骤，也不要再用 s3 作新步骤 ID。 起点：[向已有组新增待处理步骤](#ex-add-draft)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "drop-draft",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "6",
  "changes": [
    {"type":"step.removed","data":{"stepId":"s3"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"drop-draft","taskVersion":"7","assignmentVersion":"1","feedSeq":"9"}
```

<a id="ex-edit-meta"></a>
### 5.6 仅更新任务资料、成员和计划，不改变任务状态

独立，从主线规划完成（V2/F4）起。名单和扩展对象是全量替换；不传 status 不触发状态迁移。 起点：[启动整单，新增分组，规划两个并行步骤](#ex-tx03)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "edit-meta",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "2",
  "changes": [
    {"type":"task.updated","data":{"title":"十一月月结复核（补充资料）","owner":{"id":"u-lin","name":"林会计"},"participants":[{"id":"u-zhou","name":"周复核"}],"description":"包含银行在途款","businessCode":"CL-202611","tags":["月结","复核"],"collaboratingAgents":[{"id":"recon-agent","name":"对账助手"}],"recommendedSkills":[{"id":"skill-recon-017","name":"凭证核查"}],"executingAgents":[{"id":"close-lead","name":"月结主责"}],"progressSummary":"取得银行清单","statusDescription":"核对中","plannedStart":"2026-11-30T08:00","plannedEnd":"2026-11-30T20:00","agentExecutionStatus":"BUSY","extensions":{"currency":"CNY"},"taskContext":{"period":"2026-11"}}}
  ]
}
```

HTTP 200：

```json
{"eventId":"edit-meta","taskVersion":"3","assignmentVersion":"1","feedSeq":"5"}
```

<a id="ex-pause-all"></a>
### 5.7 整单与指定步骤暂停

从 V2/F4，三个状态分别明确上报。若只暂停一个步骤，只传对应 step.updated。 起点：[启动整单，新增分组，规划两个并行步骤](#ex-tx03)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "pause-all",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "2",
  "changes": [
    {"type":"step.updated","data":{"stepId":"s1","status":"PAUSED"}},
    {"type":"step.updated","data":{"stepId":"s2","status":"PAUSED"}},
    {"type":"task.updated","data":{"status":"PAUSED"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"pause-all","taskVersion":"3","assignmentVersion":"1","feedSeq":"5"}
```

<a id="ex-unpause-all"></a>
### 5.8 整单及步骤恢复

接暂停例；人点击按钮只是意图，此请求才是恢复事实。 起点：[整单与指定步骤暂停](#ex-pause-all)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "unpause-all",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "3",
  "changes": [
    {"type":"task.updated","data":{"status":"RUNNING"}},
    {"type":"step.updated","data":{"stepId":"s1","status":"RUNNING"}},
    {"type":"step.updated","data":{"stepId":"s2","status":"RUNNING"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"unpause-all","taskVersion":"4","assignmentVersion":"1","feedSeq":"6"}
```

<a id="ex-human-all"></a>
### 5.9 整单也需要等待人工

从 V2/F4，不接暂停例。单步等待不足以改变整单；业务需整单等待时显式同时上报。 起点：[启动整单，新增分组，规划两个并行步骤](#ex-tx03)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "human-all",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "2",
  "changes": [
    {"type":"step.updated","data":{"stepId":"s1","status":"WAITING_HUMAN"}},
    {"type":"task.updated","data":{"status":"WAITING_HUMAN"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"human-all","taskVersion":"3","assignmentVersion":"1","feedSeq":"5"}
```

<a id="ex-from-human-all"></a>
### 5.10 人工办理后整单及该步恢复

接上例，单步场景则参考主线的 resume-1。 起点：[整单也需要等待人工](#ex-human-all)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "from-human-all",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "3",
  "changes": [
    {"type":"task.updated","data":{"status":"RUNNING"}},
    {"type":"step.updated","data":{"stepId":"s1","status":"RUNNING"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"from-human-all","taskVersion":"4","assignmentVersion":"1","feedSeq":"6"}
```

<a id="ex-failure"></a>
### 5.11 步骤失败并上报整单异常

从 V2/F4。写清失败原因；若只影响单步，省略 task.updated，其他并行步骤可继续。 起点：[启动整单，新增分组，规划两个并行步骤](#ex-tx03)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "failure",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "2",
  "changes": [
    {"type":"step.updated","data":{"stepId":"s1","status":"FAILED","statusDescription":"凭证源暂不可用"}},
    {"type":"task.updated","data":{"status":"FAILED","statusDescription":"等待源系统恢复"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"failure","taskVersion":"3","assignmentVersion":"1","feedSeq":"5"}
```

<a id="ex-retry-failed"></a>
### 5.12 失败后重启

接异常例。新的业务执行用新的 operationId，不能把上一次失败的开放操作当作同一轮继续。 起点：[步骤失败并上报整单异常](#ex-failure)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "retry-failed",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "3",
  "changes": [
    {"type":"task.updated","data":{"status":"RUNNING"}},
    {"type":"step.updated","data":{"stepId":"s1","status":"RUNNING"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"retry-failed","taskVersion":"4","assignmentVersion":"1","feedSeq":"6"}
```

<a id="ex-skip-failed"></a>
### 5.13 跳过异常步骤，而不是删除步骤

替代“失败后重启”。跳过只用于 PENDING 或 FAILED 步骤。若原步骤在 RUNNING，不可直接改成 SKIPPED。 起点：[步骤失败并上报整单异常](#ex-failure)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "skip-failed",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "3",
  "changes": [
    {"type":"task.updated","data":{"status":"RUNNING"}},
    {"type":"step.updated","data":{"stepId":"s1","status":"SKIPPED","statusDescription":"按业务规则免核，保留计划记录"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"skip-failed","taskVersion":"4","assignmentVersion":"1","feedSeq":"6"}
```

<a id="ex-stop-step"></a>
### 5.14 只终止一个步骤

从 V2/F4。s2 和整单不受此状态变化自动影响；不要把 TERMINATED 当作成功完成。 起点：[启动整单，新增分组，规划两个并行步骤](#ex-tx03)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "stop-step",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "2",
  "changes": [
    {"type":"step.updated","data":{"stepId":"s1","status":"TERMINATED"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"stop-step","taskVersion":"3","assignmentVersion":"1","feedSeq":"5"}
```

<a id="ex-terminated"></a>
### 5.15 上报整单已终止

单独从主线 wait-1 的 V3/F5 起。任务终止与逻辑删除分开；这不是请求 ChatService 替 Agent 停止计算。 起点：[s1 独立进入待人工；s2 继续执行](#ex-tx07)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "terminate-branch",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "3",
  "changes": [
    {"type":"task.updated","data":{"status":"TERMINATED"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"terminate-branch","taskVersion":"4","assignmentVersion":"1","feedSeq":"6"}
```

<a id="ex-deleted"></a>
### 5.16 已完成后，按用户已确认的删除请求逻辑删除

从主线最终 V8/F10 起。先决条件：责任人对当前版本、指派和 requestId=ctl-delete-01 的删除操作已有有效确认；仅持有 taskId 或自行编造 requestId 不够。 起点：[显式完成整单](#ex-tx15)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "delete-branch",
  "agentId": "recon-agent",
  "assignmentVersion": "2",
  "expectedTaskVersion": "8",
  "changes": [
    {"type":"task.deleted","data":{"requestId":"ctl-delete-01"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"delete-branch","taskVersion":"9","assignmentVersion":"2","feedSeq":"11"}
```

<a id="ex-grant-step"></a>
### 5.17 主责将一步授权给协作 Agent

独立从 V2/F4 起，步骤没有开放操作。此处换执行人，不发生整单交接。 起点：[启动整单，新增分组，规划两个并行步骤](#ex-tx03)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "grant-step",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "expectedTaskVersion": "2",
  "changes": [
    {"type":"step.updated","data":{"stepId":"s1","executingAgents":[{"id":"recon-agent","name":"对账助手"}]}}
  ]
}
```

HTTP 200：

```json
{"eventId":"grant-step","taskVersion":"3","assignmentVersion":"1","feedSeq":"5"}
```

<a id="ex-delegated"></a>
### 5.18 由被指派 Agent 上报该步的进展

接上例。上报者变为 recon-agent；仍使用整单 assignmentVersion=1，不能上报分组或 task.updated。 起点：[主责将一步授权给协作 Agent](#ex-grant-step)的成功回执。

请求：

```json
{
  "kind": "STATE_CHANGE",
  "eventId": "delegated",
  "agentId": "recon-agent",
  "assignmentVersion": "1",
  "expectedTaskVersion": "3",
  "changes": [
    {"type":"step.updated","data":{"stepId":"s1","statusDescription":"对账助手已收取凭证清单","summary":"已核验首批凭证"}}
  ]
}
```

HTTP 200：

```json
{"eventId":"delegated","taskVersion":"4","assignmentVersion":"1","feedSeq":"6"}
```

<a id="ex-heartbeat"></a>
### 5.19 只报心跳：收到输入但没有新增展示事件

从 V2/F4 起，s1 尚无输出；该操作的下一批输入帧号为 2，不是 1。 起点：[启动整单，新增分组，规划两个并行步骤](#ex-tx03)的成功回执。

请求：

```json
{
  "kind": "OUTPUT_FRAMES",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "scope": "STEP",
  "stepId": "s1",
  "operationId": "heartbeat-example",
  "firstFrameNo": "1",
  "frames": [
    {"type":"heartbeat"}
  ]
}
```

HTTP 200：

```json
{"lastAcceptedFrameNo":"1","lastOutputSeq":"0"}
```

<a id="ex-remove"></a>
### 5.20 撤回 SaaS 卡片

从主线 op-check 已接收到帧 5 的位置分支，替代原主线帧 6；不要先发 endFlag。撤回 HUMAN 卡同结构，但 purpose 必须为 HUMAN。 起点：[步骤续批：正文、SaaS 页面、待人工卡](#ex-tx05)的成功回执。

请求：

```json
{
  "kind": "OUTPUT_FRAMES",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "scope": "STEP",
  "stepId": "s1",
  "operationId": "op-check",
  "firstFrameNo": "6",
  "frames": [
    {"type":"workbench.step_card","cardId":"case-page","purpose":"SAAS","action":"REMOVE"}
  ]
}
```

HTTP 200：

```json
{"lastAcceptedFrameNo":"6","lastOutputSeq":"5"}
```

<a id="ex-edit-cards"></a>
### 5.21 更新既有卡片（不是发送第二张卡）

独立从帧 5 起。相同 cardId、purpose，以完整 UPSERT 描述替换；HUMAN 卡仍关联同一等待轮次。 起点：[步骤续批：正文、SaaS 页面、待人工卡](#ex-tx05)的成功回执。

请求：

```json
{
  "kind": "OUTPUT_FRAMES",
  "scope": "STEP",
  "stepId": "s1",
  "operationId": "op-check",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "firstFrameNo": "6",
  "frames": [
    {"type":"workbench.step_card","cardId":"case-page","purpose":"SAAS","action":"UPSERT","appId":"finance","url":"https://finance.example.invalid/cases/18","title":"最新凭证"},
    {"type":"workbench.step_card","cardId":"transit-17","purpose":"HUMAN","action":"UPSERT","appId":"finance","cardType":"transit-review","data":{"caseRef":"case-18"},"waitEventId":"wait-1","visibleUserIds":["u-zhou"],"title":"核对修订记录"}
  ]
}
```

HTTP 200：

```json
{"lastAcceptedFrameNo":"7","lastOutputSeq":"6"}
```

<a id="ex-remove-human"></a>
### 5.22 撤回人工办理卡

接上例。撤卡不等于完成办理，仍须由 Agent 上报实际步骤状态。 起点：[更新既有卡片（不是发送第二张卡）](#ex-edit-cards)的成功回执。

请求：

```json
{
  "kind": "OUTPUT_FRAMES",
  "scope": "STEP",
  "stepId": "s1",
  "operationId": "op-check",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "firstFrameNo": "8",
  "frames": [
    {"type":"workbench.step_card","purpose":"HUMAN","action":"REMOVE","cardId":"transit-17"}
  ]
}
```

HTTP 200：

```json
{"lastAcceptedFrameNo":"8","lastOutputSeq":"7"}
```

<a id="ex-display"></a>
### 5.23 普通步骤输出：工具、进度、引用和业务卡

起点：[规划完成](#ex-tx03)，步骤 s1 还没有输出。下面八个帧依次展示思考开始、工具结果、思考结束、生成进度、来源引用、普通业务卡、正文和操作结束。普通业务卡既不修改步骤状态，也不同于用于 SaaS/人工页签的 `workbench.step_card`。一组展示帧可拆成多个 HTTP 批次，不必攒到操作结束才发。

请求：

```json
{
  "kind": "OUTPUT_FRAMES",
  "scope": "STEP",
  "stepId": "s1",
  "operationId": "op-review",
  "agentId": "close-lead",
  "assignmentVersion": "1",
  "firstFrameNo": "1",
  "frames": [
    {"type":"think","thinkState":"start","thinkTitle":"核对凭证"},
    {"type":"tool","toolTitle":"查询总账","toolMatchRes":"命中 J17"},
    {"type":"think","thinkState":"stop"},
    {"state":"GENERATE","stateDesc":"正在编制结论"},
    {"sourceDocuments":[{"title":"凭证 J17"}]},
    {"diyCardScene":{"caseRef":"J17"}},
    {"content":"总账与凭证一致。"},
    {"endFlag":true}
  ]
}
```

HTTP 200：

```json
{"lastAcceptedFrameNo":"8","lastOutputSeq":"8"}
```

<a id="retry"></a>
## 6. 错误响应与安全重试

错误响应一律按 HTTP 状态和 `code` 判断，不依赖异常文案。常见返回如下；字段校验使用 `INVALID_<字段或规则>`，不是固定一条错误消息。

| HTTP / code | 典型原因 | 调用方处理 |
|---|---|---|
| 400 INVALID_TENANT_ID | 独立建单未传 tenantId 且无兼容登记，或所传值不合法 | 提交 SDK 实际使用的非空白租户字符串。 |
| 400 INVALID_SCHEMA_REQUIRED / INVALID_UNREGISTERED_FIELD | 严格模式下非空扩展缺少应用字典，或任一模式下已有字典未登记所传字段 | 发布相应字段定义，或移除这些扩展字段。 |
| 400 INVALID_MIXED_BATCH、INVALID_INITIAL_STATUS、INVALID_PLAN_INTERVAL | 混合两种回调、新建就报完成、计划时间倒置 | 改正请求。交接必须在最后、删除必须单独成批。 |
| 403 TASK_ACCESS_DENIED | 非主责改计划、过期授权执行者写步骤、CHAT 绑定不符（例如请求 tenantId 与来源会话租户不一致）或缺删除证明等 | 核对实际责任、凭据或授权，不换个 agentId 冒名重试。 |
| 404 TASK_RESOURCE_NOT_FOUND | 路径中的任务或新变化引用的计划对象不存在 | 核对建单回执中的 taskId 和计划对象 ID。 |
| 409 APP_TENANT_AMBIGUOUS | 旧的独立建单请求省略了 tenantId，appId 现有登记包含多个不同租户 | 补传实际 tenantId，用原 requestId 重试。 |
| 409 CREATE_KEY_CONFLICT / EVENT_CONFLICT / BATCH_CONFLICT | 同一个建单/状态事件/已接受输入批次键，但内容不同 | 不覆盖原记录。网络重试须原样；确实是新业务事实才使用新事件号或下一个输入位置。 |
| 409 STALE_TASK_VERSION / STALE_ASSIGNMENT | 另一批已修改任务 / 主责已交接 | 由接入方协调最新已接受状态、指派及授权，重新判断原意图是否仍有效，不盲改版本。两个机机接口不包含 GET 查询。 |
| 409 GROUP_NOT_EMPTY / STEP_IN_USE / PLAN_ITEM_REMOVED | 删除组时仍有步骤、该步骤不可移除、复用已删除 ID | 先移走步骤或按规则收口；真实的新计划项用新 ID。 |
| 409 INVALID_TRANSITION / STEP_NOT_SETTLED / TASK_NOT_SETTLED / TERMINAL | 非法流转、缺步骤摘要或仍有开放操作、整单收口条件不满足、终态后再提交业务变化 | 先修复前置条件，不能把控制请求或输出尾帧当作完成证明。 |
| 409 STEP_HAS_OPEN_OPERATIONS / HANDOFF_HAS_OPEN_OPERATIONS | 操作仍在执行，试图改步骤授权 / 交接整单 | 先收尾再换指派。 |
| 409 HUMAN_CONFIRMATIONS_NOT_IN_WAIT | 发卡时步骤未进入等待，或无法定位当前有效等待轮次 | 先核对步骤快照和状态，用 step.updated 进入或维持 WAITING_HUMAN 后发卡。 |
| 409 HUMAN_CONFIRMATIONS_AMBIGUOUS_WAIT | 同批操作使发卡步骤出现多次等待，或发卡后又退出等待或改变有效授权 | 将不同等待轮次或授权变更拆成独立状态批。 |
| 409 CARD_RECEIPT_CONFLICT / CARD_RECEIPT_UNAVAILABLE | 另一批重复确认同一卡或重复使用本任务的回执号 / 本轮卡未生效、已撤回或源授权已失效 | 核对一步一轮一卡的身份及当前指派。ACK 丢失时按同一 eventId 和原内容重试。 |
| 409 HUMAN_CARD_ALREADY_HANDLED | 新的 UPSERT 尝试改写已办卡的卡面 | 下一次业务确认使用新轮次或新卡片实例。 |
| 409 FRAME_GAP / OPERATION_MISMATCH / OPERATION_CLOSED | 输入不连续、复用其他范围/人员的操作号、已关闭或当前状态不允许输出 | 按 expectedFrameNo 补送，不跳号；新业务轮次必须新建操作。 |
| 413 BATCH_TOO_LARGE / TOO_MANY_FRAMES / OPERATION_TOO_LARGE | 超批次字节、帧数或整轮累计容量 | 前两者拆分未接受的批次并保持首帧号连续；整轮累计上限不能靠拆同一操作的 HTTP 包绕过。 |

**三个容易混淆的重试：**

1. **建单 ACK 丢失**：同租户、同 appId 原样重发原 requestId。首次 201，重发 200，taskId 相同；即使任务已经推进也不会以当前任务版本替换原始回执。显式与省略 tenantId 的请求解析到同一租户时，只要其他内容一致，就可取回同一回执。CHAT 重发沿用首次建单的来源字段。升级前只传 `taskCreationContext` 的旧请求，重发时仍使用有效凭据并保持原业务请求体。切换为 `sessionId` 会改变请求指纹。
2. **状态 ACK 丢失**：原样重发同 taskId、eventId 和原正文（包括旧 expectedTaskVersion），命中返回原回执，不新增长版本。不要修改期望版本后仍使用旧事件号；同号不同内容会冲突。
3. **输出 ACK 丢失**：保留原 operationId、scope、stepId（如有）、agentId、assignmentVersion、firstFrameNo 和完整 frames 原样重发。幂等按**批**，不把已接收帧改成不同批界或补发整个操作全文。展示回放有保留期，回放内容过期不等于该批可以再次追加。

**缺号实例**：主线“步骤首批”已收至帧 2。错误地以下列请求直接发送帧 4，服务不会追加任何内容：

```json
{"kind":"OUTPUT_FRAMES","scope":"STEP","stepId":"s1","operationId":"op-check","agentId":"close-lead","assignmentVersion":"1","firstFrameNo":"4","frames":[{"content":"遗漏了第三帧。"}]}
```

HTTP 409；`expectedFrameNo` 是下一条**输入帧号**，不是前端展示游标：

```json
{"code":"FRAME_GAP","expectedFrameNo":"3"}
```

**过早完成实例**：从主线规划完成 V2/F4 起，s1、s2 均在运行，尚未开始步骤输出。主责上报：

```json
{"kind":"STATE_CHANGE","eventId":"too-early","agentId":"close-lead","assignmentVersion":"1","expectedTaskVersion":"2","changes":[{"type":"task.updated","data":{"status":"COMPLETED"}}]}
```

HTTP 409；`blockedStepIds` 和 `blockedOperationIds` 分别列出阻碍整单成功完成的步骤和操作。本例没有开放操作：

```json
{"code":"TASK_NOT_SETTLED","taskId":"task_0123456789abcdef0123456789abcdef","taskVersion":"2","blockedStepIds":["s1","s2"],"blockedOperationIds":[]}
```

**找不到任务。** 回调路径中的 taskId 不存在时，服务返回 HTTP 404。

```json
{"code":"TASK_RESOURCE_NOT_FOUND"}
```

需要对照前端实际收到哪些数据时，见[前端消费手册](workbench-frontend-integration.md)。状态通知只公开变化摘要或刷新提示，不是把 Agent 的原始 data 或受限卡片广播给所有成员。
