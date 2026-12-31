# 领域 Agent 工作台对接指南

本指南面向负责建单和回报任务进展的领域 Agent 开发者。第 2 节示例 A 创建任务，第 4 节沿用建单回执，依次演示分组、步骤、人工确认和整单完成。首次联调人工确认时，重点看第 4 节的 J、J2、K：发卡、更新同一张卡、记录办理结果并恢复步骤。

适用分支为 `202611/fin_ex_web_v1`。下列接口均使用相对路径。接到错误回执时，可直接查第 6 节：6.1 建单，6.2 指派和版本，6.3 任务与步骤，6.4 人工确认，6.5 输出帧，6.6 重试。

## 1　接口与联调约定

| 接口 | 用途 | 调用方需要保存的值 |
| --- | --- | --- |
| `POST /v1/internal/tasks` | 创建任务。此时可以还没有分组、步骤或关联会话。 | `taskId`、`taskVersion`、`assignmentVersion`、`feedSeq`。 |
| `POST /v1/internal/tasks/{taskId}/sync` | `STATE_CHANGE` 更新任务、分组、步骤、人工待办及办理结果；`OUTPUT_FRAMES` 追加任务或步骤的执行输出。 | 状态批保存业务版本与任务事件游标；输出批保存输入帧号和展示输出序号。 |

**接入与身份。** 平台开启工作台后，产品和 Agent 通过企业网关调用以上相对路径，请求头使用 `Content-Type: application/json`。企业网关负责调用方鉴权。工作台用请求中的业务 `agentId` 和任务记录校验谁能改计划、报进度、发卡或登记回执。若需限制某调用服务只能代表指定应用，这一对应关系由网关控制。两个接口均无需 `X-Tenant-Id`。

**租户归属。** 独立建单传企业 SDK 用户上下文使用的实际 `tenantId`。CHAT 建单使用来源聊天会话的租户。同步只把建单回执中的 `taskId` 填入路径，服务从原任务获取归属；同步请求体不接受 `taskId` 或 `tenantId`。

**标识与数值。** 平台生成 `taskId`。主责 Agent 给任务内的分组和步骤指定稳定的 `groupId`、`stepId`，后续更新沿用原 ID。机器标识为 1–128 个 ASCII 字母、数字、下划线、点或短横线；SDK 租户值另按第 2 节规则。版本、游标、帧号用十进制**字符串**，如 `"1"`。排序 `sortOrder` 用非负 JSON 整数，如 `1`。

本文联调使用租户 `demo`、应用 `finance`、任务主责 `close-lead`、步骤执行方 `recon-agent` 和责任人 `u-lin`。人员、Agent、技能的命名对象采用 `{"id":"…","name":"…"}`，显示名非空白，最多 256 个字符。命名对象数组最多 128 项，同一数组内 ID 唯一。联调时保存实际返回的 `taskId`，取代后文的路径占位符。

## 2　创建任务

### 请求字段

`POST /v1/internal/tasks` 的独立渠道需要下列 12 个字段，通常另传 `tenantId`；CHAT 渠道另传来源 `sessionId`，下表中的 `owner` 和 `creator` 可分别省略。

| 必填字段 | 类型 | 用途与约束 |
| --- | --- | --- |
| `requestId` | string | 一笔业务建单的稳定请求号。重发使用原值。 |
| `channel` | string | `AGENT` 为 Agent 自主发起，`EXTERNAL` 为外部产品发起，`SCHEDULED` 为定时触发，`CHAT` 为已有聊天 Run 发起。 |
| `locale` | string | `zh` 或 `en`。 |
| `appId`、`appName` | string | 所属应用的稳定标识与显示名。显示名非空白，最多 256 个字符。 |
| `title` | string | 任务名称，非空白，最多 300 个字符。 |
| `owner` | object | 任务责任用户，填写其 `id`、`name`；CHAT 可省略。 |
| `creator` | object | 填 `type`、`id`、`name`；CHAT 可省略。产品创建时 `type="PRODUCT"` 且 `id=appId`；用户创建时 `type="USER"`。 |
| `responsibleAgent` | object | 唯一任务主责 Agent，填写工作台业务 Agent 的 `id`、`name`。 |
| `executingAgents` | array | 任务级当前执行方。无人执行时填 `[]`。某一步的执行资格单独由该步骤的 `executingAgents` 授予。 |
| `status` | string | 建单固定 `PENDING`。实际启动后用状态批上报 `RUNNING`。 |
| `agentExecutionStatus` | string | 产品定义的执行状态，如 `IDLE`、`BUSY`。非空白，最多 128 个字符。 |

| 条件或可选字段 | 类型 | 用途与约束 |
| --- | --- | --- |
| `tenantId` | string | 独立建单直接传 SDK 使用的原始值。必须是有效 Unicode 字符串，非空白，最多 128 个码点，不能含 NUL。CHAT 可以省略；传入时须与来源会话的租户完全一致，否则返回 `403 TASK_ACCESS_DENIED`。 |
| `sessionId` | string | CHAT 建单时填写本轮 Agent 请求顶层的 `chatSessionId`。平台按该会话确定租户，同时把新任务绑定到该会话。其他渠道省略此字段。 |
| `taskCreationContext` | string | 兼容已有 CHAT 调用。仅在缺少 `sessionId` 时使用原 Run 的有效签名凭据，最多 4096 个字符。其他渠道省略此字段。 |
| `description`、`progressSummary` | string 或 null | 分别为任务说明、用户可见的进展摘要，各最多 1000 个字符。 |
| `businessCode`、`statusDescription` | string 或 null | 外部业务编码最多 128 个字符；业务状态说明最多 8192 个字符。 |
| `tags` | array | 最多 128 个非空白标签，同一标签保留首次出现的位置。 |
| `participants`、`collaboratingAgents`、`recommendedSkills` | array | 分别列出参与用户、协作 Agent 和推荐技能。任务责任人已在 `owner` 中指定。 |
| `plannedStart`、`plannedEnd` | string 或 null | 北京时间，格式 `YYYY-MM-DDTHH:mm`，例如 `2026-12-02T09:00`。起止可独立省略，同时提供时开始不得晚于截止。 |
| `taskContext` | object 或 null | 产品自定义业务上下文。 |
| `extensions` | object | 可省略或传 `{}`。最多 64 个键。有字典时按该租户及应用的字典校验。支持 TEXT、NUMBER、BOOLEAN、TIME；某个已登记键取 null 时不生成该键的查询值。 |

普通任务显式传 `tenantId`，并省略 `extensions` 或传 `{}`，即可在没有预置应用字典或租户映射的情况下建单。旧的独立建单方若省略 `tenantId`，服务按 `appId` 查既有字典登记。同一租户的多个字典版本视作一个归属；查不到归属返回 `400 INVALID_TENANT_ID`，有多个不同归属返回 `409 APP_TENANT_AMBIGUOUS`。两种情况均可改传实际租户。

建单时若已有字典，任务绑定该租户和应用当时最新的已发布版本。已绑定的任务继续使用原版本。字典中无该字段时，两种模式均返回 `400 INVALID_UNREGISTERED_FIELD`。

建单和 `task.updated` 写入非空 `extensions` 时，若任务未绑定字典且该租户和应用没有字典，严格模式返回 `400 INVALID_SCHEMA_REQUIRED`。联调模式原样保存扩展对象，任务详情可读，但不能按这些字段筛选或排序。后续发布字典后，下次成功写入非空扩展时绑定最新版本并建立索引。

### 建单回执与重试

首次创建返回 HTTP 201。业务幂等键为 `(tenantId, appId, requestId)`。以相同键、相同业务内容重发时返回 HTTP 200 和原始建单回执，即使任务已推进也仍返回建单时的版本。显式传租户与兼容方式省略租户，只要解析为同一租户且其余内容相同，就命中同一请求。相同键对应不同内容返回 `409 CREATE_KEY_CONFLICT`。CHAT 重试沿用首次建单的来源字段。升级前仅凭 `taskCreationContext` 发起的请求，重试时仍使用有效凭据并保持原业务请求体。改用 `sessionId` 会改变请求指纹，同一建单键将返回 `409 CREATE_KEY_CONFLICT`。

| 回执字段 | 用途 |
| --- | --- |
| `taskId`、`status` | 平台任务 ID 和初始状态 `PENDING`。 |
| `taskVersion` | 初始 `"1"`。下一次状态批用作 `expectedTaskVersion`。 |
| `assignmentVersion` | 初始 `"1"`。每次状态或输出回调都传当前指派代数，主责实际交接后使用新值。 |
| `feedSeq` | 初始 `"1"`。任务事件流的游标，供读取与续订使用。 |
| `referenceToken` | CHAT 建单按需返回。平台已配置签名密钥，且建单时来源会话正在执行的 Run 在返回回执时仍活跃，才为该 Run 签发短期展示凭据。 |

### A　领域 Agent 最小建单

本例提交独立渠道的 12 个必填字段和 `tenantId`，省略扩展字段。任务建成后，再按需要创建分组和步骤。

请求　`POST /v1/internal/tasks`

```json
{
  "requestId": "create-dec-close-01",
  "tenantId": "demo",
  "channel": "AGENT",
  "locale": "zh",
  "appId": "finance",
  "appName": "财经工作台",
  "title": "十二月月结差异复核",
  "owner": {"id": "u-lin", "name": "林会计"},
  "creator": {"type": "PRODUCT", "id": "finance", "name": "财经工作台"},
  "responsibleAgent": {"id": "close-lead", "name": "月结主责"},
  "executingAgents": [],
  "status": "PENDING",
  "agentExecutionStatus": "IDLE"
}
```

回执　`HTTP 201`

```json
{
  "taskId": "task_0123456789abcdef0123456789abcdef",
  "status": "PENDING",
  "taskVersion": "1",
  "assignmentVersion": "1",
  "feedSeq": "1"
}
```

## 3　更新进展的请求与回执

### STATE_CHANGE 共用字段

`POST /v1/internal/tasks/{taskId}/sync` 每次只接收一种批次。更新业务状态传 `STATE_CHANGE`；追加执行过程传 `OUTPUT_FRAMES`。

| 字段 | 类型 | 用途与约束 |
| --- | --- | --- |
| `kind` | string | 状态批固定 `STATE_CHANGE`。 |
| `agentId` | string | 实际上报的业务 Agent。本例由主责 `close-lead` 管理计划，指派后的 `recon-agent` 上报该步骤的执行进度。 |
| `eventId` | string | 此任务中全局唯一的业务事件号。所有 Agent 共用命名空间，同一事实重试时复用原号和原请求体。 |
| `assignmentVersion` | string | 当前整单指派代数，正整数字符串。 |
| `expectedTaskVersion` | string | 默认必填，取写入前的整单业务版本。并行步骤共享此版本；联调例外见下节。 |
| `changes` | array | 1–128 项，每项仅包含 `type` 和 `data`。按数组顺序在一个事务内应用，任一项失败整批回滚。 |

成功返回 HTTP 200，响应含原 `eventId`、提交后的 `taskVersion`、`assignmentVersion` 和 `feedSeq`。一批状态变化只推进一次整单业务版本和一次任务事件游标。任务级过程输出也可能推进游标，因此并发校验始终使用 `taskVersion`。已接受批次按原内容重发可取回原 ACK；同一事件号改内容则冲突。

### 联调环境跳过流程前置条件

工作台服务端配置为 `financeex.workbench.relaxed-workflow-validation`，默认值为 `false`（严格模式）。联调部署的所有实例设置 `FINANCEEX_WORKBENCH_RELAXED_WORKFLOW_VALIDATION=true` 并重启后生效。开关适用于建单时的扩展字段校验、`STATE_CHANGE` 回调以及步骤 `OUTPUT_FRAMES` 中人工卡接收人的校验，沿用原接口和回执格式，正文无需添加开关字段。第 4 节的完整联调流程可在默认模式执行。

- **普通进度。** 整批仅含 `task.updated`、`step.updated`、`step.upsert`、`group.upsert` 时，可省略 `expectedTaskVersion`，也可传不高于当前版本的正整数字符串。若涉及 `owner`、`participants`、`executingAgents`、`collaboratingAgents`、`humanConfirmations`，或显式上报 `TERMINATED`，整批仍须传当前版本。交接、删除、移除和逐卡回执也须传当前版本。所有新批均须传当前 `assignmentVersion`。
- **步骤与任务完成。** 可从非终态直接上报合法目标状态，例如步骤从 `PENDING` 直接转为 `COMPLETED`，可省略 `summary`。任务可先于仍在运行的步骤完成。服务将相应范围内尚在运行的输出操作记为 `INTERRUPTED`，保留子步骤各自上报的状态。用新的 `eventId` 补报实际结果，重复原意图则使用原事件号和原请求。
- **完成后补报。** 已完成任务可通过 `task.updated` 补名称、描述、进展摘要或状态说明。同批后续项或后续批可用 `step.updated` 补已有步骤的摘要、状态说明、终态或完成结果。只有更新后状态为 `COMPLETED` 的步骤可写 `resultUrl` 和 `executionDetails`。终态不能重开。发卡仍须进入或维持真实的 `WAITING_HUMAN` 轮次。上报授权和幂等规则不变。
- **人工卡接收人。** 对 `step.updated` 的 `data.humanConfirmations` 和步骤输出帧 `HUMAN/UPSERT`，`visibleUserIds` 缺失、为 null、非数组或为空数组均按无人可见保存。混合名单只保留当前责任人和参与人的字符串 ID，不会因为某个无效值回滚整批。未授权成员仍只能收到刷新提示。需要展示时，在本轮等待内用新事件号或新输出批重新上报同一未办理卡的完整内容和正确名单。SaaS 卡、发卡 Agent 与等待轮次校验不变。

### 可更新对象与字段

| 变化类型 | 谁能上报 | `data` 如何填写 |
| --- | --- | --- |
| `task.updated` | 主责 | 至少一项。可改 `title`、`description`、`businessCode`、`tags`、`owner`、`participants`、`executingAgents`、`collaboratingAgents`、`recommendedSkills`、`taskContext`、`plannedStart`、`plannedEnd`、`extensions`、`agentExecutionStatus`、`status`、`statusDescription`、`progressSummary`。 |
| `task.assigned` | 当前主责 | 传新 `responsibleAgent` 命名对象，交接必须位于批尾。实际换人前须关闭开放操作，接任方使用回执中的新指派代数。 |
| `task.deleted` | 当前主责 | 单独提交，只传 `requestId`，引用责任人已确认且有效的删除动作。任务须已完成或终止。 |
| `group.upsert`、`group.removed` | 主责 | 新增传 `groupId`、`title`、`sortOrder`；可选 `summary`；修改传原 ID 和要调整的名称、排序或摘要；移除只传 ID，本批结束时组内须无有效步骤。 |
| `step.upsert` | 主责 | 新建传 `stepId`、`title`、`sortOrder`、`status`，可附 `groupId`、执行者和计划时间。修改已有步骤时沿用原 ID。 |
| `step.updated` | 主责或该步本代执行方 | 只更新已有步骤，必须传 `stepId`。执行方可上报状态、状态说明、摘要、完成明细、步骤结果页及人工待办。编辑计划或修改执行名单由主责负责。 |
| `step.removed` | 主责 | 只传 `stepId`。可移除无操作历史的 PENDING 步骤，或已 COMPLETED、SKIPPED、TERMINATED 的步骤。 |
| `step.card_handled` | 该步本代执行名单中的 Agent | 业务产品已完成一张人工卡的办理后，按本轮 `waitEventId` 和 `cardId` 登记逐卡回执。 |

任务或步骤补丁中，省略表示保留原值。成员、Agent 等名单整体替换；清空名单用 `[]`。任务的 `description`、`businessCode`、`statusDescription`、`progressSummary`、`taskContext` 和计划时间支持传 null 清空。`extensions` 整体替换，用 `{}` 清空。步骤的专用卡片数组按下文的轮次和卡片 ID 处理。

| 步骤字段 | 用途与约束 |
| --- | --- |
| `stepId`、`groupId` | 指定的组须存在。可在同批先建组再建步骤；用新 `groupId` 移组，传 null 解除分组。 |
| `title`、`sortOrder` | 标题非空白、最多 100 个字符。排序为 0 至 2147483647 的整数，分组同样适用。 |
| `status`、`statusDescription`、`description` | 分别为步骤业务状态、状态原因和说明。后两项各最多 8192 个字符，可用 null 清空。 |
| `summary` | 步骤摘要，最多 65536 个字符。严格模式首次完成时须已有非空白摘要，或在处理完成动作时一并提供。联调模式可省略。 |
| `executingAgents` | 该步当代获准执行的业务 Agent 名单。主责在步骤上显式指派；有效授权发生变化前，须先收口该步骤的开放操作。 |
| `plannedStart`、`plannedEnd` | 分钟级北京时间。可分开改或传 null 清空；修改后仍须满足起止顺序。 |
| `executionDetails` | 严格模式在步骤首次从 RUNNING 转为 COMPLETED 时可传；联调模式也可在完成后补写或更正。最多 128 项，按业务发生顺序；每项必有非空白 `title`（最多 100 个字符），可有非空白 `result`（最多 1000 个字符）。可省略或传 `[]`。 |
| `resultUrl` | 可选字符串。严格模式在步骤首次从 RUNNING 转为 COMPLETED 时传入，联调模式也可在完成后补写或更正。地址指向该步骤的 SaaS 结果页，最多 2048 个字符。使用含有效主机名的绝对 HTTPS 地址，避免内嵌账号、口令、令牌或重定向参数。无需展示结果页时省略整个字段。 |
| `humanConfirmations` | 只用于 `step.updated`。严格模式从 RUNNING 进入 WAITING_HUMAN 时可随状态发卡；联调模式已有非终态步骤可直接进入等待并发卡。两种模式均可在当前有效等待轮内补卡或更新未办卡。 |

**分组摘要。** 主责 Agent 可通过 `group.upsert.data.summary` 写入整组总结，非空白字符串，最多 65,536 个 Unicode 码点。新建可选，更新省略则保留，传 `null` 清空。空白、非字符串或超限返回 400 `INVALID_summary`。内容对所有有权查看任务的成员可见，不替代步骤摘要。

**分组进展。** 分组没有独立状态。前端进度由未移除的组内步骤计算：`progress.completed` 为 COMPLETED 的步数，`progress.total` 为有效步骤总数，SKIPPED 计入分母。空组省略 `progress`。

### 任务与步骤的状态迁移

下表列出严格模式允许的状态变化。联调模式允许的跳转、终态补报字段与错误码见第 6.3 节。

| 当前状态 | 可迁移到 | 条件 |
| --- | --- | --- |
| PENDING | RUNNING、TERMINATED；步骤还可 SKIPPED | 新任务固定 PENDING，新步骤可从 PENDING 或 RUNNING 建立。 |
| RUNNING | WAITING_HUMAN、PAUSED、FAILED、COMPLETED、TERMINATED | 完成步骤或整单还需满足下述收口条件。 |
| WAITING_HUMAN、PAUSED | RUNNING、FAILED、TERMINATED | 从等待或暂停恢复时先回 RUNNING，再上报完成。 |
| FAILED | RUNNING、TERMINATED；步骤还可 SKIPPED | 重试应开新的执行操作。 |
| COMPLETED、TERMINATED；步骤另有 SKIPPED | 无后续业务状态 | 已完成或终止的整单仍可按条件逻辑删除。 |

一个步骤进入待人工或暂停，其他步骤和整单可继续运行。严格模式下，首次完成某一步需有非空摘要，且该步无开放操作。整单完成时，所有未移除的步骤均须 COMPLETED 或 SKIPPED，任务内全部执行操作均已结束。主责可以在同批先完成步骤，最后上报整单 COMPLETED。整单终止也必须位于批尾。

### 人工待办与逐卡回执

**先区分问题和答案。** 发卡时用 `step.updated` 告诉工作台“现在需要谁处理什么”；业务产品核实办理成功后，用 `step.card_handled` 告诉工作台“这张卡实际办出了什么结果”。两次均调用 `POST /v1/internal/tasks/{taskId}/sync`，但不是把原卡原样发两遍。

| 字段（相对单个 `changes[]` 元素） | 谁定义、是否必填 | 前端从哪里读、如何用 |
| --- | --- | --- |
| `data` | 工作台协议对象，必填；允许的字段由变化类型决定，不是任意业务 JSON。 | 这里只是请求外层；不要把选项、答案放在与 `stepId` 同层的位置。 |
| `data.humanConfirmations[].data` | 发卡时每张卡必填的**业务对象**，允许 `{}`。`caseRef`、`prompt`、`options` 以及选项里的 `value/label` 都是示例约定，不是协议必填键。 | 获授权的用户从 `humanConfirmations.pending[].data` 取得完整对象，按 `cardType` 渲染问题和选项。历史项的 `displayData` 包含发卡时保存的完整业务对象。 |
| `data.resultData` | **仅办理回执**可选。Agent 填写已确认的结构化结果，例如选中的业务值、显示名称、逐项核对结果。可与原卡结构完全不同。 | 仅已上报该字段的 `HANDLED` 项返回 `humanConfirmations.history.items[].resultData`，供前端一起展示问卷和答案。 |
| `data.resultSummary` | 回执中的可选非空白字符串，给人读的一句结论；与 `resultData` 独立。 | 已办历史的 `resultSummary`。只传摘要、只传结果对象、两者都传或都不传，均不改变办结语义。 |

两个业务对象都可嵌套对象和数组，内部可有字符串、数字、布尔值和 null。**顶层必须是 JSON 对象。** 省略回执的 `resultData` 时，历史项只用 `displayData` 展示原问卷。显式传入 `{}` 时，历史项的 `resultData` 与 `displayData` 内容相同。回执的 `resultData` 传 null、数组或标量会拒绝整批。只放允许卡片受众看到的数据，不传凭据；渲染地址用卡片顶层的 `cardUrl`，不塞进业务对象。

在 `type="step.updated"` 的变更项中，将非空卡片数组放入 `data.humanConfirmations`。发卡 Agent 必须已在该步当前指派代数的执行名单中，主责如要发卡也需满足这一条件。数组省略表示此次不发卡；整批所有步骤的卡数总计受配置限制，默认最多 128 张。

| 卡片字段 | 必填 | 说明 |
| --- | --- | --- |
| `cardId`、`cardType` | 是 | 前者标识同一步的业务卡，后者标识产品办理类型。同一次步骤更新中 `cardId` 不可重复。 |
| `visibleUserIds` | 严格模式必填；联调可省略 | 非空接收人 ID 数组。严格模式只接受当前责任人或参与人；联调模式忽略无效项，未匹配到成员时无人可见。本例为 `["u-lin"]`。 |
| `data` | 是 | 产品定义的展示对象，可含 `caseRef`、`prompt` 和 `options`。例如选项元素可用 `{"value":"confirm","label":"确认"}`。具体选项由业务产品解释。上传卡可直接传 `description` 和 `templateFileName`。 |
| `title` | 否 | 卡片展示标题，非空白，最多 256 个字符。 |
| `cardUrl` | 否 | 人工确认项的 HTTPS 渲染地址，与 `cardId` 同层，最长 2048 个字符。省略时前端按 `cardType` 使用默认样式。 |

**业务字段由 Agent 定义。** 无论联调开关如何设置，工作台都按 JSON 对象接收 `data` 和 `resultData`，不检查内部字段名、字符串字符与长度或嵌套层数。

**Markdown 示例。** 随 `step.updated` 发卡和通过步骤 `OUTPUT_FRAMES` 发送 `HUMAN/UPSERT` 时，业务文本均可包含 Markdown 表格、换行和中文标点。例如，卡片内层可传 `{"question":"请选择：\n\n| 场景 | 方式 |\n| --- | --- |\n| VAT申报 | 人工复核 |"}`。JSON 解码后，前端从当前待办的 `humanConfirmations.pending[].data.question` 或步骤卡事件的 `details.event.payload.data.question` 取得带实际换行的原文。展示表格时，前端按 Markdown 渲染并禁用原生 HTML。

每次进入新的等待轮时，本批 `eventId` 成为本轮 `waitEventId`；卡片继承任务的 `appId`。在同一轮补卡时发新的状态批 `eventId`，可省略 `status` 或仍填 WAITING_HUMAN，卡片继续关联最初的 `waitEventId`。新卡号新增待办，同轮原卡号完整更新其**未办**卡面和受众；已办理的卡不能改写。发卡、步骤状态和可见卡片输出一起提交，同一事件原样重试不会产生第二张卡。

| `step.card_handled.data` 字段 | 必填 | 说明 |
| --- | --- | --- |
| `stepId`、`waitEventId`、`cardId` | 是 | 使用实际步骤、本轮最初进入等待的事件号和被办理卡号。本轮补卡事件号仅标识该次变更。 |
| `receiptId` | 是 | 产品实际办理成功后提供的稳定回执号，在同一任务内唯一。 |
| `handledBy`、`handledAt` | 否 | 经产品核实的办理人 ID、含时区的 ISO 时间。缺少实际信息时省略。 |
| `resultSummary` | 否 | 允许向此卡受众展示的非空白业务摘要，最多 1000 个字符。 |
| `resultData` | 否 | 自定义 JSON 对象，字段含义由 Agent 与前端约定；可单独传或与摘要同传。允许 `{}`，不接受顶层 null、数组或标量。可按业务约定上报嵌套对象或数组，例如 `files: [{fileId, fileName}]` 表示上传记录。 |

一条回执只办结一张卡。若准备结束等待，可在同一状态批先报逐卡回执，再报 `step.updated` 转回 RUNNING。仅恢复步骤状态不会产生任何一张卡的办理回执。选项的 `value` 由业务产品接收并记录。Agent 可在回执的 `resultSummary` 中填写“登记号一致，复核通过”，供历史卡展示。前端首次进入或断线后，查询 `GET /v1/chat/tasks/{taskId}/steps/{stepId}/process?include=humanConfirmations`，用 `humanConfirmations.pending` 展示当前可办卡，用 `humanConfirmations.history.items` 展示授权的只读历史。两处的卡片对象均在顶层返回已传入的 `cardUrl`。历史仍按 `canHandle=false` 只读展示。所有历史卡的 `displayData` 保留发卡时保存的完整业务对象。已办项有结构化回执时，前端直接用 `resultData` 展示问题、选项及答案；否则使用 `displayData`。办理成功的通知只提示刷新。办理结果由产品确认后用回执登记。

### OUTPUT_FRAMES 执行过程概览

| 字段 | 填写规则 |
| --- | --- |
| `kind`、`agentId`、`assignmentVersion` | `kind="OUTPUT_FRAMES"`。整单输出由当前主责提交；普通步骤输出可由主责或该步当代执行方提交。 |
| `scope`、`stepId` | `TASK` 表示任务级过程，此时省略 stepId；`STEP` 必须传任务下真实的 stepId。 |
| `operationId`、`firstFrameNo` | 一次操作使用一个稳定 ID。首批首帧为 `"1"`，各后续批从上次 `lastAcceptedFrameNo + 1` 起。已结束后开展新工作或业务重做要换操作 ID。 |
| `frames` | 非空数组，每项一个完整原始帧，按产生顺序发送。可传正文、进展、工具结果、卡片或结束标志。默认每批最多 128 帧、5 MiB，每操作累计输入最多 16 MiB，以部署配置为准。 |

HTTP 200 回执含 `lastAcceptedFrameNo`、`lastOutputSeq`，`scope=TASK` 另含 `lastFeedSeq`。心跳占输入帧号但可不产生展示事件。步骤输出使用该步骤自己的序号；输出操作结束后，步骤或整单的完成仍须单独用状态批上报。输出批不传 `eventId`、`expectedTaskVersion` 或 `changes`。

已有输出帧方式可继续独立发人工卡。用 `scope="STEP"`，在 `frames[]` 填 `type="workbench.step_card"`、`purpose="HUMAN"`、`action="UPSERT"`，并提供 `appId`、`waitEventId`、`cardId`、`cardType`、`data` 和接收名单 `visibleUserIds`（联调可省略），可选 `title`、`cardUrl`。使用状态批随步骤发卡时无需另发同一张输出帧。任务订阅通知步骤状态或刷新，授权受众可从 `task:{taskId}:step:{stepId}` 收到 `STEP_OUTPUT` 类型的 `runtime.card`，在事件信封的 `details.event.payload.data.options` 读取选项，并在 `details.event.payload.cardUrl` 读取可选的渲染地址，未获该卡授权的成员仅收到刷新提示。

## 4　月结复核联调示例

从示例 A 建成的任务开始。将实际返回的 `taskId` 代入 `POST /v1/internal/tasks/{taskId}/sync`，以下请求全部发送到此接口，按 B 至 M 顺序执行（含 J2）。任务归属 `demo`，主责为 `close-lead`，执行对账步骤的 Agent 为 `recon-agent`。

初始 `taskVersion`、`assignmentVersion` 和 `feedSeq` 均为 `"1"`。本例全程无其他写入或主责交接。步骤卡片分别占用步骤输出序号，状态请求的回执仍使用整单的 `feedSeq`。

### B　更新任务元数据

月结主责补充复核范围、标签和任务截止时间。此时任务处于 `PENDING`。

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "close-lead",
  "eventId": "evt-task-meta",
  "assignmentVersion": "1",
  "expectedTaskVersion": "1",
  "changes": [
    {
      "type": "task.updated",
      "data": {
        "description": "核对总账与收款流水",
        "tags": ["月结", "收款"],
        "plannedEnd": "2026-12-31T18:00",
        "progressSummary": "已收到待核对账表"
      }
    }
  ]
}
```

回执 `HTTP 200`

```json
{
  "eventId": "evt-task-meta",
  "taskVersion": "2",
  "assignmentVersion": "1",
  "feedSeq": "2"
}
```

### C　启动任务并上报业务状态

月结主责将整单推进至 `RUNNING`，并上报 Agent 当前执行状态 `BUSY`。

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "close-lead",
  "eventId": "evt-task-start",
  "assignmentVersion": "1",
  "expectedTaskVersion": "2",
  "changes": [
    {
      "type": "task.updated",
      "data": {
        "status": "RUNNING",
        "agentExecutionStatus": "BUSY",
        "statusDescription": "正在核对收款流水"
      }
    }
  ]
}
```

回执 `HTTP 200`

```json
{
  "eventId": "evt-task-start",
  "taskVersion": "3",
  "assignmentVersion": "1",
  "feedSeq": "3"
}
```

### D　新增分组

创建分组 `g-recon`，后续改名、排序和归组均沿用该 ID。

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "close-lead",
  "eventId": "evt-group-create",
  "assignmentVersion": "1",
  "expectedTaskVersion": "3",
  "changes": [
    {
      "type": "group.upsert",
      "data": {"groupId": "g-recon", "title": "账差复核", "sortOrder": 1}
    }
  ]
}
```

回执 `HTTP 200`

```json
{
  "eventId": "evt-group-create",
  "taskVersion": "4",
  "assignmentVersion": "1",
  "feedSeq": "4"
}
```

### E　修改分组元数据

继续使用 `group.upsert` 修改已有分组的名称、排序和整体摘要。只更新摘要时，`data` 只需传 `groupId` 和 `summary`。

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "close-lead",
  "eventId": "evt-group-edit",
  "assignmentVersion": "1",
  "expectedTaskVersion": "4",
  "changes": [
    {
      "type": "group.upsert",
      "data": {"groupId": "g-recon", "title": "收款差异复核", "sortOrder": 2, "summary": "已收集差异凭证，等待逐笔复核。"}
    }
  ]
}
```

回执 `HTTP 200`

```json
{
  "eventId": "evt-group-edit",
  "taskVersion": "5",
  "assignmentVersion": "1",
  "feedSeq": "5"
}
```

### F　提交分组状态，验证字段校验

本例用于验证错误处理。分组可提交标题、排序和摘要，但没有独立状态。服务拒绝含 `status` 的修改，下一笔 G 仍使用任务版本 `"5"`。

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "close-lead",
  "eventId": "evt-group-status",
  "assignmentVersion": "1",
  "expectedTaskVersion": "5",
  "changes": [
    {"type": "group.upsert", "data": {"groupId": "g-recon", "status": "RUNNING"}}
  ]
}
```

回执 `HTTP 400`

```json
{
  "code": "INVALID_status"
}
```

### G　在分组下新增步骤并指派执行方

月结主责创建步骤 `s-check`，归入 `g-recon`，并将 `recon-agent` 登记为该步骤的执行方。

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "close-lead",
  "eventId": "evt-step-create",
  "assignmentVersion": "1",
  "expectedTaskVersion": "5",
  "changes": [
    {
      "type": "step.upsert",
      "data": {
        "stepId": "s-check",
        "groupId": "g-recon",
        "title": "匹配收款流水",
        "sortOrder": 1,
        "status": "PENDING",
        "executingAgents": [{"id": "recon-agent", "name": "对账助手"}]
      }
    }
  ]
}
```

回执 `HTTP 200`

```json
{
  "eventId": "evt-step-create",
  "taskVersion": "6",
  "assignmentVersion": "1",
  "feedSeq": "6"
}
```

### H　更新步骤元数据

月结主责通过原步骤 ID 调整标题、说明和截止时间。

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "close-lead",
  "eventId": "evt-step-meta",
  "assignmentVersion": "1",
  "expectedTaskVersion": "6",
  "changes": [
    {
      "type": "step.upsert",
      "data": {
        "stepId": "s-check",
        "title": "匹配银行收款流水",
        "description": "按交易流水号匹配",
        "plannedEnd": "2026-12-31T16:30"
      }
    }
  ]
}
```

回执 `HTTP 200`

```json
{
  "eventId": "evt-step-meta",
  "taskVersion": "7",
  "assignmentVersion": "1",
  "feedSeq": "7"
}
```

### I　执行方上报步骤开始

对账助手将已指派的步骤从 `PENDING` 更新为 `RUNNING`。

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "recon-agent",
  "eventId": "evt-step-start",
  "assignmentVersion": "1",
  "expectedTaskVersion": "7",
  "changes": [
    {
      "type": "step.updated",
      "data": {
        "stepId": "s-check",
        "status": "RUNNING",
        "statusDescription": "已开始自动匹配"
      }
    }
  ]
}
```

回执 `HTTP 200`

```json
{
  "eventId": "evt-step-start",
  "taskVersion": "8",
  "assignmentVersion": "1",
  "feedSeq": "8"
}
```

### J　步骤进入待人工处理，同时发送确认卡

对账助手发现一笔在途款，请任务责任人林会计核实登记号。一个请求同时将步骤置为 `WAITING_HUMAN` 并发出一张带两个选项的卡。步骤详情中，`u-lin` 能在 `humanConfirmations.pending` 的这张卡下读取 `data.options`。整单仍处于 `RUNNING`。

**调用前提。** J、J2、K 均由步骤当前执行方 `recon-agent` 向同一个 `POST /v1/internal/tasks/{taskId}/sync` 发送 `Content-Type: application/json`。本例开始时步骤为 RUNNING、任务版本为 `"8"`、指派代数为 `"1"`。版本均为字符串；即使在联调模式，发卡和逐卡回执也要传当前任务版本。路径用建单返回的真实 taskId。

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "recon-agent",
  "eventId": "evt-step-wait",
  "assignmentVersion": "1",
  "expectedTaskVersion": "8",
  "changes": [
    {
      "type": "step.updated",
      "data": {
        "stepId": "s-check",
        "status": "WAITING_HUMAN",
        "statusDescription": "请确认在途款登记号",
        "humanConfirmations": [
          {
            "cardId": "transit-review-J17",
            "cardType": "transitReview",
            "title": "核实在途款登记号",
            "visibleUserIds": ["u-lin"],
            "data": {
              "caseRef": "J17",
              "prompt": "请核实在途款登记号",
              "options": [
                {"value": "matched", "label": "登记号一致"},
                {"value": "needs_review", "label": "需要复核"}
              ]
            }
          }
        ]
      }
    }
  ]
}
```

回执 `HTTP 200`

```json
{
  "eventId": "evt-step-wait",
  "taskVersion": "9",
  "assignmentVersion": "1",
  "feedSeq": "9"
}
```

### J2　同轮更新待办卡的选项

同一轮等待中，产品将第二个选项细化为“退回补充凭证”。保留原 `cardId`，用新的 `eventId` 和完整卡片内容更新。这次请求省略步骤状态。步骤详情仍只有一张待办，后续办理引用首次进入等待的 `evt-step-wait`。原样重发这次请求返回同一回执。示例渲染地址使用保留的示例域名，联调时替换为实际 HTTPS 地址；无自定义渲染器时省略整个 `cardUrl`。

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "recon-agent",
  "eventId": "evt-step-review-options",
  "assignmentVersion": "1",
  "expectedTaskVersion": "9",
  "changes": [
    {
      "type": "step.updated",
      "data": {
        "stepId": "s-check",
        "humanConfirmations": [
          {
            "cardId": "transit-review-J17",
            "cardUrl": "https://finance.example.invalid/cards/transit-review",
            "cardType": "transitReview",
            "title": "核实在途款登记号",
            "visibleUserIds": ["u-lin"],
            "data": {
              "caseRef": "J17",
              "prompt": "请核实在途款登记号",
              "options": [
                {"value": "matched", "label": "登记号一致"},
                {"value": "need_voucher", "label": "退回补充凭证"}
              ]
            }
          }
        ]
      }
    }
  ]
}
```

回执 `HTTP 200`

```json
{
  "eventId": "evt-step-review-options",
  "taskVersion": "10",
  "assignmentVersion": "1",
  "feedSeq": "10"
}
```

### K　登记卡片已办理并恢复步骤

**办理前对账。** J2 提交成功后，林会计用自己的登录态调用 `GET /v1/chat/tasks/{taskId}/steps/s-check/process?include=humanConfirmations`。以下仅列响应的 `humanConfirmations` 对象，时间为示例。注意第二个选项已更新，等待轮仍是 J 的事件号。

```json
{
  "pending": [{
    "taskId": "task_0123456789abcdef0123456789abcdef", "stepId": "s-check",
    "taskTitle": "十二月月结差异复核", "taskStatus": "RUNNING", "responsibleAgent": {"name": "月结主责"},
    "cardId": "transit-review-J17", "waitEventId": "evt-step-wait",
    "appId": "finance", "cardType": "transitReview", "title": "核实在途款登记号",
    "cardUrl": "https://finance.example.invalid/cards/transit-review",
    "createdAt": "2026-12-31T07:20:00Z", "status": "PENDING", "canHandle": true,
    "data": {
      "caseRef": "J17", "prompt": "请核实在途款登记号",
      "options": [
        {"value": "matched", "label": "登记号一致"},
        {"value": "need_voucher", "label": "退回补充凭证"}
      ]
    }
  }],
  "history": {"items": [], "nextCursor": null}
}
```

林会计在业务产品中核实登记号。产品确认办理成功后，对账助手先登记该卡的业务回执，再在同一批恢复步骤。此例只有一张待办。刷新步骤详情后，该卡从待办移入 `humanConfirmations.history.items`，状态为 `HANDLED`，`canHandle` 为 `false`。

本例用户选择 `matched`。选项先由产品办理接口保存，不是前端向工作台提交 `ANSWER`。Agent 用**新的** `eventId` 上报，引用**原** `waitEventId` 和 `cardId`，并带上产品生成的稳定 `receiptId`。示例中的 `selectedValue/selectedLabel` 表示实选项，`checks[].itemCode/passed` 表示业务核对项及其布尔结果，均可按产品约定替换。若跳过 J2 且没有并发更新，下面的 `expectedTaskVersion` 应为 J 回执中的 `"9"`，不是 `"10"`。

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "recon-agent",
  "eventId": "evt-step-resume",
  "assignmentVersion": "1",
  "expectedTaskVersion": "10",
  "changes": [
    {
      "type": "step.card_handled",
      "data": {
        "stepId": "s-check",
        "waitEventId": "evt-step-wait",
        "cardId": "transit-review-J17",
        "receiptId": "receipt-J17-confirmed",
        "handledBy": "u-lin",
        "handledAt": "2026-12-31T07:30:00Z",
        "resultSummary": "在途款登记号 J17 已核实",
        "resultData": {
          "selectedValue": "matched", "selectedLabel": "登记号一致",
          "checks": [{"itemCode": "VAT", "passed": true}]
        }
      }
    },
    {
      "type": "step.updated",
      "data": {
        "stepId": "s-check",
        "status": "RUNNING",
        "statusDescription": "已取得登记号 J17，继续核对"
      }
    }
  ]
}
```

回执 `HTTP 200`

```json
{
  "eventId": "evt-step-resume",
  "taskVersion": "11",
  "assignmentVersion": "1",
  "feedSeq": "11"
}
```

**办理后对账。** 再用林会计的登录态调用同一 GET，以下仍仅列 `humanConfirmations`。通知只提示刷新；办理结果从授权查询读取，不从 WS/SSE 的状态通知读取。

```json
{
  "pending": [],
  "history": {
    "items": [{
      "taskId": "task_0123456789abcdef0123456789abcdef", "stepId": "s-check",
      "taskTitle": "十二月月结差异复核", "taskStatus": "RUNNING", "responsibleAgent": {"name": "月结主责"},
      "cardId": "transit-review-J17", "waitEventId": "evt-step-wait",
      "appId": "finance", "cardType": "transitReview", "title": "核实在途款登记号",
      "cardUrl": "https://finance.example.invalid/cards/transit-review",
      "createdAt": "2026-12-31T07:20:00Z", "status": "HANDLED", "canHandle": false,
      "displayData": {
        "caseRef": "J17", "prompt": "请核实在途款登记号",
        "options": [
          {"value": "matched", "label": "登记号一致"},
          {"value": "need_voucher", "label": "退回补充凭证"}
        ]
      },
      "handledBy": "u-lin", "handledAt": "2026-12-31T07:30:00Z",
      "resultSummary": "在途款登记号 J17 已核实",
      "resultData": {
        "caseRef": "J17", "prompt": "请核实在途款登记号",
        "options": [
          {"value": "matched", "label": "登记号一致"},
          {"value": "need_voucher", "label": "退回补充凭证"}
        ],
        "selectedValue": "matched", "selectedLabel": "登记号一致",
        "checks": [{"itemCode": "VAT", "passed": true}]
      }
    }],
    "nextCursor": null
  }
}
```

- **只读问卷优先取 `resultData`。** 工作台以同一等待轮次、同一卡号最后一次保存的完整卡面为基础，保留 `prompt`、`options` 和自定义字段，再合入本卡回执中的答案。`displayData` 单独保留完整原卡。 同名对象逐层合并；同名数组由回执整组替换，其余同名字段取回执值，包括显式 null。
- **多卡时逐张办结。** 若步骤仍有其他卡等待办理，K 的请求只保留 `step.card_handled`，不要发送第二项 `step.updated`。只报步骤恢复或完成也不能替代办理回执。撤回、等待关闭但未确认办理、旧回执未传结果时，均不返回 `resultData`。
- **回执丢失与更正不同。** HTTP 超时应原样重发 K 的整个状态批，沿用原事件号、版本和回执号。同事件号改结果为 `409 EVENT_CONFLICT`；新事件再次办理已办卡或复用已用的回执号，在通过版本等前置校验后为 `409 CARD_RECEIPT_CONFLICT`。不能用重试覆盖历史。

### L　完成步骤，提交执行结果和可选的 SaaS 结果页

对账助手将步骤从 `RUNNING` 更新为 `COMPLETED`，同时提交非空 `summary` 和按业务动作顺序排列的 `executionDetails`。此时整单仍为 `RUNNING`。本例还通过 `changes[].data.resultUrl` 提供该步骤的 SaaS 结果页。**联调时将 `<SAAS_STEP_RESULT_URL>` 替换为实际的 HTTPS 地址；若没有结果页，直接删除这一行。**

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "recon-agent",
  "eventId": "evt-step-done",
  "assignmentVersion": "1",
  "expectedTaskVersion": "11",
  "changes": [
    {
      "type": "step.updated",
      "data": {
        "stepId": "s-check",
        "status": "COMPLETED",
        "summary": "银行流水已匹配，登记号 J17，差额已核实。",
        "resultUrl": "<SAAS_STEP_RESULT_URL>",
        "executionDetails": [
          {"title": "匹配收款流水", "result": "银行流水与总账记录已匹配"},
          {"title": "核对登记信息", "result": "在途款登记号 J17 已核实"}
        ]
      }
    }
  ]
}
```

回执 `HTTP 200`

```json
{
  "eventId": "evt-step-done",
  "taskVersion": "12",
  "assignmentVersion": "1",
  "feedSeq": "12"
}
```

**前端如何读取。** 完成回执用于更新版本。前端查询 `GET /v1/chat/tasks/{taskId}/steps/{stepId}/process`，在响应顶层读取 `resultUrl`。同一次查询加上 `?include=humanConfirmations` 还可读取人工待办与历史。下面只摘录与结果页相关的响应字段。

```json
{
  "stepId": "s-check",
  "status": "COMPLETED",
  "resultUrl": "<SAAS_STEP_RESULT_URL>"
}
```

前端用该值显示独立的“查看步骤结果”卡片，与人工待办、执行摘要和历史记录并列。完成时省略 `resultUrl`，步骤详情就省略此字段，前端也不展示结果卡。

### M　主责上报整单完成

此时唯一有效步骤已完成，所有输出操作均已结束。月结主责显式将整单状态更新为 `COMPLETED`。

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "close-lead",
  "eventId": "evt-task-done",
  "assignmentVersion": "1",
  "expectedTaskVersion": "12",
  "changes": [
    {
      "type": "task.updated",
      "data": {
        "status": "COMPLETED",
        "agentExecutionStatus": "IDLE",
        "progressSummary": "1 项复核已完成，登记号 J17。"
      }
    }
  ]
}
```

回执 `HTTP 200`

```json
{
  "eventId": "evt-task-done",
  "taskVersion": "13",
  "assignmentVersion": "1",
  "feedSeq": "13"
}
```

M 完成后的整单任务版本和任务流序号均为 `"13"`。步骤 `s-check` 的 `lastOutputSeq` 为 `"2"`，对应 J 的首次发卡和 J2 的卡片更新。

## 5　其他常用场景

以下四个示例相互独立。每次同步均使用该测试任务实际返回的 `taskId`，每个示例均写明自己的起始版本和水位。

### 5.1　从已有对话创建任务

用户 `u-lin` 在已有对话中请求创建任务。Agent 将聊天请求的 `chatSessionId` 原样填入建单的 `sessionId`，不要使用领域侧续接会话 ID。以下示例省略 owner 和 creator，服务端从来源会话取得租户及用户，两者的显示名均为用户 ID。只提交其中一个时复用经校验的显示名。旧签名凭据建单也支持省略；重试须保持首次请求的字段。

**请求**　`POST /v1/internal/tasks`

```json
{
  "requestId": "create-dec-chat-01",
  "channel": "CHAT",
  "locale": "zh",
  "appId": "finance",
  "appName": "财经工作台",
  "title": "十二月月结差异复核",
  "responsibleAgent": {"id": "close-lead", "name": "月结主责"},
  "executingAgents": [],
  "status": "PENDING",
  "agentExecutionStatus": "IDLE",
  "sessionId": "session_00000000000000000000000000000051"
}
```

**首次回执**　`HTTP 201`

```json
{
  "taskId": "task_0123456789abcdef0123456789abcdee",
  "status": "PENDING",
  "taskVersion": "1",
  "assignmentVersion": "1",
  "feedSeq": "1",
  "referenceToken": "<本次回执返回的原 Run 展示凭据>"
}
```

建单和来源会话绑定在同一事务提交。若回执含 `referenceToken`，Agent 可在对应 Run 的响应流中返回下列任务引用帧。省略该展示凭据时，任务和会话绑定仍已创建。

```json
{
  "type": "task.reference",
  "taskId": "task_0123456789abcdef0123456789abcdee",
  "referenceToken": "<本次回执返回的原 Run 展示凭据>"
}
```

### 5.2　步骤移组并移除原空组

起点为任务 `RUNNING`，`taskVersion="6"`、`assignmentVersion="1"`、`feedSeq="6"`。主责是 `close-lead`，原分组 `g-recon` 仅有一个有效步骤 `s-check`，目标分组 `g-review` 尚未创建。主责在同一批中先建组，再移动原步骤，最后移除空组。

**请求**　`POST /v1/internal/tasks/{taskId}/sync`

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "close-lead",
  "eventId": "evt-step-move",
  "assignmentVersion": "1",
  "expectedTaskVersion": "6",
  "changes": [
    {"type": "group.upsert", "data": {"groupId": "g-review", "title": "补充核查", "sortOrder": 3}},
    {"type": "step.upsert", "data": {"stepId": "s-check", "groupId": "g-review", "sortOrder": 1}},
    {"type": "group.removed", "data": {"groupId": "g-recon"}}
  ]
}
```

**回执**　`HTTP 200`

```json
{"eventId":"evt-step-move","taskVersion":"7","assignmentVersion":"1","feedSeq":"7"}
```

移组后仍以 `s-check` 查询原步骤及其执行历史。本次三项变更合计推进一个任务版本和一个任务流水号。如果原分组仍有其他有效步骤，整批返回 `409 GROUP_NOT_EMPTY`。

### 5.3　用 OUTPUT_FRAMES 上报正文和尾帧

起点为任务和步骤 `s-check` 均处于 `RUNNING`，`taskVersion="10"`、`assignmentVersion="1"`、`feedSeq="10"`。步骤此前没有可展示输出，`lastOutputSeq="0"`，`recon-agent` 是该步当前执行者，`op-match-01` 是新的操作号。

**请求**　`POST /v1/internal/tasks/{taskId}/sync`

```json
{
  "kind": "OUTPUT_FRAMES",
  "agentId": "recon-agent",
  "assignmentVersion": "1",
  "scope": "STEP",
  "stepId": "s-check",
  "operationId": "op-match-01",
  "firstFrameNo": "1",
  "frames": [
    {"content": "已核对登记号 J17。"},
    {"endFlag": true}
  ]
}
```

**回执**　`HTTP 200`

```json
{"lastAcceptedFrameNo":"2","lastOutputSeq":"2"}
```

两帧分别产生正文和操作结束事件。步骤输出水位变为 `"2"`，任务版本和任务流水位仍为 `"10"`。尾帧关闭 `op-match-01`，步骤仍为 `RUNNING`。要登记步骤业务完成，由有权的 Agent 另发状态批，将该步改为 `COMPLETED`。严格模式还要求非空白摘要、本步无开放操作。

对于尚未结束、需要分批上报的操作，各批沿用同一 `operationId`、作用域、步骤、执行方及指派版本。下一批的 `firstFrameNo` 是上一批 `lastAcceptedFrameNo` 加一。心跳也占输入帧号，展示水位只计可展示事件。任务级输出使用 `scope="TASK"` 并省略 `stepId`，成功回执另含 `lastFeedSeq`。

### 5.4　严格模式下整单提前完成时读取阻塞项

起点为另一份测试任务，任务 ID 为 `task_0123456789abcdef0123456789abcdef`。整单和唯一有效步骤 `s-check` 均为 `RUNNING`，`taskVersion="10"`、`assignmentVersion="1"`、`feedSeq="10"`，当前没有开放操作。主责直接申请整单完成。

**请求**　`POST /v1/internal/tasks/{taskId}/sync`

```json
{
  "kind": "STATE_CHANGE",
  "agentId": "close-lead",
  "eventId": "evt-task-early",
  "assignmentVersion": "1",
  "expectedTaskVersion": "10",
  "changes": [{"type": "task.updated", "data": {"status": "COMPLETED"}}]
}
```

**回执**　`HTTP 409`

```json
{
  "code": "TASK_NOT_SETTLED",
  "taskId": "task_0123456789abcdef0123456789abcdef",
  "taskVersion": "10",
  "blockedStepIds": ["s-check"],
  "blockedOperationIds": []
}
```

本次拒绝后仍为版本 `"10"`、任务流水位 `"10"`。按 `blockedStepIds` 核实步骤，按 `blockedOperationIds` 核实开放操作。待所有有效步骤均已完成或跳过、所有操作均已封口，再以最新任务版本申请整单完成。若开启联调开关，同一初始条件下这条请求会返回 HTTP 200，任务变为 COMPLETED，步骤仍为 RUNNING。

## 6　校验点、错误回执与重试

先确定出错的是建单、状态批还是输出批，再按响应中的 `code` 找到触发条件。下文的“联调模式”指服务端已开启第 3 节的全局开关。表内状态码指工作台响应，网关拒绝的请求需在网关定位。收到 200 但前端没有人工待办时，查第 6.4 节的接收人和等待轮次。

### 6.1　请求入口与建单

两个接口均使用 `Content-Type: application/json`。媒体类型不匹配可在进入业务处理前收到 HTTP 415。除扩展字段的无字典情形外，下列校验在默认模式和联调模式均生效。字段名和错误码区分大小写，例如 `INVALID_agentId` 与 `INVALID_TENANT_ID`。

| 校验点 | 触发条件与处理 |
| --- | --- |
| 请求体 | 按部署配置限制单次请求大小，默认 5 MiB，超过返回 `413 BATCH_TOO_LARGE`。JSON 语法错误、重复键或根对象后有额外内容返回 `400 INVALID_JSON`；根值为数组或标量返回 `400 INVALID_OBJECT_REQUIRED`。 |
| 字段与标识 | 建单或状态批多传字段返回 `400 INVALID_<字段名>`。机器 ID 限 1–128 个 ASCII 字母、数字、下划线、短横线或点。命名对象的 `name` 须非空白且最多 256 个码点。命名对象多传属性、缺少 ID/名称，分别按实际字段报错；名单超过 128 项或同一名单 ID 重复，按名单字段报错。 |
| 渠道、语言与初态 | 按第 2 节提交必填字段。渠道、语言或业务执行状态格式错误分别返回 `400 INVALID_channel`、`INVALID_locale`、`INVALID_agentExecutionStatus`。业务状态拼写错误返回 `400 INVALID_status`；合法枚举用于建单时仅接受 `PENDING`，例如直接传 `RUNNING` 返回 `400 INVALID_INITIAL_STATUS`。 |
| 创建者与租户 | `creator.type` 限 `PRODUCT` 或 `USER`，其他值返回 `400 INVALID_creator`。`PRODUCT` 的 `creator.id` 须等于 `appId`，误填租户 ID 会返回 `403 TASK_ACCESS_DENIED`。独立渠道显式传 SDK 的 `tenantId`；值无效或省略后按应用查不到租户返回 `400 INVALID_TENANT_ID`，查到多个不同租户返回 `409 APP_TENANT_AMBIGUOUS`。 |
| CHAT 建单参数 | 仅 CHAT 接收 `sessionId` 和兼容字段 `taskCreationContext`。同时提交时以 `sessionId` 为准。两者均未提交或会话 ID 格式有误返回 `400 INVALID_sessionId`。仅提交旧凭据时仍校验签名、有效期、应用、用户和 Agent/Skill 绑定。 |
| CHAT 来源会话 | 显式提供 owner 或 creator 时，其 ID 必须匹配会话用户；Creator 类型只能是 USER。会话不存在、已删除或不属于所填用户时返回 `404 TASK_RESOURCE_NOT_FOUND`。显式租户与会话租户不符返回 `403 TASK_ACCESS_DENIED`。另一建单请求重复绑定同一会话返回 `409 SESSION_ALREADY_LINKED`。 |
| 扩展字段 | `extensions` 可省略或填 `{}`。传入时须为对象，最多 64 个键，类型或数量超限可返回 `400 INVALID_extensions`。严格模式下非空扩展缺少对应字典返回 `400 INVALID_SCHEMA_REQUIRED`。有字典时两种模式均校验字段和类型，键未登记返回 `400 INVALID_UNREGISTERED_FIELD`。已登记键可传 null。TEXT 须为至多 300 个码点的字符串，NUMBER 为 JSON 数值，BOOLEAN 为 JSON 布尔值，TIME 为可解析的时间点（如 `2026-12-07T01:20:00Z`）。字典的类型定义本身不受支持时返回 `400 INVALID_extensionType`；字段值类型不符分别返回 `400 INVALID_extensionText`、`INVALID_extensionNumber`、`INVALID_extensionBoolean`、`INVALID_extensionTime`。 |
| 计划时间与幂等 | `plannedStart`、`plannedEnd` 可独立省略或传 null。格式或日期错误返回 `400 INVALID_PLAN_TIME`；合并已有值后开始晚于结束返回 `400 INVALID_PLAN_INTERVAL`。同一租户、应用、`requestId` 的内容须一致，重试返回原建单回执和 HTTP 200；键已接受又改变内容，返回 `409 CREATE_KEY_CONFLICT`。 |

### 6.2　状态更新的上报权限、版本与事件号

一个状态批按数组顺序在同一事务内应用。任一条校验失败，整批回滚。服务只返回先遇到的错误码。下表的版本判断针对**尚未接受的新事件**。

| 校验点 | 默认模式与联调模式 |
| --- | --- |
| 批次类型与结构 | 两种模式都只接收 `STATE_CHANGE` 或 `OUTPUT_FRAMES`。未知类型返回 `400 INVALID_kind`，同传 `changes` 和 `frames` 返回 `400 INVALID_MIXED_BATCH`。状态批需 1–128 个变化项，否则 `400 INVALID_changes`。每项只接收 `type` 和对象 `data`。活动任务上的未知变化类型返回 `400 INVALID_changeType`，终态任务上的未知类型返回 `409 TERMINAL`。 |
| 业务执行状态 | 上报 Agent 自定义状态使用 `task.updated.data.agentExecutionStatus`，须是非空白且最多 128 个码点的字符串。主责可以同时传工作台生命周期枚举 `status`；只传业务执行状态时不会推进生命周期。 |
| 任务与上报身份 | 路径填建单回执里的 `taskId`，新事件的目标任务不存在或已删除返回 `404 TASK_RESOURCE_NOT_FOUND`。报文中的 `agentId` 是工作台业务 Agent ID。任务级、分组和计划管理由当前主责上报；普通步骤进度由主责或该步本代执行者上报。越权返回 `403 TASK_ACCESS_DENIED`。任务级执行或协作名单均不能代替步骤指派。 |
| 步骤执行者能改的字段 | 两种模式相同。非主责执行者的 `step.updated.data` 只接受 `stepId`、`status`、`statusDescription`、`summary`、`executionDetails`、`resultUrl`、`humanConfirmations`。夹带 `groupId`、`title` 或 `executingAgents` 等计划字段，即使值未改变，也会返回 `403 TASK_ACCESS_DENIED`。发卡或登记办理回执要求上报人是该步本代执行者，包括主责。 |
| 指派代数 | 两种模式均要求 `assignmentVersion` 等于当前代数，缺失或格式错误返回 `400 INVALID_assignmentVersion`，不匹配返回 `409 STALE_ASSIGNMENT`。版本须为可表示为 64 位有符号整数的正十进制字符串，无前导零；数值 `1` 和字符串 `"01"` 都无效。交接后取新回执中的代数，并核对该步已获当代授权。 |
| 普通进度的任务版本 | 默认须传当前 `expectedTaskVersion`，缺失返回 `400 INVALID_expectedTaskVersion`，旧值返回 `409 STALE_TASK_VERSION`。联调模式仅当整批通过下述条件时，可省略该字段或传低于当前的合法版本。两种模式均拒绝显式 null、数字或格式错误（`400 INVALID_expectedTaskVersion`），也拒绝未来版本（`409 STALE_TASK_VERSION`）。 |
| 当前版本仍必填的更新 | 放宽仅限整批均为 `task.updated`、`step.updated`、`step.upsert`、`group.upsert`；任一项出现 `owner`、`participants`、`executingAgents`、`collaboratingAgents`、`humanConfirmations`，或显式传 `status="TERMINATED"`，则整批须传当前版本。交接、删除、移除、办理回执等其他变化同样须传当前版本。省略返回 `400 INVALID_expectedTaskVersion`，版本不一致返回 `409 STALE_TASK_VERSION`。 |
| 事件重试 | 服务先查本任务 `eventId` 的成功记录，再校验新事件的版本。原上报方重发同一事件、同一完整请求，可取回原 ACK，即使任务版本或指派代数后来已推进。已成功的事件号若改写内容则返回 `409 EVENT_CONFLICT`；既非原上报人又非当前主责尝试重放会返回 `403 TASK_ACCESS_DENIED`。重试须保留原版本和变化顺序；改报新的业务事实使用新事件号。 |

例如，当前 `taskVersion="9"`，只报步骤完成的普通进度批传 `expectedTaskVersion="8"`，严格模式会返回 `409 STALE_TASK_VERSION`，联调模式可继续处理。若同批还发送人工卡，两种模式均须填 `"9"`。网络超时后重放已成功的事件时，保留原报文。

### 6.3　任务、分组和步骤

**步骤完成时遇到 `409 STEP_NOT_SETTLED`。** 严格模式首次完成已有步骤时，服务检查三件事：步骤原状态为 `RUNNING`，已保存或本次传入非空白 `summary`，该步骤的开放输出操作已全部结束。这三个条件中有一项不满足就返回该错误，响应只含 `code`。例如，已结束输出的 RUNNING 步骤此前没有摘要，本次只传 `statusDescription` 仍会失败。可在同一条 `step.updated` 中提交 `status="COMPLETED"` 和非空白 `summary`。

| 校验点 | 默认模式 | 开启联调开关 |
| --- | --- | --- |
| 新步骤与状态迁移 | `step.upsert` 新建时只接受 `PENDING` 或 `RUNNING`。其他合法枚举用作初态时返回 400 `INVALID_INITIAL_STATUS`；已有任务或步骤按第 3 节状态表迁移，非法迁移通常返回 409 `INVALID_TRANSITION`。 | 新步骤可直接使用任一合法步骤状态；非终态任务和步骤可跳到各自支持的状态。整单仍不支持 `SKIPPED`。未知状态仍返回 400 `INVALID_status`，已终结的步骤也不能重开或改为另一个终态。 |
| 步骤完成与跳过 | 首次完成须满足上文三个条件。跳过步骤只允许从 `PENDING` 或 `FAILED` 进入 `SKIPPED`。 | 非终态步骤可直接完成或跳过，可以省略摘要。进入 `COMPLETED` 或 `SKIPPED` 时，服务将该步正在运行的输出操作标记为 `INTERRUPTED`。 |
| 整单完成 | 先将任务推进到 `RUNNING`，完成所有有效步骤或将其跳过，并结束任务范围内全部开放操作。否则可能收到 409 `INVALID_TRANSITION` 或 `TASK_NOT_SETTLED`。后者的 `blockedStepIds` 包括已终止但未移除的步骤，`blockedOperationIds` 包括任务级和步骤级开放操作。 | 可先完成整单。服务中断该任务内全部开放操作，保留子步骤原状态。实际终止整单时，两种模式都会将未移除的非终态步骤置为 `TERMINATED` 并中断开放操作。 |
| 步骤结果 | `executionDetails` 和 `resultUrl` 仅在首次从 `RUNNING` 转为 `COMPLETED` 时写入；其他时点分别返回 409 `EXECUTION_DETAILS_NOT_AT_COMPLETION`、`RESULT_URL_NOT_AT_COMPLETION`。 | 只要本次更新后的步骤为 `COMPLETED`，即可首次提交、补写或更正结果；已完成步骤可省略 `status`。省略结果字段会保留各自原值。`executionDetails: []` 可清空明细，`resultUrl: null` 返回 400 `INVALID_resultUrl`。 |
| 终态批次与补报 | 把任务置为 `COMPLETED` 或 `TERMINATED` 的 `task.updated` 必须放在批尾，否则返回 400 `INVALID_TERMINAL_MUST_BE_LAST`。后续普通更新返回 409 `TERMINAL`。 | 仅 `COMPLETED` 允许同批后续项或后续批补报。整单可补 `title`、`description`、`progressSummary`、`statusDescription`，可重申 `COMPLETED`；已有步骤可用 `step.updated` 补 `summary`、`statusDescription`、完成结果，或上报合法终态。传入其他字段、增建步骤或重开整单会返回 409 `TERMINAL`。`TERMINATED` 仍须位于批尾。 |

**两种模式都执行以下校验。** 报文使用第 3 节对应变化类型的字段。补丁中省略某个字段会保留原值；显式传值时仍校验类型、长度、枚举及关联对象。

| 上报动作 | 触发条件、错误与处理 |
| --- | --- |
| 改任务字段或计划时间 | `task.updated.data` 为空返回 400 `INVALID_task.updated`。额外字段返回 400 `INVALID_<字段名>`。任务和步骤计划时间按北京时间精确到分钟；格式或日期无效返回 400 `INVALID_PLAN_TIME`。更新单个端点也会与已保存的另一端比较，开始晚于结束返回 400 `INVALID_PLAN_INTERVAL`。 |
| 建组、建步骤、移组 | 由主责执行。新组须传 `groupId`、`title`、`sortOrder`。新步骤须传 `stepId`、`title`、`sortOrder`、`status`，`groupId` 可选。缺少必填值按字段返回 400；排序须为非负 32 位整数。分组还可提交可选 `summary`，传入 `status` 返回 400 `INVALID_status`。指定的目标组须先存在且有效，或先在同批内建组；否则返回 404 `TASK_RESOURCE_NOT_FOUND`。`groupId: null` 可解除分组。 |
| 改步骤执行名单 | 由主责通过 `executingAgents` 指派。有效执行授权发生变化且该步仍有开放操作时，返回 `409 STEP_HAS_OPEN_OPERATIONS`。先结束开放操作，再提交新名单。普通执行方允许上报的字段见第 6.2 节。 |
| 移除计划项 | 组、步骤移除只传相应 ID。批结束时组内仍有未移除步骤，返回 409 `GROUP_NOT_EMPTY`；先移组或移除步骤。只能移除无操作历史的 `PENDING` 步骤，或已 `COMPLETED/SKIPPED/TERMINATED` 的步骤，否则返回 409 `STEP_IN_USE`。已移除项再被修改或复用返回 409 `PLAN_ITEM_REMOVED`，新项使用新 ID。 |
| 交接主责 | `task.assigned` 只接收 `responsibleAgent`，且须位于批尾，否则返回 400 `INVALID_HANDOFF_MUST_BE_LAST`。实际变更主责时，任务内仍有开放操作会返回 409 `HANDOFF_HAS_OPEN_OPERATIONS`。结束操作后交接，新主责如需由原执行者继续推进，可按回执中的新代数重新指派。 |
| 删除任务 | `task.deleted` 独立成批，否则返回 400 `INVALID_DELETE_MUST_BE_ALONE`；任务须已 `COMPLETED` 或 `TERMINATED`，否则返回 409 `TASK_NOT_SETTLED`。用当前主责身份传入责任人已确认的删除 `requestId`；确认须在最近 5 分钟内发起、仍有效，且任务版本及指派代数一致。确认缺失、过期或绑定版本已变化时返回 403 `TASK_ACCESS_DENIED`，需重新取得责任人确认。 |

### 6.4　人工确认卡、办理回执与可见性

| 校验点 | 触发条件与处理 |
| --- | --- |
| 内联发卡入口 | 通过 `step.updated.data.humanConfirmations` 发送。数组为空或放在 `step.upsert` 会返回 `400 INVALID_humanConfirmations`；单项类型错误返回 `400 INVALID_OBJECT_REQUIRED`，同一次步骤更新中卡号重复为 `400 INVALID_cardId`。内联卡由服务推导 `appId`、`waitEventId`，自行传入会返回 `400 INVALID_appId` 或 `400 INVALID_waitEventId`。 |
| 等待状态与轮次 | 随步骤发卡时，默认只接受从 `RUNNING` 进入等待，或在原 `WAITING_HUMAN` 轮次补卡。开启联调后，已有的非终态步骤可直接进入等待并发卡。两种模式均要求更新后为 `WAITING_HUMAN` 且能定位真实轮次，否则返回 `409 HUMAN_CONFIRMATIONS_NOT_IN_WAIT`。同批同一步多次进入等待再发卡，或发卡后又退出等待、变更有效执行授权，会返回 `409 HUMAN_CONFIRMATIONS_AMBIGUOUS_WAIT`。将各轮和换权拆为独立状态批。 |
| 发卡人与收卡人 | 发卡人须在该步当前指派代数的执行名单中，包括有主责身份的发卡人。内联发卡会检查更新前、后的执行授权。未经授权的发送者在两种模式下均收到 `403 TASK_ACCESS_DENIED`。默认要求 `visibleUserIds` 是非空数组，否则返回 `400 INVALID_visibleUserIds`；含非字符串或任务外用户返回 `403 TASK_ACCESS_DENIED`。联调时，内联卡和独立 HUMAN/UPSERT 帧均只保留当前责任人或参与人的字符串 ID；字段缺失、为 null、非数组、空数组或无有效成员时均保存为空受众。即使请求成功，也没有用户能看到此卡。 |
| 卡片内容与更新 | 将自定义的提示和选项放在 `data` 对象中，将 `cardUrl` 放在 `cardId` 同层。`data` 缺失或顶层类型错误返回 `400 INVALID_OBJECT_REQUIRED`。业务对象内可使用自定义字段和 Markdown。需要工作台指定渲染地址时传顶层 `cardUrl`，无效地址返回 `400 INVALID_cardUrl`。未办卡同轮更新应传完整卡面；该轮已办卡再发 UPSERT 返回 `409 HUMAN_CARD_ALREADY_HANDLED`。 |
| 办理结果与迟到回执 | 产品办理成功后，由步骤当前执行方提交 `step.card_handled`，引用原等待轮、步骤、卡号和任务内唯一的 `receiptId`。轮次不实、卡不存在或已撤回、卡首次出现于等待结束后、发卡后执行授权失效等，返回 `409 CARD_RECEIPT_UNAVAILABLE`。步骤已退出等待，甚至任务已完成或终止，仍可为当时有效且授权延续的卡补报真实结果。已办卡用新事件重办、同任务复用回执号均返回 `409 CARD_RECEIPT_CONFLICT`。回执丢失可原样重放原事件。以上规则同样适用于联调模式。 |

前端排查“回调成功但看不到待办”时，用第 3 节的步骤详情接口查询。只有当前轮最新、未撤回、未办、来源授权有效且当前用户仍有可见权限的卡会进入 `pending`，返回 `canHandle=true` 及完整 `data`。历史按页返回 `HANDLED`（已办理）、`WITHDRAWN`（已撤回）、`CLOSED_UNCONFIRMED`（已关闭且无办理回执）。三类历史均为 `canHandle=false`，`displayData` 包含发卡时保存的完整业务对象，可展示自定义的 `question` 和完整选项数组。历史同样检查卡片及最新受众。

**字段核对。** 下表用于检查单张卡及回执。必填 ID 缺失或格式无效时，错误码使用原字段名，例如 `400 INVALID_cardType`、`400 INVALID_waitEventId`、`400 INVALID_receiptId`。可选的 `title`、`handledAt`、`handledBy`、`resultSummary` 传入了无效值时，分别返回 `400 INVALID_title`、`400 INVALID_handledAt`、`400 INVALID_handledBy`、`400 INVALID_resultSummary`。

| 位置 | 字段与填写规则 |
| --- | --- |
| `step.updated.data.humanConfirmations` | 可省略。传入时是非空数组，同一次步骤更新的卡片 ID 各不相同。同一个状态批里所有步骤的内联卡总数受服务端帧数上限约束，默认 128。 |
| 每张卡的标识与标题 | `cardId`、`cardType` 必填，均为 1 至 128 位，可用英文字母、数字、下划线、连字符和点。`title` 可省略，传入时须非空白，最多 256 个 Unicode 码点。 |
| 每张卡的渲染地址 | `cardUrl` 可省略，传入时须为可信 HTTPS 地址。该字段与 `cardId` 同层。`data.cardUrl` 仅作为产品自定义字段传递。 |
| 每张卡的受众与内容 | 严格模式下 `visibleUserIds` 必填，至少一人且均为当前责任人或参与人。联调模式只保留匹配的成员，无匹配不展示。`data` 必填，传业务展示对象。产品可在 `data.options` 中用 `value` 和 `label` 表示选项。 |
| 等待轮 | 每轮进入 `WAITING_HUMAN` 的状态批 `eventId` 即该轮 `waitEventId`。当前轮补发或更新卡片时沿用原等待轮。 |
| `step.card_handled.data` | `stepId`、`waitEventId`、`cardId`、`receiptId` 必填，均使用上述 ID 格式。产品成功办理后生成稳定的 `receiptId`，该号在任务内唯一。可选 `handledAt` 为可解析的时间点字符串，例如 `2026-12-07T01:20:00Z`，最多 64 个字符。`handledBy` 填经产品确认的办理人 ID，`resultSummary` 填非空白摘要，最多 1000 个 Unicode 码点。`resultData` 仅接受供卡片受众查看的结果对象，显式传入 null、数组或标量返回 `400 INVALID_resultData`。不得用新事件改写已办结果。省略 `handledAt` 时办理时间留空。 |

### 6.5　输出批与独立发卡

人工卡 UPSERT 的接收人和 `data` 对象按第 6.4 节处理，其余输出批规则在两种模式下相同。一次输出操作用同一个 `operationId`，每批回执中的 `lastAcceptedFrameNo + 1` 是下批起始帧号。

| 校验点 | 触发条件与处理 |
| --- | --- |
| 范围与上报人 | `scope=TASK` 时省略 `stepId`，只接受当前主责；`scope=STEP` 时填写已有步骤，由主责或该步当代执行方上报。范围或字段错误返回 `400 INVALID_scope`、`400 INVALID_stepId`，引用不存在的对象返回 `404 TASK_RESOURCE_NOT_FOUND`。已移除步骤的新批返回 `409 STEP_REMOVED`（须先通过上报权限校验）。 |
| 操作状态 | 新任务级操作可在任务 `PENDING` 或 `RUNNING` 时建立；新步骤级操作要求任务和步骤均为 `RUNNING`。已经接收过帧的开放操作可在相关任务或步骤 `PAUSED`、`WAITING_HUMAN` 时续传。操作已结束、中断或当前状态不允许输出时返回 `409 OPERATION_CLOSED`。同一操作改作用域、步骤、执行人或指派代数可返回 `409 OPERATION_MISMATCH`；过期的指派代数返回 `409 STALE_ASSIGNMENT`。 |
| 顺序、重放与尾帧 | 首批从 `"1"` 开始。首帧不连续返回 `409 FRAME_GAP`，按 `expectedFrameNo` 补原批。同一已接收批的起始帧号换内容返回 `409 BATCH_CONFLICT`。输出批顶层多传字段（如 `expectedTaskVersion`）返回 `400 INVALID_FIELD`。空帧数组返回 `400 INVALID_frames`，非对象帧返回 `400 INVALID_OBJECT_REQUIRED`，解析失败返回 `400 INVALID_OUTPUT_FRAME`，同批在结束帧后继续发送返回 `400 INVALID_FRAMES_AFTER_END`。 |
| 容量 | 默认每批最多 128 帧（`413 TOO_MANY_FRAMES`），整份输出批最多 5 MiB（`413 BATCH_TOO_LARGE`），一次操作累计输入帧最多 16 MiB（`413 OPERATION_TOO_LARGE`）。内联卡数按整份状态批累计，每次数组另外检查序列化字节数。超出单批上限可拆批；累计上限仍按同一操作计算。 |
| 兼容卡片帧 | 独立发送 `workbench.step_card` 要求步骤级作用域、当前执行授权。UPSERT 的 `appId` 必须匹配任务，否则返回 `403 TASK_ACCESS_DENIED`。HUMAN 卡须填真实进入等待的 `waitEventId`；输出批接收成功仅表示帧已写入，关联正确轮次后才有可办卡。若通过独立帧在等待中补卡，用已接收过帧的开放步骤操作；也可直接用 `step.updated` 补卡。 |
| 兼容卡片帧的更新与撤回 | `purpose` 取 `HUMAN` 或 `SAAS`，`action` 取 `UPSERT` 或 `REMOVE`；非法值返回 `400 INVALID_purpose` 或 `400 INVALID_action`。同一步的相同卡号改用途返回 `409 CARD_PURPOSE_CONFLICT`。REMOVE 仅填 `type`、`cardId`、`purpose`、`action`；多传字段为 `400 INVALID_FIELD`，卡号从未出现为 `409 CARD_NOT_FOUND`。UPSERT 传入用途之外的字段返回 `400 INVALID_CARD_FIELD`。SAAS 卡使用 `url`，地址不合法为 `400 INVALID_url`；可省略受众以向任务内可见用户展示，若显式传入，两种模式均严格校验。 |

### 6.6　回执丢失时按原幂等键重试

| 请求 | 应保留的标识 | 原请求重放结果 |
| --- | --- | --- |
| 建单 | 同一租户、`appId`、`requestId` 及原建单内容。按 `sessionId` 建单时重传同一平台会话 ID。 | 首次 `201`，成功重试 `200`，返回原任务 ID、建单版本和水位。CHAT 的展示凭据可能重新签发。 |
| 状态批，包括发卡、更新卡和逐卡回执 | 同一任务、同一 `eventId` 及原完整请求，保留原 `expectedTaskVersion`、`assignmentVersion` 和变更顺序。 | 返回原 `200` 回执。任务版本、任务流水、步骤卡片输出均只推进一次。仅想确认原办理回执是否已登记时，重放原事件即可。 |
| 输出批 | 同一任务及原 `operationId`、`firstFrameNo`、作用域、执行方、指派版本和完整帧数组。 | 返回原批回执，正文和尾帧只写入一次。未收到回执时保留原批边界，收到回执后再计算下一批首帧号。 |

收到明确的校验失败或事务冲突时，该批整体回滚。按返回的 `code` 修正前置条件或报文。如果原键已经成功提交，改写同一键的内容会冲突。
