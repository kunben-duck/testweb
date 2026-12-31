# 产品与领域 Agent 接入手册

> 目标契约示例，不是运行记录。示例源：[详细设计与逐笔账本](workbench-task-redesign.md)。

[Agent Swagger](../../openapi/workbench-agent-v1.json) · [总 Swagger](../../openapi/workbench-tasks-v1.json) · [月结样本](monthly-close-example.json)

## 2. Agent / 产品写接口

产品和 Agent 通过企业网关向 `POST /v1/internal/tasks` 或 `POST /v1/internal/tasks/{taskId}/sync` 提交 JSON。网关负责调用方鉴权。接入方若要求某个服务只能代表指定应用建单，在网关按调用方身份限制允许的 `appId`。独立建单方在 JSON 顶层传 `tenantId` 指明任务归属。回调沿用已存归属，拒绝传入 `tenantId`。两个接口都无需传 `X-Tenant-Id`。

`AGENT`、`EXTERNAL` 和 `SCHEDULED` 建单在请求体传企业 SDK 使用的 `tenantId`，无需为应用登记租户映射。为兼容旧请求，省略此字段时使用应用现有字典登记的唯一租户。查不到归属返回 `400 INVALID_TENANT_ID`，找到多个不同租户返回 `409 APP_TENANT_AMBIGUOUS`。同一租户的多个字典版本只算一个归属。

`CHAT` 建单时，将本轮 ChatService 投递给 Agent 的顶层 `chatSessionId` 原样填入建单请求的 `sessionId`。Agent 请求上的 `sessionId` 用来续接领域运行时会话，可能与平台会话 ID 不同。服务从有效来源会话读取租户，若同时传入 `tenantId` 则须与会话租户一致，否则返回 `403 TASK_ACCESS_DENIED`。

同步用全局唯一的 `taskId` 锁定原任务，沿用任务保存的租户查幂等回执、应用状态变化或追加输出。新写入按业务主责、步骤执行方、指派代数及相应版本校验。

以下均为目标字段；**新协议的版本、帧号和序号游标在 JSON 使用十进制字符串**，序号从 1 开始，0 表示尚无记录；已有非工作台 Run 协议不改。requestId（含 Runs 快捷动作）、eventId、stepId、groupId、operationId、agentId、appId 等输入机读标识须匹配 `^[A-Za-z0-9_.-]{1,128}$`。名称、标题、正文、签名凭据、opaque 分页游标不套用该标识规则。

### 2.1 POST /v1/internal/tasks

产品、Agent、定时触发或对话 Agent → ChatService。[无字典普通建单示例](domain-agent-machine-api.md#ex-EXTERNAL)可直接复制。使用扩展字段的示例见[事务 01](workbench-task-redesign.md#tx01)，对话变体见[对话建单](workbench-task-redesign.md#chatcreate)。

| 字段（类型） | 必填及来源 |
|---|---|
| requestId、channel、locale（string） | 必填；requestId 是租户和应用范围内的稳定建单号；channel 为 EXTERNAL/AGENT/SCHEDULED/CHAT；locale 为 zh/en |
| tenantId（顶层 string） | 独立建单传企业 SDK 使用的原始 Unicode 字符串，非空白，最多 128 个 Unicode 码点，不含 NUL（U+0000）或未配对的代理码元。兼容旧请求和 CHAT 的规则见上文。 |
| appId、appName（顶层 string） | 均必填。appId 与 tenantId 共同确定应用和建单幂等范围。appName 用于展示。 |
| owner、responsibleAgent（{id,name}） | 主责 Agent 必填。CHAT 的 owner 可省略，使用来源会话用户；其他渠道必填。 |
| creator（{type,id,name}）、title、status、agentExecutionStatus | CHAT 的 creator 可省略，默认为来源会话用户、类型 USER。显式填 owner 或 creator 时须匹配该用户；缺一项复用另一项的显示名，两项均缺时用用户 ID 展示。其他渠道 creator 必填；PRODUCT 的 id 与 appId 一致。其余三项各渠道均必填：任务名称 ≤300 字，初态 PENDING，机机状态按产品定义。 |
| executingAgents（对象数组） | 必传，允许 []；参与人 participants、协作 collaboratingAgents、recommendedSkills 同为 {id,name} 数组但可省略 |
| businessCode、tags、description、statusDescription、progressSummary | 可选；分别为业务编码、标签字符串数组、描述、状态说明和进展简述；描述/进展简述 ≤1000 字 |
| plannedStart、plannedEnd（string） | 分别可选；任务和步骤均使用北京时间的分钟字符串，例如 `2026-11-30T09:03`。不另传精度、时区或偏移量 |
| taskContext、extensions | 可选对象。extensions 最多 64 个键，缺省或为 {} 时无需字典。非空时默认须登记字段，联调例外见下文 |
| sessionId（string） | CHAT 建单填写来源平台会话 ID，取本轮 Agent 请求顶层的 chatSessionId。其他渠道省略。 |
| taskCreationContext（string） | 兼容旧 CHAT 建单。仅在缺少 sessionId 时验证原 Run 签发的短期凭据。其他渠道省略。 |

**任务和步骤的计划时间**统一按北京时间（Asia/Shanghai）传输和展示，格式为 `YYYY-MM-DDTHH:mm`。只传日期或小时、带秒、带偏移量或传对象，均按格式错误返回 400，不补齐、不截断。服务端将所填分钟换算为确定时刻写入 TIMESTAMPTZ，按实际填写的截止分钟计算剩余时间；读取时返回同格式北京时间字符串，前端不按设备时区二次换算。开始和截止可独立省略；更新时缺失表示不修改，显式 null 表示清空。实际启动、完成和审计时间不变。

**建单按租户、应用、请求号去重。** 确定租户后使用主表唯一键 `(tenant_id, app_id, create_request_id)` 定位任务。一个租户下同一应用的所有建单渠道共享 requestId 命名空间，不同应用或租户可以复用同号。每次独立建单建议生成 UUID，网络重试保留原号原内容；两个独立请求若同键同内容，服务端无法将其区分为两份任务。首次建单时，主表和版本 1 的 `task.created` 事件在同一事务写入；将规范化请求指纹存入该事件的 `payload_hash`，将初始公开回执存入 `ack_json`，提交后返回 201。首次成功不需要回读事件。

重试命中已有任务时，用其 `task_id` 和固定的 `task_version=1` 读取创建事件，而不是读取最新事件或用当前主表状态拼回执。指纹相同返回 200 和事件中的原回执；指纹不同返回 409 CREATE_KEY_CONFLICT。两者都不写表、不推送。并发首次提交由主表唯一约束裁决，命中已提交的同键任务走同一重试路径。

指纹使用规范化 JSON（UTF-8、递归对象键排序、数组保序、按数值规范化：RDB NUMBER 的 1 与 1.0 指纹相同，字符串 "1" 不等于数值 1），不含 HTTP 头。显式传入 tenantId 与兼容方式省略 tenantId，只要解析为同一租户且其他内容相同，就返回同一建单回执。按 sessionId 建单的 CHAT 重试使用同一平台会话 ID；旧凭据方式继续比较验签后的身份和绑定关系。升级前只使用 taskCreationContext 的请求，重试时保留原业务请求体和有效凭据。两种方式的指纹不同，在同一建单键下切换会返回 409 CREATE_KEY_CONFLICT。短期 referenceToken 单独签发，不存入事件回执。

### 2.2 POST /v1/internal/tasks/{taskId}/sync

同一批可以先收口多个步骤，再把整单置为 `COMPLETED` 或 `TERMINATED`；整单终态必须是最后一项，否则返回 `400 INVALID_TERMINAL_MUST_BE_LAST` 并回滚整批。交接同样必须位于批尾，`task.deleted` 则必须单独提交。纠正未提交的请求后可以复用原 `eventId`。

Agent → ChatService。一次 POST 只用一种 kind。状态 ACK 与输出 ACK 不通用。网络结果未知只重发**原键原内容**；业务权限不足的 403 不重试，409 先按错误原因修正。格式/枚举/范围不合法 400，超限 413，任务不可见 404。状态和输出均先按 taskId 锁定任务；已接受原批可重取原回执，不代表有权开新批。旧指派不能修改任何数据。

| kind | 必填字段 | 检查与回执 |
|---|---|---|
| STATE_CHANGE | eventId、agentId、assignmentVersion、expectedTaskVersion（默认必填，字符串），changes（非空数组，元素 {type,data}） | 按 (taskId,eventId) 去重；如为新批，事务内依序应用并校验最终状态，一批只产生一个 taskVersion 和一个 feedSeq |
| OUTPUT_FRAMES | agentId、assignmentVersion、scope、operationId、firstFrameNo、frames（非空原始对象数组）；STEP 必传 stepId，TASK 禁止传 | 首批固定 scope/step/执行方，以后不能移用；必须紧接上批最后输入号。按 (任务,操作,首帧号) 去重；相同范围不同哈希或部分重叠拒绝。只返回已提交水位，不等 WS 接收 |

| changes[].type | data 规则 | 允许上报者 |
|---|---|---|
| task.updated | 只传修改项：任务名称、描述、标签、计划、扩展、owner/participants、执行方、状态等；从任务读取所属 appId，不必重传应用信息，不允许换应用或绕过交接修改主责 | 主责；只修改本租户内的任务成员 |
| task.assigned | responsibleAgent:{id,name}；由当前主责指定新主责，单批只交接一次且为最后一项；返回新 assignmentVersion | 旧的当前主责 |
| task.deleted | requestId 指向责任人先前确认的删除动作；必须已有责任人授权的删除意图，并已完成或终止；保留审计与原记录 | 主责；删除后普通读取不可见 |
| group.upsert / group.removed | groupId，新增时必传 title、sortOrder，可传 summary；更新只传差异；删除只传 ID | 主责 |
| step.upsert / step.removed | 新增必传 stepId、title、sortOrder、status；可带 description、groupId、执行方、计划等；移组/重排用已有 ID。补丁中的 description、statusDescription、summary、groupId、plannedStart、plannedEnd 均可显式 null 清空，缺失则不改。移除只传 stepId | 主责 |
| step.updated | stepId 加 status/statusDescription/summary 等变化；进入或维持待人工时执行方可附 humanConfirmations，执行指派仅主责可更新 | 主责或该步当前执行方（仅业务状态/结果） |
| step.card_handled | stepId、waitEventId、cardId、receiptId 关联一张已进入过等待轮次的卡。可附 handledBy、handledAt、resultSummary、resultData。该步有多张卡时逐张确认 | 当前指派代数内，该步骤明确列出的执行者 |

**状态事件号对整份任务唯一**：主责、协作 Agent、交接后的新主责共享命名空间，不按步骤或指派代数重置。建议新事件使用 UUID；不得使用创建事件保留的 `create:` 前缀。按 taskId 锁定任务后，同键同指纹返回原 ACK（200），同键异指纹返回 409，两者都不推进状态、不通知。未命中才按新批检查 expectedTaskVersion 等写入条件；事件顺序以服务端 taskVersion 为准，不按 eventId 排序。输出帧仍按操作和首帧号去重，不使用 eventId。

缺失键表示不修改；可空字段显式 null 表示清空，数组整体替换而非按下标合并。只接受登记字段。默认模式下，新批的 expectedTaskVersion 过期则拒绝**整批**，回读后以新事件号提交修订意图。状态 topic 只给公开变化或“需重读”的标记，绝不把原始 data 无过滤地广播。

**联调模式。** 服务部署配置 `financeex.workbench.relaxed-workflow-validation=true` 后，普通状态推进可省略 `expectedTaskVersion` 或使用旧的正整数字符串，回执仍返回实际递增的版本。步骤可直接完成，任务可先于步骤完成。完成后可补报已有步骤的终态、摘要和完成结果。发卡、交接、成员或执行者变更、移除、终止、删除及办理回执均须提交当前版本。服务仍验证上报权限、指派代数与事件幂等。建单和 `task.updated` 时，若任务未绑定字典且该租户和应用没有字典，服务原样保存 `extensions`，详情可读，不建扩展索引。有字典时仍按登记的字段和类型校验并建索引。两种人工卡写入均容忍接收人缺失或无效。两种模式下，人工卡 `data` 和逐卡回执 `resultData` 均接受 Agent 自定义的 JSON 对象。具体适用字段与同批限制见《领域 Agent 工作台对接指南》第 3 节。以下状态机和错误示例按默认严格模式说明。

步骤首次从 RUNNING 转为 COMPLETED 时，主责可用 step.upsert 或 step.updated、当代该步执行方可用 step.updated，在 data 中附 executionDetails。它是按业务动作顺序排列的数组（最多 128 项），每项仅含非空白 title（必填，最多 100 个 Unicode 码点）和非空白 result（可省略，最多 1000 个码点）。省略或 [] 不留明细；显式 null、错误类型或非法项返回 400，整批不提交。仍须有非空白摘要且本步无开放操作。仅接受首次完成时写入，新事件不得补录、覆盖或清空（409）；原事件原样重发仍返回原 ACK。只报所有当前任务成员都可查看的内容，不传受限答案或凭据。

对外通知仅从输入投影 groupId、title、sortOrder、status、summary；stepId 由 objectId 表示。只要有其他输入字段，顶层同时给 refresh:true，即使已有可见 data 也要重读；例如 title 与 participants 混合更新只公开 title，不给成员或 Agent 名单。实际进入等待时由服务端另加 data.waitEventId。只有既有步骤在 step.upsert/step.updated 中实际改变执行者 ID 集合或授权代数，才另给顶层 executorsChanged:true；新步骤、仅换显示名或同一集合重排都不标。普通 refresh 不等于执行授权变更。

输入帧共用领域聊天归一化规则：心跳无展示序号；展示思考、工具、卡片、正文、完成事件按原顺序产生。首个展示帧建议立即 POST，中间约 200 ms 合批，尾批立即提交。Agent 一次性送齐时只能在该事务提交后看到一批，不伪造打字延迟。起始容量预算沿用 5 MiB/批、128 帧/批、16 MiB/操作，须联调压测。每操作单独序列化解析检查点以恢复跨批标签、未闭合 Parts 和正文。只有 Agent 提供的**可展示过程**进入界面。用户私聊流和 /sync 不双写。

本步骤获授权的执行方可以在进入待人工时通过 [step.updated 同时提交人工卡](workbench-task-redesign.md#inline-human-confirmations)，也可用 `OUTPUT_FRAMES(scope=STEP)` 上报独立的 SaaS 或人工卡。以下是输出批的原始帧格式。两种方式均产生步骤级 `runtime.card` 和 CARD Part。办理成功后由步骤执行方单独提交[逐卡回执](workbench-task-redesign.md#human-card-receipt)。正文、普通卡片和任务级输出不能生成步骤页签。

| 原始帧字段 | 约定 |
|---|---|
| type、cardId、purpose、action | 固定类型 `workbench.step_card`；cardId 在本步骤内稳定，purpose 为 SAAS 或 HUMAN 且不可更换。UPSERT 为完整描述（不是补丁），REMOVE 只携带这四个字段。 |
| appId、url / cardType、data | UPSERT 必传所属应用。SAAS 只允许该应用的可信 HTTPS 页面；HUMAN 携带业务类型和数据，可选填顶层 cardUrl 指定 HTTPS 渲染地址，由产品前端解释。ChatService 校验顶层的跳转和渲染地址。HUMAN 卡的 data 内部字段由产品定义。 |
| visibleUserIds、waitEventId | 人工卡关联本轮进入待人工的状态批 eventId，由 Agent 预先生成。严格模式必传非空成员列表；联调模式只保留数组中匹配当前责任人或参与人的 ID，缺失、非数组或无匹配按无人可见处理；SaaS 可限定接收人，省略时面向当前任务的授权成员。校验接收人范围，不能借卡片扩权。 |

正文和两类卡片同批上报的完整示例见[月结事务 05](workbench-task-redesign.md#tx05)。撤回示例（独立备选：事务 05 后、尾批前，占用输入号 6；不接入主线）：

```json
{"kind":"OUTPUT_FRAMES","agentId":"close-lead","assignmentVersion":"1","scope":"STEP","stepId":"s1","operationId":"op-check","firstFrameNo":"6","frames":[{"type":"workbench.step_card","cardId":"case-page","purpose":"SAAS","action":"REMOVE"}]}
```

这笔提交回 200：

```json
{"lastAcceptedFrameNo":"6","lastOutputSeq":"5"}
```

只在步骤流新增一个撤回标记，不推进任务或步骤业务版本。后续尾批需从输入号 7 开始。更新、撤回均走相同的授权和校验；非法描述拒绝整批，不提交部分正文或水位。

### 2.3 计划调整、无展示帧与重试的完整补例

以下是**互不执行的备选请求**，以事务 03 的 V2/F4 为起点，不接入主线账本。修改标题/顺序用同 ID 的 upsert，步骤移组不复制操作正文；删除是显式变化而不是“本批没出现就删”。示例先新建 g2，把 s1/s2 移过去，再移除已空的 g1：

```json
{"kind":"STATE_CHANGE","agentId":"close-lead","assignmentVersion":"1","expectedTaskVersion":"2","eventId":"plan-move","changes":[{"type":"group.upsert","data":{"groupId":"g2","title":"月结复核（二组）","sortOrder":2}},{"type":"step.upsert","data":{"stepId":"s1","groupId":"g2","sortOrder":2}},{"type":"step.upsert","data":{"stepId":"s2","groupId":"g2","sortOrder":1}},{"type":"group.removed","data":{"groupId":"g1"}}]}
```

成功将只回一次 200：

```json
{"eventId":"plan-move","taskVersion":"3","assignmentVersion":"1","feedSeq":"5"}
```

若只删 g1 而不移走有效步骤则 409 GROUP_NOT_EMPTY，不写表。取消一个从未启动的备选步骤用 `{"type":"step.removed","data":{"stepId":"draft"}}`（changes 元素）；不得用它抹掉正在运行的 s1。

仅心跳也必须 ACK 原始输入，但不制造展示序号。假设 s1 尚无任何操作：

```json
{"kind":"OUTPUT_FRAMES","agentId":"close-lead","assignmentVersion":"1","scope":"STEP","stepId":"s1","operationId":"heartbeat-example","firstFrameNo":"1","frames":[{"type":"heartbeat"}]}
```

响应 200：

```json
{"lastAcceptedFrameNo":"1","lastOutputSeq":"0"}
```

只登记操作、检查点和批次回执，序号区间为 NULL，无 WS/SSE 事件。此操作仍须封口才允许步骤完成。若 Agent 在原批 ACK 不确定时把几批拼成新大批，将无法按原始幂等边界重取回执；应重发精确原批。单个缺号的修复不是重新提交整段历史。

**分组整体摘要**（独立示例，不接入月结主线）。主责 Agent 可在新建或更新分组时传 `summary`，非空白字符串，最多 65,536 个 Unicode 码点。已有分组可只传 `groupId` 和 `summary`；省略摘要保持原值，显式传 `null` 清空。非文本、空白或超长摘要返回 400 `INVALID_summary`，整批不提交。分组摘要不修改步骤摘要、进度或任务状态，也不自动汇总。所有有权查看任务的成员都可见。

```json
{"kind":"STATE_CHANGE","agentId":"tax-lead","assignmentVersion":"1","expectedTaskVersion":"134","eventId":"evt-tax-135","changes":[{"type":"group.upsert","data":{"groupId":"tax-normal","title":"正常计税","sortOrder":3,"summary":"正常计税完成：6 个作业全部成功"}}]}
```

假设原任务版本为 134、任务流游标为 180，成功返回 200：

```json
{"eventId":"evt-tax-135","taskVersion":"135","assignmentVersion":"1","feedSeq":"181"}
```

详情 `groups[].summary` 只在有值时返回。任务 topic 的 `group.upsert` 增量保留本次提交的 `data.summary`，包括清空时的 `null`；仅改标题或顺序时不带摘要。无需订阅步骤过程。

提交非空分组摘要还会向当前任务成员已经绑定的各自会话投递一条只读回答。Agent 不用另发待办、输出帧、会话 ID 或渲染地址。没有绑定会话时只更新工作台，不建会话，不在以后绑定时补发。同组再次上报摘要或改名，沿用原消息；内容未变不重复通知。清空摘要或移除分组时，原卡不再展示。ACK 表示同步事务已提交，不表示用户已收到卡片。

### 2.4 逐张登记人工办理回执

业务产品先校验用户、任务、步骤、等待轮次和卡片，成功办理后给 Agent 一个稳定的 `receiptId`。该步骤本代的执行 Agent 通过上述同步接口提交 `step.card_handled`。用任务、步骤、`waitEventId` 和 `cardId` 定位本轮卡片。同轮多人可看同一卡，一条成功回执即办结整卡。只有实际办理成功时才上报；浏览、撤卡、离开等待均不生成回执。

以下为独立场景。假设 s1 正在 wait-1 等待，周复核可见的 card-a 和 card-b 均已生效，任务 V3/F5，close-lead 在 s1 当前执行名单中。先登记 card-a 的业务回执，card-b 仍可办理，步骤继续等待。

```json
{"kind":"STATE_CHANGE","eventId":"confirm-card-a","agentId":"close-lead","assignmentVersion":"1","expectedTaskVersion":"3","changes":[{"type":"step.card_handled","data":{"stepId":"s1","waitEventId":"wait-1","cardId":"card-a","receiptId":"receipt-J17","handledAt":"2026-11-30T01:09:00Z","resultSummary":"登记号 J17 已核实","resultData":{"decision":"matched","checks":[{"itemCode":"VAT","passed":true}]}}}]}
```

HTTP 200。与原状态批使用相同的版本和事件游标语义。

```json
{"eventId":"confirm-card-a","taskVersion":"4","assignmentVersion":"1","feedSeq":"6"}
```

必填项为 `stepId`、`waitEventId`、`cardId`、`receiptId`，四项均为业务 ID。可选 `handledBy` 为业务系统核实的实际办理人 ID，`handledAt` 为含时区的 ISO 时间，`resultSummary` 为本卡受众可读的非空摘要（至多 1000 个 Unicode 码点）。`resultData` 为可选的业务办理结果 JSON 对象，与摘要独立。省略时，查询历史只从 `displayData` 读取原问卷。传入空对象 `{}` 时，历史的 `resultData` 等于完整原问卷。显式 null、数组或标量返回 400 `INVALID_resultData`。对象内部字段、类型和文本由 Agent 与前端约定，两种模式相同。只提交允许该卡受众阅读的结果；私有表单和完整审批流水保留在业务产品。

最后一张卡办结且步骤需要继续时，可在同一批里先上报回执，再上报 `step.updated` 恢复 `RUNNING`。卡片在该轮关闭前送达、原有授权仍有效且卡未撤回时可补报迟到的办理事实，原轮结束、步骤或任务进入终态也不会重新开放卡片。ACK 丢失时原样重发整个批次，沿用原 `eventId` 与 `receiptId`。同一批只推进一次任务版本及 feedSeq。状态通知只提示该步骤刷新，办理摘要由步骤详情按用户授权返回。新回执请求找不到任务或有效步骤返回 404 `TASK_RESOURCE_NOT_FOUND`。轮次未真实进入、卡在轮次关闭后才首次送达、已撤回或其执行授权失效时返回 409 `CARD_RECEIPT_UNAVAILABLE`。

### 2.5 步骤完成后的结果链接

Agent 可在步骤首次从 RUNNING 变为 COMPLETED 的状态批中添加 `changes[].data.resultUrl`，指向本步骤的业务结果页。该字段与 `executionDetails` 独立可选。原有完成条件仍适用，包括非空白 `summary` 和本步无开放操作。主责可用 `step.updated` 或 `step.upsert`，该步骤当前受指派的执行者可用 `step.updated`。

例如在 `POST /v1/internal/tasks/{taskId}/sync` 完成一个正在复核的步骤。此例提供结果链接，省略动作明细。

```json
{"kind":"STATE_CHANGE","eventId":"complete-review","agentId":"close-lead","assignmentVersion":"1","expectedTaskVersion":"3","changes":[{"type":"step.updated","data":{"stepId":"s-review","status":"COMPLETED","summary":"凭证已复核","resultUrl":"https://finance.example.invalid/reviews/J17"}}]}
```

HTTP 200 的水位回执：

```json
{"eventId":"complete-review","taskVersion":"4","assignmentVersion":"1","feedSeq":"6"}
```

没有结果页时直接省略 `resultUrl`，见[不带链接的完成回调](workbench-task-redesign.md#tx12)。链接最多 2048 个 Unicode 码点，须使用可信的绝对 HTTPS URL。相对路径、URL 内的用户凭据、令牌或跳转参数、显式 null 等非法输入在首次完成时返回 400 `INVALID_resultUrl`。结果链接可供当前任务成员查看，产品页在打开时校验其业务权限。新事件在其他时机补录、改写或清空链接返回 409 `RESULT_URL_NOT_AT_COMPLETION`。原事件原样重发返回原 ACK。WS/SSE 只提示刷新，前端重取步骤过程来读取链接。

### 2.6 步骤进入待人工时同时发卡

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

服务端从任务取得 appId。首次进入等待时，服务端以该状态批的 eventId 作为 waitEventId；后续补卡沿用原等待轮次。卡片项只传上述业务字段，调用方无需填写操作号、帧号或另发同一张卡。人工卡 `data` 是业务 JSON 对象。随步骤发卡和通过输出帧发卡都支持自定义字段名、嵌套对象、数组和任意 JSON 字符串，包括多行 Markdown。示例中的 options 由业务产品解释。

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

### 4.1 变化通知中的刷新与执行授权

事务 13 提交后，`GET /v1/chat/tasks/{taskId}/events?afterFeedSeq=7&limit=1` 的一页如下。两个变化都要重读，但只有既有 s2 真正换了执行授权。判断依据是执行者 ID 集合或授权代数变化，不是数组顺序或显示名。不能把普通 refresh 当成授权变化，也不能从通知得到执行者名单。

```json
{"items":[{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"8","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"6","changes":[{"type":"step.updated","objectId":"s2","refresh":true,"executorsChanged":true},{"type":"task.updated","objectId":"task_0123456789abcdef0123456789abcdef","refresh":true}]}}}],"nextAfterFeedSeq":"8","hasMore":false}
```

事务 03 同时给新步骤上报标题和执行方，通知保留标题等公开 data 并标 refresh:true，但不标 executorsChanged。事务 10 的 status 与 statusDescription 混合上报：data 只含 status，仍须 refresh。类似地，task.updated 同时改变 title 和 participants 时，data 保留 title，顶层 refresh:true；成员名单只从授权快照读取。

### 同步到已绑定的会话

不需要另调聊天接口、补发 SSE 或传入聊天消息 ID。步骤的 `humanConfirmations` 和
`OUTPUT_FRAMES` 中的 `HUMAN` 卡共用同一条投递链路。发卡时已绑定、属于可见成员的私聊分别收到一条回答；
没有绑定会话时只在工作台展示。提前发卡必须等到对应 `waitEventId` 的等待生效，不会把 SaaS 卡当作待办。

同任务、同步骤、同轮等待内，修改卡面请保留 `cardId`，用新的事件号或下一批帧号报送完整卡面。
办理成功仍用 `step.card_handled`，不要另发同内容的新卡。更新、办理、撤回和结束等待都刷新原回答；
新一轮等待复用同一个卡号时是另一条回答。同步 ACK 表示工作台已提交，不代表用户已看到消息。

**会话使用步骤接口的完整单卡对象。** 以下用 `scene` 表示 `parts[].payload.diyCardScene`。
服务端在待办和历史卡片中填入 `scene.taskId`、`scene.stepId`、`scene.taskTitle`、`scene.taskStatus`、`scene.responsibleAgent.name`，不附带任务耗时。待办对应 `humanConfirmations.pending[]` 的一项，保留 `cardId`、`waitEventId`、`appId`、业务 `cardType`、可选标题和地址、发卡时间、状态及办理权限。
例如 Agent 发的 `data` 为 `{"ref":"J17","options":["通过","退回"]}`，会话在 `scene.data` 收到该对象。Agent 不要另包一层 `diyCardScene`。
外层 `payload.cardUrl` 由 EX 统一配置；卡片上报的地址通过校验后保留在 `scene.cardUrl`，不能替代会话渲染入口。
表单由卡片前端向业务产品提交，办理成功后由 Agent 回报，例如：

```json
{"kind":"STATE_CHANGE","eventId":"handled-review-17","agentId":"close-lead","assignmentVersion":"1","expectedTaskVersion":"4","changes":[{"type":"step.card_handled","data":{"stepId":"s1","waitEventId":"wait-review-1","cardId":"review-17","receiptId":"receipt-J17","resultSummary":"复核通过","resultData":{"approved":true}}}]}
```

办结后，原回答的 `scene` 等于工作台 `humanConfirmations.history.items[]` 的对应单项。原始表单在 `scene.displayData`，`scene.resultData` 为 `{"ref":"J17","options":["通过","退回"],"approved":true}`。
Agent 可只传变化字段。只要提供 `resultData`，会话历史、实时通知和步骤历史的已办结果就按同一规则生成：
以该轮该卡最后一次保存的 `data` 为基础，同名对象递归合并，数组整体替换，其他同名值以回执为准，保留显式 null。
传 `{}` 保留原卡；省略 `resultData` 时，已办对象仍返回 `displayData`，不生成 `resultData`。有回传时包含 `handledBy`、`handledAt` 和 `resultSummary`。
已撤回、未确认关闭的历史卡同样保留授权后的 `displayData`。外层继续返回 `workbenchStatus`、`canHandle` 及可选的 `resultSummary`。仅待处理卡可办理，不根据表单内的按钮或业务状态判断。

## 月结写入：每一批的原请求和回执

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



## 从真实聊天接收控制

事务 16、17 是另一份 CHAT 来源任务。绑定真实原会话、投递 START Run 均不改主线的 V8/F10、s1 S7。个人追问、产品回执、退订或停止聊天也不构成任务状态迁移。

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

### 3.2 受理和生效是两笔交易

以下是上面两个 Runs **互不执行的备选**所对应的 Agent 报告，不是主线的事务 16。终止分支假设在事务 07 后，主责 close-lead 受理了已确认的 TERMINATE，按当前 V3 和指派 1 上报业务结果：

```json
{"kind":"STATE_CHANGE","eventId":"terminate-branch","agentId":"close-lead","assignmentVersion":"1","expectedTaskVersion":"3","changes":[{"type":"task.updated","data":{"status":"TERMINATED"}}]}
```

```json
{"eventId":"terminate-branch","taskVersion":"4","assignmentVersion":"1","feedSeq":"6"}
```

删除分支假设事务 15 后整单已完成，主责 recon-agent 收到已确认的 DELETE。requestId 引用责任人的同一受权操作，不是新事件的 eventId，也不能替代凭据；单独提交该变化。确认或状态校验不通过时不写入。

```json
{"kind":"STATE_CHANGE","eventId":"delete-branch","agentId":"recon-agent","assignmentVersion":"2","expectedTaskVersion":"8","changes":[{"type":"task.deleted","data":{"requestId":"ctl-delete-01"}}]}
```

```json
{"eventId":"delete-branch","taskVersion":"9","assignmentVersion":"2","feedSeq":"11"}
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



下游只接受服务端构造的业务上下文，不能依赖自然语言或用户 metadata 授权。START 的目标投递报文：

```json
{
  "skillId": "skill-close-001",
  "sessionId": "domain_session_month_close_51",
  "messageId": "msg_user_00000000000000000000000000000052",
  "query": "请启动月结复核。",
  "workbenchAction": {
    "action": "START",
    "requestId": "ctl-chat-01",
    "taskId": "task_0123456789abcdef0123456789abcdee",
    "actorUserId": "u-lin",
    "expectedTaskVersion": "1",
    "assignmentVersion": "1"
  }
}
```

CHAT 建单成功后回原 Run 展示的输入与公开输出：

```json
{
  "type": "task.reference",
  "taskId": "task_0123456789abcdef0123456789abcdee",
  "referenceToken": "<原Run短期展示凭据>"
}
```

```json
{
  "source": "domain-agent",
  "sourceType": "task.reference",
  "cardType": "task.reference",
  "taskId": "task_0123456789abcdef0123456789abcdee"
}
```

## 8. 失败时怎样恢复、怎样证明没多写

以下反例是同一案例在指定位置的分支，不是 V8 之后追加的操作。错误统一返回 code、可公开定位信息和必要的期望水位，不回显凭据、整份请求或私聊正文。语法/枚举错误为 400，用户入口无可信身份 401，业务权限或 CHAT 凭据校验失败 403，未获准查看任务 404；未通过权限前不透露版本。

| 触发位置 | 服务端结果 | 调用方下一步 |
|---|---|---|
| 01 建单响应丢失；15 整单完成后，同租户请求仍用 finance 和 close-1130 原样重发 | 按 (demo, finance, close-1130) 定位原任务并读版本 1；指纹一致返回 200 和 01 的原回执（PENDING、V1/F1），不返回当前 COMPLETED、V8/F10 | 保存原 taskId；另一建单方在同应用下复用该号但改标题，同样是 409 CREATE_KEY_CONFLICT，不创建第二份任务 |
| B 接任后有权更新整单，却把 A 已用的 plan-1 用于新状态批 | 同一 taskId 下该 eventId 已占用；新指纹不同，返回 409。交接不重置事件号 | 新的业务变化生成新号；原批重试保持原号原内容，不把 409 当作成功 |
| 状态批或输出批使用不存在的 taskId | 404 TASK_RESOURCE_NOT_FOUND | 使用建单回执中的 taskId |
| 04 首批响应丢失，原 body 再 POST | 200，原 lastAcceptedFrameNo=2、lastOutputSeq=1，即使后续批已推进也不变 | 从确认水位继续。不是再发一次思考卡；回放超期不会抹掉原指纹 |
| 04 之后先发 6 的尾批，或以首帧 1 换内容 | 409 FRAME_GAP，期望 3；同键异内容 409 BATCH_CONFLICT | 补真正缺失的原批；同键不同内容查生产端，不能改号伪装重试 |
| 03 已提交，仍按 expectedTaskVersion=1 上报新状态 | 409 STALE_TASK_VERSION，当前 2 | 读快照、确认业务意图仍有效，再以新 eventId、新版本提交 |
| 12 后 A 用旧 assignmentVersion=1 添加输出 | 409 STALE_ASSIGNMENT，不向已换人的操作追加 | B 从最新快照继续，业务重试换新 operationId；A 即便获知代数 2 也不自动获 s2 权限 |
| 12 后立即上报整单完成，s2 仍 RUNNING | 409 TASK_NOT_SETTLED；示例如下 | B 先收口待办步骤，再显式结束整单。相反，仅到 14 时合法状态就是 RUNNING、2/2 |
| 撤销周的成员资格 | 合法成员变更批写主表版本、删除 member 行、记事件/审计；其后周的读、订阅、控制均拒绝 | 停止两个 topic/SSE，清除视图；不依赖收到最后一条推送才撤权 |
| 已应用 F1，但 F2 所在批的回放已过期 | HTTP 410 或流内 TASK_REFRESH_REQUIRED，对应范围有缺口 | 取 include=taskProcess 的一致详情及水位；步骤缺口只重取该步过程，旧正文仍在 |
| WS 发布失败/进程在 commit 后中断 | 数据已提交，同键 HTTP 能取原 ACK；不会为了补通知再改业务状态 | 订阅端用游标重放；事务本身失败则整个批回滚，无事件、无成功回执 |
| 人工卡片过期或非可见用户点开 | 不提供卡片数据；产品办理接口仍独立复核授权/幂等 | 重新取步骤详情；不能通过 Run 或换 SSE 取得他人的表单权限 |

同步时找不到路径中的 taskId，返回 HTTP 404。

```json
{"code":"TASK_RESOURCE_NOT_FOUND"}
```

上述重复、冲突和被拒请求均**不写业务表、不推进水位、不推任务事件**。撤权本身是一次正常状态写，不能与“撤权后被拒的读取”混为一谈。示例：在 12 后尝试提早完成：


```json
{"kind":"STATE_CHANGE","agentId":"recon-agent","eventId":"too-early","assignmentVersion":"2","expectedTaskVersion":"5","changes":[{"type":"task.updated","data":{"status":"COMPLETED"}}]}
```

```json
{"code":"TASK_NOT_SETTLED","taskId":"task_0123456789abcdef0123456789abcdef","taskVersion":"5","blockedStepIds":["s2"],"blockedOperationIds":[]}
```
**验收清单**：

1. 用 67 项映射核对来源、必填和展示。建单只提供 appId、appName 表示所属应用，不提供分类字段也能完成建单、查询和同步；验证同名不同 ID 不合并、应用筛选不放宽成员权限。另区分“没有步骤”和“零进度”、业务 Agent ID 和技能 ID。
2. 按事务 00–15 重算行与三个水位：最后 V8/F10，s1 输出 7、s2 输出 0。关掉所有连接重复此试验，最终持久化结果相同。另测只有任务级过程、移组、移除、暂停恢复、跳过及终止封存。
3. 对同一组允许展示的原始帧分别走 Runs 与任务模式；比较类型、顺序、正文、Parts，含跨批标签、心跳、工具/卡片、同一步不同操作和进程重启恢复。Agent 只在最后一次性 POST 时不能承诺实时首帧效果。
   卡片另对照实时 WS、降级 SSE 和清缓存后的过程查询：卡与状态两种到达顺序、第二次等待、同 ID 更新/撤回、跨操作及跨页、短期回放过期，都不能重复显示或复活旧入口。以周复核和无卡片权限的另一成员分别核对 Parts、重放和办理权限；独立卡片输出批只改步骤输出水位，携带 humanConfirmations 的状态批同时写入步骤待办和该步卡片 Part。
4. 测两实例重复建单、并发步骤输出、过期版本/指派、状态与尾帧/终止竞争、事务回滚；检查原键回执稳定、写入互斥范围、无重复分配 feedSeq。实测大正文写放大、合并 feed 回放索引与慢客户端队列。
   服务间联调须验证：同租户同应用的不同建单方并发提交同号同内容只建一单，同号异内容返回 409；不同应用可以独立使用同号。多个 Agent 对同任务同号上报不得重复推进，不同任务可用相同事件号。使用与开发占位值不同的 SDK 租户验证 CHAT 首次建单和重试。对独立建单验证首次使用的应用可直接传 tenantId 建单；有字典时按登记字段校验，无字典时验证联调模式能保存并回读非空扩展。对旧请求验证无登记、多版本同归属、多个归属三种情况。状态及输出应能按 taskId 命中原任务，请求头不得改写归属。浏览器自报头不能改变登录租户；使用真实账号验证负责人、协作人及非成员的可见范围。
5. 控制命令与私聊按真实归属投递；原会话关联失败不创建半个任务，原 Run 没收到展示帧不重复建单。成员撤权、换 Agent、SSE 重连均不扩大权限。普通聊天、Run Stop/Resume 沿用原语义。
6. 联调前与产品确定机机状态字典、业务卡数据边界和 SaaS 可信地址、回执字段、确认凭据寿命、限流/配额及留存期限。本文及 Swagger 给出目标示例；不据此启用入口、部署 DDL 或认定压测通过。
