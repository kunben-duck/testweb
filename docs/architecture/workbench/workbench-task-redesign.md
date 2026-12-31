# 智能工作台任务模式：领域、接口与存储详细设计

> **工作台目标契约，不是现网验证结果或可执行 DDL。** [原始 67 项字段表](workbench-task-fields.md)保持原样；[目录、分册与 Swagger](README.md)从同一月结账本导出。

阅读顺序：[职责与状态](#model) → [机机写入](#write) → [前端读取与控制](#read) → [实时协议](#live) → [15 表字典](#tables) → [67 项映射](#mapping) → [月结逐笔对账](#ledger) → [验收](#acceptance)。要定位“某次提交改了哪行”，直接看逐笔对账中相应事务下的**全字段行镜像**。

<a id="model"></a>
## 1. 谁负责什么

以财务产品的月结账差 1,200 元为例：主责 A 建单时已给出计划起止时间，但还没有规划步骤；先输出规划说明，再建“复核”组，把核差、备款两步并行启动。周复核展开核差的执行过程，在业务卡片中登记在途款。Agent 同步处理回执、恢复步骤，另一次操作给出凭证号。A 交接给 B，B 接手备款、提交步骤摘要，最后显式上报全单完成。整个过程无须保持聊天会话或在线连接。

| 边界 | 负责 | 不负责 |
|---|---|---|
| 领域 | WorkbenchTask 裁决归属、主责指派、状态和完成条件；WorkbenchPlan 管分组/移组/移除；WorkbenchStep 管步骤状态、执行授权和摘要；WorkbenchTaskOperation 管单次操作的输出（含卡片）、输入顺序和结束 | 不认识 Controller、Jackson 节点、Mapper、网络连接或 Spring 事务 |
| 应用 | 建单、应用变化批、追加输出、读取一致快照、绑定个人会话、授权用户控制；在短事务里调用领域对象和仓储端口，提交后唤醒订阅者 | 不自行规划、不从聊天正文推断任务变化、不用一个巨型服务转发 Mapper |
| 适配器 | HTTP 提供身份和 DTO；存储实现锁、唯一性、条件写；领域聊天帧沿用 Runs 的展示归一化/Parts 规则；WS/SSE 使用同一已提交事件读取器 | 不把 Run、临时内存或 Redis 提示当任务真相；无任务专用 Agent 命令 URL |

**应用、Agent、用户和技能不是同一种身份。** appId 标识租户内的所属应用；agentId 标识上报的业务 Agent，不是调用服务身份；owner/participants 是用户；skillId 是聊天投递目标。一个应用可以有多个建单方或 Agent。工作台记录任务归属和上报的业务主体，不记录转发前的物理调用服务；如需追查该服务，查企业转发审计日志。任务对话时解析当前主责并在出站前复核指派，缺映射明确失败，不猜技能；非 CHAT 建单不要求 Skill 映射，后续同步按任务和步骤的业务指派校验。月结案例的映射为 close-lead → skill-close-001、recon-agent → skill-recon-017。

### 1.1 状态裁决（目标设计）

表格给出**允许的目标**，未列出的迁移返回 409；同状态更新其他字段不是一次状态迁移。仅真实提交的迁移采样时间。所有步骤收口不自动改变整单；一个步骤待人工不自动暂停其他步骤。状态变化是 Agent 报告的事实，不是用户按钮的乐观写入。

| 整单原状态 | 可进入 | 条件（只允许当前责任 Agent 上报） |
|---|---|---|
| 建单 | PENDING | 初始指派为 1，无步骤也可建单；创建渠道不等于 START |
| PENDING | RUNNING、TERMINATED | 首次运行记录 started_at；允许未启动即终止 |
| RUNNING | WAITING_HUMAN、PAUSED、FAILED、COMPLETED、TERMINATED | WAIT 表示任务层需人，不要求所有并行步骤都等待；完成检查见下 |
| WAITING_HUMAN、PAUSED | RUNNING、FAILED、TERMINATED | 提交答案或点击恢复均不自动迁移；从等待/暂停恢复不重置开始时间 |
| FAILED | RUNNING、TERMINATED | 业务方明确重试才能恢复；再执行新建 operationId |
| COMPLETED、TERMINATED | 无 | 不接收新输出、规划、指派；只允许获准的逻辑删除和幂等回执 |

| 步骤原状态 | 可进入 | 条件 |
|---|---|---|
| 新增 | PENDING、RUNNING | 主责建计划，同批可指派并启动多个步骤 |
| PENDING | RUNNING、SKIPPED、TERMINATED | 跳过需显式报告；终止可由整单强制终止触发 |
| RUNNING | WAITING_HUMAN、PAUSED、FAILED、COMPLETED、TERMINATED | 主责或本次指派的该步执行 Agent；完成须无未结束操作，带独立摘要 |
| WAITING_HUMAN、PAUSED | RUNNING、FAILED、TERMINATED | 先由业务处理再同步；不因前端关闭页签而迁移 |
| FAILED | RUNNING、SKIPPED、TERMINATED | 显式重试、放弃或终止，不覆盖已有操作 |
| COMPLETED、SKIPPED、TERMINATED | 无 | 不能通过重发 upsert 复活；需要新步骤时用新 ID |

整单 COMPLETED：在同一事务的最终计划上检查所有未移除步骤均 COMPLETED/SKIPPED，且任务和步骤均无开放操作；不满足返回 409 和阻塞 ID。零步骤时仍检查任务级操作。单步上报 FAILED 或 TERMINATED 只封存该步的开放操作，不自动结束整单。整单进入 FAILED 或 TERMINATED 则封存任务级及所有步骤的开放操作为 INTERRUPTED；TERMINATED 还冻结剩余非终态步骤。保留已写内容，不补造 message.completed，不向已封存操作追加；失败重试须用新 operationId。FAILED 表示异常可恢复，不等同于终止。移除非终态步骤仅允许未执行且无历史的 PENDING，已结束步骤可以移出计划但保留历史和归属；移除分组前须在同批移走或移除有效子步骤。交接前收口或显式中断旧操作，不把旧授权带到新主责。暂停/待人工时允许已经开始的操作收尾，不新开执行操作，恢复后继续。

<a id="write"></a>
## 2. Agent / 产品写接口

产品和 Agent 通过企业网关向 `POST /v1/internal/tasks` 或 `POST /v1/internal/tasks/{taskId}/sync` 提交 JSON。网关负责调用方鉴权。接入方若要求某个服务只能代表指定应用建单，在网关按调用方身份限制允许的 `appId`。独立建单方在 JSON 顶层传 `tenantId` 指明任务归属。回调沿用已存归属，拒绝传入 `tenantId`。两个接口都无需传 `X-Tenant-Id`。

`AGENT`、`EXTERNAL` 和 `SCHEDULED` 建单在请求体传企业 SDK 使用的 `tenantId`，无需为应用登记租户映射。为兼容旧请求，省略此字段时使用应用现有字典登记的唯一租户。查不到归属返回 `400 INVALID_TENANT_ID`，找到多个不同租户返回 `409 APP_TENANT_AMBIGUOUS`。同一租户的多个字典版本只算一个归属。

`CHAT` 建单时，将本轮 ChatService 投递给 Agent 的顶层 `chatSessionId` 原样填入建单请求的 `sessionId`。Agent 请求上的 `sessionId` 用来续接领域运行时会话，可能与平台会话 ID 不同。服务从有效来源会话读取租户，若同时传入 `tenantId` 则须与会话租户一致，否则返回 `403 TASK_ACCESS_DENIED`。

同步用全局唯一的 `taskId` 锁定原任务，沿用任务保存的租户查幂等回执、应用状态变化或追加输出。新写入按业务主责、步骤执行方、指派代数及相应版本校验。

以下均为目标字段；**新协议的版本、帧号和序号游标在 JSON 使用十进制字符串**，序号从 1 开始，0 表示尚无记录；已有非工作台 Run 协议不改。requestId（含 Runs 快捷动作）、eventId、stepId、groupId、operationId、agentId、appId 等输入机读标识须匹配 `^[A-Za-z0-9_.-]{1,128}$`。名称、标题、正文、签名凭据、opaque 分页游标不套用该标识规则。

### 2.1 POST /v1/internal/tasks

产品、Agent、定时触发或对话 Agent → ChatService。[无字典普通建单示例](domain-agent-machine-api.md#ex-EXTERNAL)可直接复制。使用扩展字段的示例见[事务 01](#tx01)，对话变体见[对话建单](#chatcreate)。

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

本步骤获授权的执行方可以在进入待人工时通过 [step.updated 同时提交人工卡](#inline-human-confirmations)，也可用 `OUTPUT_FRAMES(scope=STEP)` 上报独立的 SaaS 或人工卡。以下是输出批的原始帧格式。两种方式均产生步骤级 `runtime.card` 和 CARD Part。办理成功后由步骤执行方单独提交[逐卡回执](#human-card-receipt)。正文、普通卡片和任务级输出不能生成步骤页签。

| 原始帧字段 | 约定 |
|---|---|
| type、cardId、purpose、action | 固定类型 `workbench.step_card`；cardId 在本步骤内稳定，purpose 为 SAAS 或 HUMAN 且不可更换。UPSERT 为完整描述（不是补丁），REMOVE 只携带这四个字段。 |
| appId、url / cardType、data | UPSERT 必传所属应用。SAAS 只允许该应用的可信 HTTPS 页面；HUMAN 携带业务类型和数据，可选填顶层 cardUrl 指定 HTTPS 渲染地址，由产品前端解释。ChatService 校验顶层的跳转和渲染地址。HUMAN 卡的 data 内部字段由产品定义。 |
| visibleUserIds、waitEventId | 人工卡关联本轮进入待人工的状态批 eventId，由 Agent 预先生成。严格模式必传非空成员列表；联调模式只保留数组中匹配当前责任人或参与人的 ID，缺失、非数组或无匹配按无人可见处理；SaaS 可限定接收人，省略时面向当前任务的授权成员。校验接收人范围，不能借卡片扩权。 |

正文和两类卡片同批上报的完整示例见[月结事务 05](#tx05)。撤回示例（独立备选：事务 05 后、尾批前，占用输入号 6；不接入主线）：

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

<a id="human-card-receipt"></a>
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

<a id="step-result-url"></a>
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

没有结果页时直接省略 `resultUrl`，见[不带链接的完成回调](#tx12)。链接最多 2048 个 Unicode 码点，须使用可信的绝对 HTTPS URL。相对路径、URL 内的用户凭据、令牌或跳转参数、显式 null 等非法输入在首次完成时返回 400 `INVALID_resultUrl`。结果链接可供当前任务成员查看，产品页在打开时校验其业务权限。新事件在其他时机补录、改写或清空链接返回 409 `RESULT_URL_NOT_AT_COMPLETION`。原事件原样重发返回原 ACK。WS/SSE 只提示刷新，前端重取步骤过程来读取链接。

<a id="inline-human-confirmations"></a>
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

<a id="read"></a>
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

上例没有结果链接。对于[提供结果链接的完成回调](#step-result-url)，同一 `GET /v1/chat/tasks/{taskId}/steps/{stepId}/process` 返回下面的 JSON，无须额外的查询参数。

```json
{"scope":"STEP","stepId":"s-review","status":"COMPLETED","stepVersion":"2","summary":"凭证已复核","resultUrl":"https://finance.example.invalid/reviews/J17","operations":[],"lastOutputSeq":"0","nextCursor":null}
```

`resultUrl` 和 `summary`、`executionDetails`、按需查询的 `humanConfirmations` 同属步骤顶层，跨操作分页只展示一次。有链接时显示“查看步骤结果”，缺少该字段时隐藏入口。

**如何从执行过程得到当前页签：**

1. **确定最新版。** 前端从空集合开始，取完同一快照的所有授权过程页，再应用实时增量；在本任务、本步骤内跨操作按十进制 outputSeq 数值排序、去重。同一 cardId 的 UPSERT 完整替换，REMOVE 撤下；不能因重放、分页或旧响应而复活。正文、其他卡和 message.completed 不撤卡。
2. **决定是否能办。** 有可见的有效 SaaS 卡才显示 SaaS 页签。人工页签还要求当前步骤为 WAITING_HUMAN，且卡片 waitEventId 匹配该步最近一次**实际进入**此状态的已提交事件（从任务事件的 source_event_id 和该步状态迁移取得，不以最新 taskVersion 代替）。同状态补充说明不重开等待。卡先到，只作待生效描述；状态先到，只显示“待人工”，不造空表单。步骤详情以 [humanConfirmations.pending](#human-confirmations) 中的可办理卡为准，同一轮已办卡进入只读历史。产品侧收到提交时再校验登录用户、业务权限、本轮待办有效性及幂等。办理成功后由执行 Agent 上报回执，需要推进步骤时再提交 step.updated。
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

<a id="human-confirmations"></a>
### 同时展示可办理卡和已办历史

打开步骤详情使用 `GET /v1/chat/tasks/{taskId}/steps/{stepId}/process?include=humanConfirmations`。按步骤展示 `humanConfirmations.pending` 和 `humanConfirmations.history.items`。每项都包含 `taskId`、`stepId` 和当前任务的 `taskTitle`、`taskStatus`、`responsibleAgent.name`。卡片自身的 `title`、`status` 保持原义，待办与历史均不返回 `elapsedSeconds`。两组卡片的 `cardUrl` 均为可选顶层字段，省略时按 `cardType` 默认渲染。办理资格以 `canHandle` 为准。待办卡的 `data` 和授权步骤事件的 `runtime.card` 载荷中保留原始字符串，包括换行和 Markdown 格式。所有历史项的 `displayData` 均为本轮该卡最后保存的完整发卡 `data`，含问题、选项与嵌套业务字段。已办项有结构化回执时，`resultData` 把这份问卷和办理结果合成一个对象。两个对象同名的子对象递归合并，其他同名值取回执中的值，包括显式 null；数组由回执整体替换。回执传 `{}` 得到完整原问卷。缺失结果时省略 `resultData`，前端只读渲染 `resultData ?? displayData`；办理摘要仍由 `resultSummary` 单独提供。省略 `include` 时保留原过程响应。

以下接上文同轮两张卡的例子。操作分页选取一条已结束的操作，卡片集合跨本步骤所有操作查询。即使旧操作的 Parts 中没有已办卡，仍可回看本轮已核实的登记号。

```json
{"scope":"STEP","stepId":"s1","status":"WAITING_HUMAN","stepVersion":"3","summary":null,"waitEventId":"wait-1","lastOutputSeq":"4","operations":[{"operationId":"op-a","status":"COMPLETED","content":"登记第一笔在途款","startedAt":"2026-11-30T01:04:00Z","finishedAt":"2026-11-30T01:05:00Z","parts":[]}],"nextCursor":"opaque-operation-cursor","humanConfirmations":{"pending":[{"taskId":"task_0123456789abcdef0123456789abcdef","stepId":"s1","taskTitle":"十一月月结账差复核","taskStatus":"RUNNING","responsibleAgent":{"name":"月结主责"},"cardId":"card-b","waitEventId":"wait-1","appId":"finance","cardType":"transit-review","title":"复核第二笔在途款","status":"PENDING","canHandle":true,"createdAt":"2026-11-30T01:06:00Z","data":{"caseRef":"case-18"}}],"history":{"items":[{"taskId":"task_0123456789abcdef0123456789abcdef","stepId":"s1","taskTitle":"十一月月结账差复核","taskStatus":"RUNNING","responsibleAgent":{"name":"月结主责"},"cardId":"card-a","waitEventId":"wait-1","appId":"finance","cardType":"transit-review","title":"复核第一笔在途款","status":"HANDLED","canHandle":false,"createdAt":"2026-11-30T01:04:00Z","handledAt":"2026-11-30T01:09:00Z","resultSummary":"登记号 J17 已核实","resultData":{"caseRef":"case-17","decision":"matched","checks":[{"itemCode":"VAT","passed":true}]},"displayData":{"caseRef":"case-17"}}],"nextCursor":null}}}
```

当前可办卡需同时满足当前任务可见、卡片受众可见、执行指派有效、等待轮次匹配、未办结、未撤回。前端仅对 pending 中 `canHandle=true` 的卡启用产品办理组件；业务提交时产品再校验权限与重复办理。历史按轮次和卡号区分，同轮重复更新卡面只展示一项。所有历史项只读，可展示授权的 `displayData`；办理摘要和结构化结果仅随已办项返回。`HANDLED` 有业务回执，`WITHDRAWN` 表示已撤回，`CLOSED_UNCONFIRMED` 表示该卡已无法办理且没有办理回执（包括等待结束或执行授权变更）。旧任务只能依据已有卡片和状态事件还原，不能据此推断办理人或时间。

随步骤进入待人工一起提交的卡片使用相同的读取方式。任务 topic 的 `STATE_CHANGE` 指出受影响的步骤并提示刷新，实际进入等待时会带上状态和 waitEventId。打开步骤的前端从 `task:{taskId}:step:{stepId}` 接收 `STEP_OUTPUT`，授权用户在 `runtime.card` 的 `payload.data` 中取得办理选项，在 `payload.cardUrl` 中取得可选的渲染地址。任务成员如果不在卡片受众中，只收到该步骤相同 offset 的 `refresh:true` 提示。首次打开、重连或收到刷新提示时，查询 `GET /v1/chat/tasks/{taskId}/steps/{stepId}/process?include=humanConfirmations`；当前用户可办理的卡在 `humanConfirmations.pending`，逐卡回执后在 `humanConfirmations.history.items` 只读展示。每张随状态提交的卡占一个步骤输出序号，独立于任务的 feedSeq；这些卡不新增前端执行历史中的 operation。

`cursor/limit` 只控制执行过程分页。`confirmationCursor/confirmationLimit` 只控制历史卡分页，须与 `include=humanConfirmations` 一起使用；后者默认 50，范围 1–200。将 `humanConfirmations.history.nextCursor` 原样传给下一次查询；每次均重新校验当前成员和卡片受众，失权的用户不再看到相应历史。换执行方或主责指派会关闭旧办理入口，仍有读取权限的用户可继续查看旧卡的完整只读内容。待办列表不会被历史分页截断。历史游标失效时重新读取第一页。收到步骤状态、卡片或办理回执刷新通知后重取详情；WS/SSE 不推送历史办理摘要或结构化结果。

<a id="confirm"></a>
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

<a id="control-report"></a>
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

<a id="live"></a>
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

<a id="projection"></a>
### 4.1 变化通知中的刷新与执行授权

事务 13 提交后，`GET /v1/chat/tasks/{taskId}/events?afterFeedSeq=7&limit=1` 的一页如下。两个变化都要重读，但只有既有 s2 真正换了执行授权。判断依据是执行者 ID 集合或授权代数变化，不是数组顺序或显示名。不能把普通 refresh 当成授权变化，也不能从通知得到执行者名单。

```json
{"items":[{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"8","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"6","changes":[{"type":"step.updated","objectId":"s2","refresh":true,"executorsChanged":true},{"type":"task.updated","objectId":"task_0123456789abcdef0123456789abcdef","refresh":true}]}}}],"nextAfterFeedSeq":"8","hasMore":false}
```

事务 03 同时给新步骤上报标题和执行方，通知保留标题等公开 data 并标 refresh:true，但不标 executorsChanged。事务 10 的 status 与 statusDescription 混合上报：data 只含 status，仍须 refresh。类似地，task.updated 同时改变 title 和 participants 时，data 保留 title，顶层 refresh:true；成员名单只从授权快照读取。

<a id="chat-card-answer"></a>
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

<a id="retraction"></a>
### 4.2 撤卡旁路：同一游标在实时与回读中的含义

接 §2.2 的 REMOVE 备选批：它替换事务 06 的位置，不与主线的 S5 尾帧同时发生。有权看原卡的用户收到 S5 撤卡，只移除 case-page；transit-17 的状态仍由本轮等待决定。撤卡不重发旧 URL、标题或表单内容。

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","offset":"5","details":{"event":{"kind":"STEP_OUTPUT","operationId":"op-check","outputSeq":"5","type":"runtime.card","payload":{"source":"domain-agent","sourceType":"workbench.step_card","cardId":"case-page","purpose":"SAAS","action":"REMOVE","outputSeq":"5"}}}}
```

刷新时同一个 CARD Part 的公开 payload 如下。撤回标记继承原受众，不是给新用户的内容授权；未获准的用户只能收到相同 offset 的无内容刷新。按步骤游标取最新描述，不按相邻 Part 或最新操作猜测。

```json
{"source":"domain-agent","sourceType":"workbench.step_card","cardId":"case-page","purpose":"SAAS","action":"REMOVE","outputSeq":"5"}
```

<a id="tables"></a>
## 5. 物理模型（15 表）

先按读写问题找表：**现在到哪一步**读 task/group/step；**谁能看**读 task.owner 和 member；**这步当时输出了什么**读 operation/op_part；**断线漏看了什么**读 event/output_frame；**谁要求做什么**读 audit。业务当前态不靠重播正文重建。表名全用 `fin_ex_wb_task` 前缀、`_t` 结尾且不超过 30 字符。普通聊天会话、消息、Parts 和 Run 事件仍归聊天域。新版无需旧设计的独立 output_stream、interaction、command 表：作用域水位放主表/步骤行；产品办理卡片由业务方持有；用户控制沿用 Run，不建第二套命令生命周期。

**事务与查表顺序**：建单在同一事务登记主表、成员、扩展投影、创建事件、审计，以及可选来源会话。状态批锁任务，再按稳定 stepId 锁涉及步骤，最后锁操作；以事务最终态校验交接、终止和完成。任务级输出与状态按任务行串行分配 feedSeq；步骤输出先取得与任务终止/交接互斥、可与其他步骤并行的任务共享锁，再锁本步和操作，不更新主表。并发新 operationId、幂等键冲突用唯一键复核原内容；不得先发 WS 再提交。打开来源/私聊涉及既有会话时统一聊天 Session → 任务锁顺序，若取锁前选了任务须在锁内复核。快照/过程和对应水位同一次一致读，网络发送、Agent 调用和 SSE/WS 等待不占用事务。

**列约定**：下表逐列给类型、SQL 可空性和默认行为。“必供”表示无数据库默认值，应用必须写；“NULL”表示可空默认 NULL；列中列出的常量是目标默认值。两审计时刻由服务端采样显式传入。长度按字符计，不截断业务值。结构化字段按接口校验后写入，不用 JSON 路径代替关键归属、版本或索引。外键描述的是所需的完整性边界，跨已有聊天表不加级联删除。具体 openGauss 锁兼容、索引和留存容量需在实现前验证。


### 5.1 fin_ex_wb_task_t · 任务

当前任务快照，共 **39 列**。建单写入，业务批修改，只有任务级输出会因展示游标更新此行。终态及权限写入同事务核对。主表保留建单唯一键，不重复保存建单指纹或原回执。

**键与读取索引**：PK task_id；UQ (tenant_id,app_id,create_request_id)；索引 (tenant_id,owner_id,status,creation_date,task_id)、(tenant_id,app_id,creation_date,task_id)。后者用于按应用筛选并分页，不替代 owner/member 权限条件。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 服务端建单生成的全局 ID |
| `tenant_id` | NVARCHAR2(128) | 否 | 必供 | 独立建单使用请求中的 tenantId，旧请求可使用应用的唯一登记归属；CHAT 取自来源会话，建单后固定 |
| `owner_id` | NVARCHAR2(128) | 否 | 必供 | 唯一责任用户；建单/授权变更 |
| `owner_name` | NVARCHAR2(256) | 否 | 必供 | 责任人展示名，与 ID 同批更新 |
| `creator_type` | NVARCHAR2(32) | 否 | 必供 | 原始创建者 USER/PRODUCT，建单固定 |
| `creator_id` | NVARCHAR2(128) | 否 | 必供 | 核实的原始创建者 ID |
| `creator_name` | NVARCHAR2(256) | 否 | 必供 | 建单时的创建者展示名 |
| `create_request_id` | NVARCHAR2(128) | 否 | 必供 | 入参 requestId；在同一租户和应用内唯一，重发保持不变 |
| `channel` | NVARCHAR2(32) | 否 | 必供 | 建单渠道，非会话端侧 channel |
| `locale` | NVARCHAR2(32) | 否 | 必供 | 产品声明的语言 |
| `app_id` | NVARCHAR2(128) | 否 | 必供 | 建单时校验并保存的应用 ID；是本任务唯一的应用归属，也是列表精确筛选键 |
| `app_name` | NVARCHAR2(256) | 否 | 必供 | 建单传入的应用展示名，模块和来源产品共用，不用名称识别应用 |
| `business_code` | NVARCHAR2(128) | 是 | NULL | 产品可读业务编号，不作任务主键 |
| `title` | NVARCHAR2(300) | 否 | 必供 | 任务名称，建单/修改 |
| `description` | NVARCHAR2(1000) | 是 | NULL | 任务详情说明 |
| `status` | NVARCHAR2(32) | 否 | 必供 | 业务状态，仅已接受状态变化更新 |
| `status_description` | TEXT | 是 | NULL | 状态补充说明；链接按展示策略校验 |
| `progress_summary` | NVARCHAR2(1000) | 是 | NULL | Agent 进展简述，不代替步骤计数 |
| `responsible_agent_id` | NVARCHAR2(128) | 否 | 必供 | 业务主责 ID，仅交接更新 |
| `responsible_agent_name` | NVARCHAR2(256) | 否 | 必供 | 对应展示名，与 ID 同步 |
| `agent_execution_status` | NVARCHAR2(128) | 否 | 必供 | 产品机机状态，非公开业务状态 |
| `tags_json` | TEXT（结构化 JSON） | 否 | [] | 归一化标签，按名称去重 |
| `executing_agents_json` | TEXT（结构化 JSON） | 否 | 必供 | 产品必传当前执行方列表，可空数组 |
| `collaborators_json` | TEXT（结构化 JSON） | 否 | [] | 协作 Agent 列表 |
| `skills_json` | TEXT（结构化 JSON） | 否 | [] | 推荐技能集合，不作路由凭证 |
| `context_json` | TEXT（结构化 JSON） | 是 | NULL | 产品补充上下文，非公开私聊 |
| `extensions_json` | TEXT（结构化 JSON） | 否 | {} | 原始扩展值，和查询投影同事务 |
| `schema_version` | NVARCHAR2(128) | 是 | NULL | 建单时绑定最新字典版本；无字典的普通任务留空，首次写入非空扩展时绑定 |
| `plan_start_at` | TIMESTAMPTZ | 是 | NULL | 按北京时间解释的任务计划开始时刻 |
| `plan_end_at` | TIMESTAMPTZ | 是 | NULL | 按北京时间解释的任务计划截止时刻，用于计算剩余时间 |
| `started_at` | TIMESTAMPTZ | 是 | NULL | 首次进入 RUNNING 的服务端提交采样，不随恢复重置 |
| `finished_at` | TIMESTAMPTZ | 是 | NULL | 完成/终止收口时间；只有完成时对外叫完成时间 |
| `deleted_at` | TIMESTAMPTZ | 是 | NULL | 获授权逻辑删除时刻，不物理级联 |
| `task_version` | BIGINT | 否 | 1 | 首次建单 1，每批业务事实加 1 |
| `assignment_version` | BIGINT | 否 | 1 | 主责指派代数，仅交接递增 |
| `last_feed_seq` | BIGINT | 否 | 0 | 统一任务 topic 水位，建单事务即分配 1 |
| `last_task_output_seq` | BIGINT | 否 | 0 | 不归步骤的归一化输出数量 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [01](#tx01) 首次写入）：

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

### 5.2 fin_ex_wb_task_member_t · 参与关系

建单或成员变更时维护；移除即撤权，不为责任人重复插参与行。

**键与读取索引**：PK (task_id,user_id)；FK task_id → 主表；索引 (tenant_id,user_id,task_id)。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `tenant_id` | NVARCHAR2(128) | 否 | 必供 | 复制主表 tenant，受同一约束 |
| `user_id` | NVARCHAR2(128) | 否 | 必供 | 获准参与用户 ID |
| `display_name` | NVARCHAR2(256) | 否 | 必供 | 成员登记时展示名 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [01](#tx01) 首次写入）：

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

### 5.3 fin_ex_wb_task_group_t · 分组

规划批首次插入，可修改排序、标题或分组摘要，移除时留时间戳；读计划排除移出行。

**键与读取索引**：PK (task_id,group_id)；FK task_id → 主表；索引 (task_id,sort_order,group_id)，同序号以 ID 排序。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `group_id` | NVARCHAR2(128) | 否 | 必供 | Agent 提供的任务内稳定分组键 |
| `title` | NVARCHAR2(100) | 否 | 必供 | 组标题 |
| `sort_order` | INTEGER | 否 | 必供 | 展示顺序 |
| `removed_at` | TIMESTAMPTZ | 是 | NULL | 移除提交时间 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |
| `summary` | TEXT | 是 | NULL | 主责 Agent 通过 group.upsert 上报的分组整体摘要，详情返回 groups[].summary |

**一行完整数据**（事务 [03](#tx03) 首次写入）：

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

### 5.4 fin_ex_wb_task_step_t · 步骤

步骤快照，共 **22 列**。计划创建、指派、状态或摘要同步时改业务字段；本步输出仅更新输出水位和审计时间，不在步骤行保存页签或卡片。

**键与读取索引**：PK (task_id,step_id)；FK task_id → 主表，(task_id,group_id) → 同任务组（可空）；索引 (task_id,group_id,sort_order,step_id)、(task_id,status)。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `step_id` | NVARCHAR2(128) | 否 | 必供 | Agent 提供的稳定步骤 ID |
| `group_id` | NVARCHAR2(128) | 是 | NULL | 计划中的所属组；空表示未分组 |
| `title` | NVARCHAR2(100) | 否 | 必供 | 步骤标题 |
| `description` | TEXT | 是 | NULL | 产品步骤说明 |
| `sort_order` | INTEGER | 否 | 必供 | 在组内的展示序号；相同按 step_id |
| `status` | NVARCHAR2(32) | 否 | 必供 | 步骤状态，不从输出完成自动推断 |
| `status_description` | TEXT | 是 | NULL | 步骤状态说明 |
| `summary` | TEXT | 是 | NULL | Agent 单独提交的最终/阶段摘要 |
| `executing_agents_json` | TEXT（结构化 JSON） | 否 | [] | 该步获准执行的业务 Agent |
| `executor_assignment_version` | BIGINT | 否 | 必供 | 授权时的任务指派代数；交接后需重新授权 |
| `plan_start_at` | TIMESTAMPTZ | 是 | NULL | 按北京时间解释的本步骤计划开始时刻 |
| `plan_end_at` | TIMESTAMPTZ | 是 | NULL | 按北京时间解释的本步骤计划截止时刻 |
| `started_at` | TIMESTAMPTZ | 是 | NULL | 本步首次启动时刻 |
| `finished_at` | TIMESTAMPTZ | 是 | NULL | 步骤达到 COMPLETED/SKIPPED/TERMINATED 的收口时间 |
| `removed_at` | TIMESTAMPTZ | 是 | NULL | 移出计划时间，历史仍可授权回顾 |
| `step_version` | BIGINT | 否 | 1 | 本步每个有效业务批最多加 1，输出不加 |
| `last_output_seq` | BIGINT | 否 | 0 | 该步所有操作共用的展示序号 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |
| `execution_details_json` | TEXT（结构化 JSON） | 是 | NULL | 步骤首次完成时同事务保存的有序业务动作，不可补录或覆盖 |
| `result_url` | TEXT | 是 | NULL | 步骤首次完成时冻结的 HTTPS 结果页链接，省略时保留 NULL |

**一行完整数据**（事务 [03](#tx03) 首次写入）：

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

### 5.5 fin_ex_wb_task_session_t · 任务私聊关联

CHAT 建单绑定原有会话；打开新的个人讨论时才创建聊天会话和此关联。删除会话只解除本关联。

**键与读取索引**：PK session_id；UQ (task_id,user_id,open_request_id)；FK task_id → 主表，session_id 引用已有同租户同用户会话；索引 (task_id,user_id,creation_date)。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `session_id` | NVARCHAR2(64) | 否 | 必供 | 聊天模块真实 sessionId，最多属于一份任务 |
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 关联任务 |
| `tenant_id` | NVARCHAR2(128) | 否 | 必供 | 与会话一致的租户 |
| `user_id` | NVARCHAR2(128) | 否 | 必供 | 会话唯一所有者，非任务全体成员 |
| `relation_type` | NVARCHAR2(32) | 否 | 必供 | SOURCE 对话来源，PERSONAL 另开讨论，均私有 |
| `open_request_id` | NVARCHAR2(128) | 否 | 必供 | 打开请求幂等键；SOURCE 用建单请求号 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [08](#tx08) 首次写入）：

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

### 5.6 fin_ex_wb_task_event_t · 业务事件

业务事件共 **9 列**。首次建单或每个接受的状态批插一行。版本 1 的创建事件是建单指纹与原回执的唯一存储位置；保留期不得短于建单幂等期，不随流式输出回放到期而清理。如果主表命中但缺失创建事件，按数据不一致处理，不重建任务，也不从当前快照补造成功回执。

**键与读取索引**：PK (task_id,task_version)；UQ (task_id,source_event_id)、(task_id,feed_seq)；FK task_id → 主表。事件去重键不改变版本排序、任务级推送游标或步骤级输出游标。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `task_version` | BIGINT | 否 | 必供 | 该批唯一业务版本 |
| `feed_seq` | BIGINT | 否 | 必供 | 该批在合并任务 topic 中的位置 |
| `source_event_id` | NVARCHAR2(128) | 否 | 必供 | 状态批传入的 eventId，同一任务内唯一；创建事件由服务端使用保留前缀生成 |
| `payload_hash` | NVARCHAR2(64) | 否 | 必供 | 创建事件存建单请求指纹；其他事件存对应状态批的指纹，用于识别同键异内容 |
| `changes_json` | TEXT（结构化 JSON） | 否 | 必供 | 最小可公开变化；不存私有卡片数据 |
| `ack_json` | TEXT（结构化 JSON） | 否 | 必供 | 创建事件存首次建单的公开回执（不含凭据）；其他事件存该批首次处理的回执 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [01](#tx01) 首次写入）：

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

### 5.7 fin_ex_wb_task_operation_t · 一次执行操作

操作首批插入，其后追加正文并保存跨批解析状态；尾帧只结束操作，不改步骤或整单。

**键与读取索引**：PK (task_id,operation_id)；FK task_id → 主表，(task_id,step_id) → 步骤（可空）；索引 (task_id,step_id,started_at,operation_id)。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `operation_id` | NVARCHAR2(128) | 否 | 必供 | 同任务内一次业务执行稳定键 |
| `scope` | NVARCHAR2(32) | 否 | 必供 | TASK 或 STEP，首批固定 |
| `step_id` | NVARCHAR2(128) | 是 | NULL | 仅 STEP 非空，固定不变 |
| `agent_id` | NVARCHAR2(128) | 否 | 必供 | 该操作实际执行者业务 ID |
| `assignment_version` | BIGINT | 否 | 必供 | 接受首批时绑定的指派代数 |
| `status` | NVARCHAR2(32) | 否 | 必供 | RUNNING/COMPLETED/INTERRUPTED |
| `last_frame_no` | BIGINT | 否 | 0 | 最后已接受原始输入帧序号 |
| `content` | TEXT | 是 | NULL | 归一化累计正文，不含工具及思考 |
| `checkpoint_json` | TEXT（结构化 JSON） | 否 | 必供 | 版本化的解析/组装检查点；不是完整原始帧副本 |
| `input_bytes` | BIGINT | 否 | 0 | 接受帧的规范化 UTF-8 JSON 对象累计字节数 |
| `started_at` | TIMESTAMPTZ | 否 | 必供 | 首次接收时间 |
| `finished_at` | TIMESTAMPTZ | 是 | NULL | 尾帧或强制中断时刻 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [02](#tx02) 首次写入）：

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

### 5.8 fin_ex_wb_task_op_part_t · 展示分段

归一化生成分段时插入，文本续写更新同一序号；完成按 Runs 规则留 ANSWER 快照。步骤页签卡的每次 UPSERT / REMOVE 各追加一个 CARD Part，在 payload_json 内保留步骤 outputSeq、cardId、用途、动作及适用的等待轮次和可见范围。操作行给出步骤和指派代数。撤回标记与 Parts 同期保留，不能随短期回放清理，否则刷新会重新看到旧卡。存储示例见[事务 05](#tx05)；原始权限字段不对前端序列化。

**键与读取索引**：PK (task_id,operation_id,part_order)；复合 FK → 操作；顺序读取走主键。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `operation_id` | NVARCHAR2(128) | 否 | 必供 | 父操作 |
| `part_order` | INTEGER | 否 | 必供 | 操作内顺序，从 1 起 |
| `part_type` | NVARCHAR2(32) | 否 | 必供 | 展示段类型，例如 THINKING、ANSWER |
| `source_type` | NVARCHAR2(128) | 是 | NULL | 归一化来源 |
| `content_text` | TEXT | 是 | NULL | 此段可见文本，非整操作累加器 |
| `title` | NVARCHAR2(256) | 是 | NULL | 段标题 |
| `status` | NVARCHAR2(32) | 是 | NULL | 展示状态 |
| `channel` | NVARCHAR2(32) | 是 | NULL | 展示通道 |
| `display_hint` | NVARCHAR2(32) | 是 | NULL | 渲染方式 |
| `visible` | BOOLEAN | 否 | 必供 | 是否可见；仍须执行权限过滤 |
| `payload_json` | TEXT（结构化 JSON） | 否 | 必供 | 该段的展示结构，非原始业务请求 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [02](#tx02) 首次写入）：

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

### 5.9 fin_ex_wb_task_output_frame_t · 输出批回执与回放

每个接受的输入批插一行，尾帧也是普通批；到期清除回放内容而非删除幂等证据。

**键与读取索引**：PK (task_id,operation_id,first_frame_no)；复合 FK → 操作；索引 (task_id,step_id,last_output_seq)、(task_id,last_feed_seq)、(expires_at)。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `operation_id` | NVARCHAR2(128) | 否 | 必供 | 父操作 |
| `step_id` | NVARCHAR2(128) | 是 | NULL | STEP 所属步骤，TASK 为空 |
| `first_frame_no` | BIGINT | 否 | 必供 | 本批首个原始输入帧 |
| `last_frame_no` | BIGINT | 否 | 必供 | 本批末个原始输入帧 |
| `payload_hash` | NVARCHAR2(64) | 否 | 必供 | 含身份/作用域和帧数组的批指纹 |
| `first_output_seq` | BIGINT | 是 | NULL | 本批首个展示序号；无展示时为 NULL |
| `last_output_seq` | BIGINT | 是 | NULL | 本批末个展示序号；无展示时为 NULL，当前水位仍在 ACK |
| `first_feed_seq` | BIGINT | 是 | NULL | 仅 TASK 有展示时的全任务 topic 起点 |
| `last_feed_seq` | BIGINT | 是 | NULL | 仅 TASK 有展示时的全任务 topic 终点 |
| `ack_json` | TEXT（结构化 JSON） | 否 | 必供 | 当时输入/输出水位；过期后仍可重取 |
| `events_json` | TEXT（结构化 JSON） | 是 | NULL | 归一化展示事件数组；空批 []，过期置 SQL NULL |
| `expires_at` | TIMESTAMPTZ | 否 | 必供 | 回放保留到期时间；不删除正文/Parts |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [02](#tx02) 首次写入）：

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

### 5.10 fin_ex_wb_task_audit_t · 操作审计

有意义的业务写入和用户控制登记时插入；不按文本帧记日志，不用于恢复 WS。

**键与读取索引**：PK audit_id；FK task_id → 主表；索引 (task_id,creation_date,audit_id)；对用户控制登记行唯一 (task_id,actor_id,source_id)，同键不同动作或内容报冲突，不派第二个 Run。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `audit_id` | NVARCHAR2(64) | 否 | 必供 | 服务端日志 ID |
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `actor_type` | NVARCHAR2(32) | 否 | 必供 | USER/AGENT/PRODUCT |
| `actor_id` | NVARCHAR2(128) | 否 | 必供 | 已核实操作者 |
| `object_type` | NVARCHAR2(32) | 否 | 必供 | TASK/STEP/SESSION 等 |
| `object_id` | NVARCHAR2(128) | 否 | 必供 | 作用对象 ID |
| `action` | NVARCHAR2(128) | 否 | 必供 | 业务动作或批处理类别 |
| `source_id` | NVARCHAR2(128) | 否 | 必供 | 事件号或用户操作请求号 |
| `run_id` | NVARCHAR2(64) | 是 | NULL | 关联真实聊天 Run，后台状态批为空 |
| `outcome` | NVARCHAR2(32) | 否 | 必供 | APPLIED/REQUESTED 等，受理不等于完成 |
| `detail_json` | TEXT（结构化 JSON） | 否 | 必供 | 最小必要说明，不含凭据/私聊内容 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [01](#tx01) 首次写入）：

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

### 5.11 fin_ex_wb_task_schema_t · 语义字典

产品使用扩展字段时，按租户与 appId 发布其类型和语义。普通建单可省略 extensions 或传 {}，无需预置字典。建单时有字典即绑定当时的最新版本。联调模式允许未绑定版本的任务在无字典时保存扩展原值，不建扩展索引。该租户和应用发布字典后，任务下次成功写入非空 extensions 时绑定最新版本。已绑定的任务沿用原版本。

**键与读取索引**：PK (tenant_id,app_id,schema_version)；无任务 FK；按租户、应用和版本精确查询。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `tenant_id` | NVARCHAR2(128) | 否 | 必供 | 授权租户 |
| `app_id` | NVARCHAR2(128) | 否 | 必供 | 发布本版字段字典的应用 ID |
| `schema_version` | NVARCHAR2(128) | 否 | 必供 | 不可变发布号 |
| `definition_json` | TEXT（结构化 JSON） | 否 | 必供 | 字段类型、语义、可筛选/模糊检索/排序能力与展示名 |
| `semantic_doc_ref` | TEXT | 否 | 必供 | 已登记的业务语义说明引用 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [00](#tx00) 首次写入）：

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

### 5.12 fin_ex_wb_task_ext_value_t · 扩展索引投影

建单/变更已登记扩展字段时与主表原值同步写、改或删除；只投影开放查询的字段。

**键与读取索引**：PK (task_id,field_key)；FK task_id → 主表，(tenant_id,app_id,schema_version) 引用语义字典；按 (tenant_id,app_id,field_key,相应类型值,task_id) 建查询索引。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `field_key` | NVARCHAR2(128) | 否 | 必供 | 字典字段键 |
| `tenant_id` | NVARCHAR2(128) | 否 | 必供 | 查询隔离范围 |
| `app_id` | NVARCHAR2(128) | 否 | 必供 | 取自所属任务，与其绑定的字典使用同一应用 ID |
| `schema_version` | NVARCHAR2(128) | 否 | 必供 | 绑定字典版本 |
| `text_value` | NVARCHAR2(300) | 是 | NULL | 文本查询值 |
| `number_value` | NUMERIC | 是 | NULL | 数值查询值 |
| `time_value` | TIMESTAMPTZ | 是 | NULL | 时间查询值 |
| `bool_value` | BOOLEAN | 是 | NULL | 布尔查询值 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 服务端首次插入采样，更新不覆盖 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 本行最后一次有效写入采样，无写入不刷新 |

**一行完整数据**（事务 [01](#tx01) 首次写入）：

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

扩展投影的四种类型值恰有一列非 NULL；空/缺失值不建投影行。日期、数字、布尔使用对应类型比较，不做字符串排序。文本模糊检索只开放有对应索引能力的登记字段，不开放任意 JSON 全表搜索。回放清理可按到期时间小批将 events_json 置 NULL；范围、水位、哈希和 ACK 在任务保留期内仍在。操作检查点示例是简单输入的目标逻辑状态；真实编码须含版本，覆盖跨批标签、未完成分段及组装器状态，不能仅序列化最后一帧。

### 5.13 fin_ex_wb_task_human_card_t · 人工卡办理记录

**键与读取索引**：PK (task_id,step_id,wait_event_id,card_id)；UQ (task_id,receipt_id)。按步骤内首个卡片输出序号倒序翻页。

按任务、步骤、等待轮次、cardId 唯一保存。步骤输出事务更新展示快照；状态批接受确认回执时写入办理信息。历史回填依据持久化 CARD Parts，只还原描述及撤回；缺少回执的记录不推断办理结果。

| 物理列 | 类型 | 可空 | 默认 | 含义、来源与写入点 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 所属任务 |
| `step_id` | NVARCHAR2(128) | 否 | 必供 | 所属步骤 |
| `wait_event_id` | NVARCHAR2(128) | 否 | 必供 | 本次等待的状态批事件号 |
| `card_id` | NVARCHAR2(128) | 否 | 必供 | 本轮卡片标识 |
| `first_output_seq` | BIGINT | 否 | 必供 | 该实例的首个步骤输出序号，供稳定分页 |
| `first_task_version` | BIGINT | 否 | 必供 | 该实例首帧接受时的任务版本，校验卡片与等待轮次的时间关系 |
| `last_output_seq` | BIGINT | 否 | 必供 | 最近卡片修订的步骤输出序号，含撤回 |
| `assignment_version` | BIGINT | 否 | 必供 | 最近修订时的主责指派代数 |
| `agent_id` | NVARCHAR2(128) | 否 | 必供 | 最近修订的步骤执行者 |
| `task_version` | BIGINT | 否 | 必供 | 最近修订时的任务版本，供换权边界校验 |
| `action` | NVARCHAR2(16) | 否 | 必供 | 最近一次 UPSERT 或 REMOVE |
| `visible_users_json` | TEXT | 否 | 必供 | 卡片受众，读取时核验当前任务成员和卡片受众，办理另验步骤授权 |
| `app_id` | NVARCHAR2(128) | 否 | 必供 | 卡片所属应用 |
| `card_type` | NVARCHAR2(128) | 否 | 必供 | 最近完整描述中的业务卡类型 |
| `title` | NVARCHAR2(256) | 是 | NULL | 最近完整卡面标题 |
| `data_json` | TEXT | 否 | 必供 | Agent 提供的卡片业务展示对象，撤回保留原快照 |
| `receipt_id` | NVARCHAR2(128) | 是 | NULL | 已确认办理回执号，同任务唯一 |
| `receipt_hash` | NVARCHAR2(64) | 是 | NULL | 办理回执规范化内容指纹 |
| `receipt_event_id` | NVARCHAR2(128) | 是 | NULL | 接收回执的状态批事件号 |
| `handled_by` | NVARCHAR2(128) | 是 | NULL | 业务方核实的办理人 ID |
| `handled_at` | TIMESTAMPTZ | 是 | NULL | 业务方核实的办理时间 |
| `result_summary` | NVARCHAR2(1000) | 是 | NULL | 业务方提供的只读结果摘要 |
| `result_data_json` | TEXT（结构化 JSON） | 是 | NULL | 业务方随办理回执提供的可选结构化结果，仅向卡片受众展示 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 该卡实例首次写入时刻 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 最近卡面修订或办理回执的写入时刻 |
| `card_url` | TEXT | 是 | NULL | 最近完整卡面的可选 HTTPS 渲染地址 |

### 5.14 fin_ex_wb_task_card_msg_t · 私聊待办回答

**键与读取索引**：PK (task_id,step_id,wait_event_id,card_id,session_id)；按到期时间扫描，非空消息 ID 唯一。

| 列 | 类型 | 可空 | 默认 | 来源与用途 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 绑定任务 |
| `step_id` | NVARCHAR2(128) | 否 | 必供 | 所属步骤 |
| `wait_event_id` | NVARCHAR2(128) | 否 | 必供 | 等待轮次，复用卡号的新一轮另建回答 |
| `card_id` | NVARCHAR2(128) | 否 | 必供 | 轮次内的卡号 |
| `session_id` | NVARCHAR2(64) | 否 | 必供 | 卡片同步时已绑定且属于受众的私聊 |
| `message_id` | NVARCHAR2(64) | 是 | NULL | 首次投递后固定的 assistant 消息 ID |
| `view_hash` | NVARCHAR2(64) | 是 | NULL | 最近通知的授权卡面指纹，不可见时为空 |
| `deliver_after` | TIMESTAMPTZ | 是 | NULL | 最早投递时间，空表示无需处理 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 关联登记时间 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 最近处理时间 |

前五列联合主键，前四列外键关联人工卡；非空消息 ID 唯一。按到期时间索引扫描。关联与卡片同事务登记，提交后按会话锁、关联行锁的顺序投递，忙会话延迟新增消息。一次等待的一张卡在每个已绑定且有权的私聊中只生成一个 assistant 节点，不创建用户消息或 Run。

投递事务将完整卡面写进 `fin_ex_chat_message_part_t.payload_json`，同时记录消息 ID 与指纹。待办的 `diyCardScene` 等于步骤待办单项（含 `data`），已办理、撤回和未确认关闭后等于对应历史单项（含 `displayData`）。已办回执如有 `resultData`，服务端将其与原表单递归合并后放入单项的 `resultData`。更新不改变消息 ID、Part ID、时间或叶节点。提交后通过用户通知传递 ID；WS 在当前用户权限下查询该回答并发送 `session.card.updated`。

内部物理 Part 用 `source_type=workbench.human.reference` 且无 Run 标识，普通聊天读取屏蔽其私有载荷。本人历史和 WS 读取时按会话归属、成员、卡面受众与当前授权重新校验，向外展示为 `sourceType=diyCardScene` 的可见 CARD。读取时直接从已授权的人工卡和回执组装卡面，不依赖旧 Part 快照或异步投递进度。换轮、撤回、成员移除和交接均重验，不把表单复制到分享、分支或模型记忆。

月结主例在 05 收卡、08 才绑定会话，故该例不回填此表。若 05 前已绑定，登记行例如：

```json
{"task_id":"task_demo","step_id":"s1","wait_event_id":"wait-1","card_id":"invoice","session_id":"session_zhou","message_id":null,"view_hash":null,"deliver_after":"2026-12-24T02:00:00Z","creation_date":"2026-12-24T02:00:00Z","last_update_date":"2026-12-24T02:00:00Z"}
```

### 5.15 fin_ex_wb_task_group_msg_t · 私聊分组摘要回答

**键与读取索引**：PK (task_id,group_id,session_id)；前两列外键关联分组；非空消息 ID 唯一，按到期时间扫描。

| 列 | 类型 | 可空 | 默认 | 来源与用途 |
|---|---|---|---|---|
| `task_id` | NVARCHAR2(64) | 否 | 必供 | 任务 ID |
| `group_id` | NVARCHAR2(128) | 否 | 必供 | 本任务内的分组 ID |
| `session_id` | NVARCHAR2(64) | 否 | 必供 | 同步时已绑定且属于当前成员的私聊 |
| `message_id` | NVARCHAR2(64) | 是 | NULL | 首次投递生成的 assistant 消息 ID，原位更新时保持不变 |
| `view_hash` | NVARCHAR2(64) | 是 | NULL | 最近投递的标题和卡面指纹；不可见时为空 |
| `deliver_after` | TIMESTAMPTZ | 是 | NULL | 下次可投递时间；空表示已处理 |
| `creation_date` | TIMESTAMPTZ | 否 | 必供 | 首次登记时间 |
| `last_update_date` | TIMESTAMPTZ | 否 | 必供 | 最近处理时间 |

仅在明确上报非空分组摘要时为当前已绑定会话登记新关联。按本批最终状态读取成员、标题和摘要。修改标题或清空摘要只刷新已有回答，不创建空消息。与待办共用投递扫描、会话锁、忙会话延后、消息原位更新和提交后通知。分组摘要不写人工卡表，不伪造等待轮次。角色为 assistant，无 Run，内部 Part 为 `workbench.group.reference`，对授权用户展示为只读 `diyCardScene`。卡面含 `taskId`、`stepId`、`taskTitle`、`taskStatus`、`responsibleAgent.name`，任务启动后还含整单的 `elapsedSeconds`。在该任务的当前分组内排除已移除步骤，按 `sort_order`、`step_id` 升序取第一条。没有步骤时保留摘要并返回 `stepId: null`。任务标题、状态或主责变更时刷新已有的分组摘要和人工卡。仅累计时间增长不触发通知。历史和 WS 均重新核对会话归属、任务成员和有效分组，撤权、删除或清空时隐藏旧卡面。

独立示例：已绑定会话收到“正常计税”摘要，投递前的登记行如下：

```json
{"task_id":"task_0123456789abcdef0123456789abcdef","group_id":"tax-normal","session_id":"session_zhou","message_id":null,"view_hash":null,"deliver_after":"2026-12-25T10:38:35Z","creation_date":"2026-12-25T10:38:35Z","last_update_date":"2026-12-25T10:38:35Z"}
```

<a id="mapping"></a>
## 6. 原始需求的 67 项逐条映射

编号按[原始表](workbench-task-fields.md)顺序，保留同名字段在不同层级的独立含义。表别名对应上一节完整物理表名。原表“必填”对生成值指相应场景必有，不要求建单时伪造未来完成时间或过程。


### 任务级

| # | 原字段 | 原必填 | 接口输入/来源 | 列或路径 | 输出/计算 |
|---:|---|---|---|---|---|
| 1 | 语言环境 | 是 | locale | task.locale | locale：界面语言 |
| 2 | 模块或APPNAME | 是 | appName | task.app_name | 使用所属应用名称展示模块，与第 23 项共用字段 |
| 3 | 任务类别 | 否 | 不接收 | 不建列 | L2 本期不实现，不参与筛选或字典选择 |
| 4 | L3分类 | 否 | 不接收 | 不建列 | L3 本期不实现，不提供分类交集筛选 |
| 5 | 标签 | 否 | tags[] | task.tags_json | tags：按名去重 |
| 6 | 任务编码 | 否 | businessCode | task.business_code | businessCode，不作幂等键 |
| 7 | 任务名称 | 是 | title | task.title | title（≤300 字） |
| 8 | 任务ID | 不涉及 | 无，服务端生成 | task.task_id | taskId，建单回传 |
| 9 | 任务描述 | 否 | description | task.description | description（≤1000 字） |
| 10 | 任务状态 | 是 | status | task.status | status：不是机机状态 |
| 11 | 任务状态说明 | 否 | statusDescription | task.status_description | statusDescription，受控展示链接 |
| 12 | 任务责任人 | 是 | owner.{id,name} | task.owner_id / owner_name | owner，唯一控制人 |
| 13 | 任务参与人 | 否 | participants[] | member.user_id / display_name | participants[]，不含责任人重复项 |
| 14 | 责任Agent名称 | 是 | responsibleAgent.name | task.responsible_agent_name | responsibleAgent.name |
| 15 | 责任AgentID | 是 | responsibleAgent.id | task.responsible_agent_id | 业务授权及路由输入，不对用户展示 |
| 16 | 协作Agent名称 | 否 | collaboratingAgents[].name | task.collaborators_json[].name | collaboratingAgents[].name |
| 17 | 协作AgentID | 否 | collaboratingAgents[].id | task.collaborators_json[].id | 协作者标识，不作 skillId |
| 18 | 当前执行Agent名称 | 是 | executingAgents[].name | task.executing_agents_json[].name | executingAgents[].name，可多名 |
| 19 | 当前执行AgentID | 是 | executingAgents[].id | task.executing_agents_json[].id | 执行业务 ID，必传列表可为空 |
| 20 | 推荐Skill名称 | 否 | recommendedSkills[].name | task.skills_json[].name | recommendedSkills[].name |
| 21 | 推荐SkillID | 否 | recommendedSkills[].id | task.skills_json[].id | 推荐标识，非强制路由目标 |
| 22 | 任务上下文 | 未指定 | taskContext | task.context_json | 后端补充上下文，按授权选取，不默认公开 |
| 23 | 来源产品名称 | 是 | appName | task.app_name | appName，仅展示，不重复保存 |
| 24 | 来源产品APPID | 是 | appId | task.app_id | appId，标识任务所属应用并限定建单幂等范围，列表按此精确筛选 |
| 25 | Agent执行状态 | 是 | agentExecutionStatus | task.agent_execution_status | 机机字段，不作为 UI 状态 |
| 26 | 业务扩展字段 | 否 | extensions | task.extensions_json + ext_value 类型列 | extensions，按 schema.definition_json 开放查询 |
| 27 | 执行进度 | 不涉及 | 无 | step.status / removed_at | progress：未移除 COMPLETED 数 / 未移除总数；含 SKIPPED 分母，无步骤不展示 |
| 28 | 任务进展简述 | 否 | progressSummary | task.progress_summary | progressSummary（≤1000 字） |
| 29 | 创建者 | 是 | creator.{type,id,name} | task.creator_type / creator_id / creator_name | creator：人或产品展示名 |
| 30 | 创建时间 | 不涉及 | 无 | task.creation_date | createdAt |
| 31 | 开始时间（计划） | 否 | plannedStart | task.plan_start_at | 按北京时间展示到分钟 |
| 32 | 截止时间（计划） | 否 | plannedEnd | task.plan_end_at | 按北京时间展示到分钟 |
| 33 | 剩余时间 | 不涉及 | 无 | task.plan_end_at | remainingSeconds = 截止 − 当前时间，缺截止不展示 |
| 34 | 执行过程 | 是 | TASK OUTPUT_FRAMES | operation.content + op_part + output_frame | taskProcess：任务级过程，后增步骤不迁移旧过程 |
| 35 | 完成时间 | 是 | 无 | task.finished_at | completedAt 仅 COMPLETED 时可见 |
| 36 | 开始执行时间 | 不涉及 | 无 | task.started_at | startedAt，首次启动 |
| 37 | 已执行时长 | 不涉及 | 无 | task.started_at / finished_at | elapsedSeconds = 结束或现在 − 首次启动，含等待/暂停 |

### 整体

| # | 原字段 | 原必填 | 接口输入/来源 | 列或路径 | 输出/计算 |
|---:|---|---|---|---|---|
| 38 | 业务语义 | 是 | 产品发布字典 | schema.semantic_doc_ref / definition_json | 按版本解释字段名、语义、类型与操作 |

### 任务步骤

| # | 原字段 | 原必填 | 接口输入/来源 | 列或路径 | 输出/计算 |
|---:|---|---|---|---|---|
| 39 | 步骤分组名称 | 否 | group.upsert.title | group.title | groups[].title ≤100；组计数按该组有效步骤聚合 |
| 40 | 步骤分组顺序 | 否 | group.upsert.sortOrder | group.sort_order | groups[].sortOrder |
| 41 | 步骤分组ID | 是 | group.upsert.groupId | group.group_id | groups[].groupId，只有建组才要求 |
| 42 | 步骤名称 | 是 | step.upsert.title | step.title | steps[].title ≤100 |
| 43 | 所属步骤分组 | 否 | step.upsert.groupId | step.group_id | steps[].groupId 可空 |
| 44 | 步骤ID | 是 | step.upsert.stepId | step.step_id | steps[].stepId |
| 45 | 步骤顺序 | 是 | step.upsert.sortOrder | step.sort_order | steps[].sortOrder |
| 46 | 步骤描述 | 否 | step.upsert.description | step.description | steps[].description |
| 47 | 当前步骤 | 不涉及 | 无 | step.status / removed_at | currentStepIds：所有未移出的 RUNNING/WAITING_HUMAN/FAILED |
| 48 | 步骤渲染内容 | 否 | STEP OUTPUT_FRAMES 自定义卡片 | operation → op_part.payload_json，步骤表不重复保存 | PROCESS 常在；SAAS/HUMAN 从当前步骤有效且可见的卡片生成，人工入口另校验本次等待 |
| 49 | 步骤状态 | 是 | step.upsert/updated.status | step.status | steps[].status |
| 50 | 步骤状态说明 | 否 | step.updated.statusDescription | step.status_description | steps[].statusDescription |
| 51 | 步骤执行过程 | 是 | STEP OUTPUT_FRAMES | operation.content / checkpoint_json + op_part + output_frame | process.operations；办理结果由 Agent 另报可见摘要/帧 |
| 52 | 开始执行时间 | 不涉及 | 无 | step.started_at | startedAt：首次启动 |
| 53 | 完成时间 | 不涉及 | 无 | step.finished_at | completedAt 仅 COMPLETED 展示 |
| 54 | 计划开始时间 | 否 | step.upsert.plannedStart | step.plan_start_at | 按北京时间展示到分钟 |
| 55 | 计划截止时间 | 否 | step.upsert.plannedEnd | step.plan_end_at | 按北京时间展示到分钟 |
| 56 | 剩余时间 | 不涉及 | 无 | step.plan_end_at | remainingSeconds，规则同整单 |
| 57 | 累计执行时长 | 不涉及 | 无 | step.started_at / finished_at | elapsedSeconds，规则同整单 |

### 任务级操作

| # | 原字段 | 原必填 | 接口输入/来源 | 列或路径 | 输出/计算 |
|---:|---|---|---|---|---|
| 58 | 新增 | 未指定 | POST internal/tasks，CHAT 附 sessionId | task + event + session(SOURCE) | 任务 ID 回执、原 Run 展示 task.reference |
| 59 | 查看 | 未指定 | GET tasks / 详情 | 只读 task、member、group、step | 按成员关系显示我的任务；不写访问记录 |
| 60 | 启动 | 未指定 | 私聊 Run START | audit.REQUESTED；task.updated 才写 task.status | PENDING → RUNNING |
| 61 | 暂停 | 未指定 | 私聊 Run PAUSE | audit.REQUESTED；task.updated 才写 task.status | RUNNING → PAUSED；按钮不先改状态 |
| 62 | 终止 | 未指定 | 私聊 Run TERMINATE | audit.REQUESTED；task.updated 才写 task.status | TERMINATED；并非聊天 Stop |
| 63 | 删除 | 未指定 | 私聊 Run DELETE | audit.REQUESTED；task.deleted 写 task.deleted_at | owner 先终止/完成，再删除 |

### 操作日志

| # | 原字段 | 原必填 | 接口输入/来源 | 列或路径 | 输出/计算 |
|---:|---|---|---|---|---|
| 64 | 操作人 | 未指定 | 认证身份 | audit.actor_type / actor_id | actorType / 按权限展示 actorName |
| 65 | 时间 | 未指定 | 服务端提交采样 | audit.creation_date | occurredAt |
| 66 | 操作对象 | 未指定 | 命令或变化目标 | audit.object_type / object_id | objectType / objectId |
| 67 | 操作动作 | 未指定 | 业务动作 | audit.action / outcome / detail_json | action / outcome，不从无数正文帧生成日志 |

本期对原始字段 31、32、54、55 统一采用北京时间，精确到分钟，不再提供按日或按小时的输入和展示。剩余时长按天+小时、小时+分钟、分钟+秒分档，逾期标明逾期；任务/步骤未启动不显示已执行时长。扩展值按该任务的租户、应用和已绑定字典版本校验并投影，新版本不追改历史。

<a id="ledger"></a>
## 7. 月结账差 1,200 元：逐个事务、逐行对账

计划入参和详情回显用北京时间；数据库行中的时刻统一用 UTC（Z）表示同一瞬间。一次提交中的多行使用同一采样时刻。每节第一屏是完整入参、权威回执、推给哪个 topic；展开“数据库行”可见 INSERT 完整新行、UPDATE 完整前后行（含未变列）及变更列。**这些是按目标设计推演的行，不是生产抓包或执行过的 SQL。** 结构化 TEXT 在行图里解码为 JSON 方便核对；JSON null 表示 SQL NULL；数据库 BIGINT 用数值，接口版本/帧号用字符串。

| 事务 | 谁做了什么 | 业务版本 / 任务 feed（主线提交后） | 新增步骤推送 |
|---|---|---|---|
| [00](#tx00) | 产品接入：登记语义字典 | 尚无任务 | 无 |
| [01](#tx01) | A 建单：已给计划起止时间，尚无步骤或会话 | V1 / F1 | 无 |
| [02](#tx02) | 无步骤：A 先说明规划，不隐式启动整单 | V1 / F3 | 无 |
| [03](#tx03) | A 建立一个分组、同时启动核差与备款 | V2 / F4 | 无 |
| [04](#tx04) | 核差首批：心跳加可展示过程，仅推一个步骤事件 | V2 / F4 | 1 |
| [05](#tx05) | 核差续批：正文、SaaS 与人工卡同属 s1 输出 | V2 / F4 | 2、3、4 |
| [06](#tx06) | 核差尾批：操作完成，步骤仍 RUNNING | V2 / F4 | 5 |
| [07](#tx07) | A 要求周复核处理：只改变 s1；s2 和整单继续运行 | V3 / F5 | 无 |
| [08](#tx08) | 周复核打开自己的讨论会话 | V3 / F5 | 无 |
| [09](#tx09) | 周复核在产品卡片提交，业务系统核实在途款 | V3 / F5 | 无 |
| [10](#tx10) | A 同步恢复 RUNNING，本轮人工入口随之失效 | V4 / F6 | 无 |
| [11](#tx11) | s1 第二次操作：同一步、新 operationId；步骤输出序号不归零 | V4 / F6 | 6、7 |
| [12](#tx12) | A 显式结束 s1，交接整单给 B | V5 / F7 | 无 |
| [13](#tx13) | B 显式接手 s2，更新执行方而非回写历史操作 | V6 / F8 | 无 |
| [14](#tx14) | B 报告 s2 完成；全部步骤已完成但整单仍 RUNNING | V7 / F9 | 无 |
| [15](#tx15) | B 单独上报整单完成 | V8 / F10 | 无 |

<a id="tx00"></a>
#### 00 · 产品接入：登记语义字典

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

<a id="tx01"></a>
#### 01 · A 建单：已给计划起止时间，尚无步骤或会话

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

<a id="tx02"></a>
#### 02 · 无步骤：A 先说明规划，不隐式启动整单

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

<a id="tx03"></a>
#### 03 · A 建立一个分组、同时启动核差与备款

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

<a id="tx04"></a>
#### 04 · 核差首批：心跳加可展示过程，仅推一个步骤事件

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

<a id="tx05"></a>
#### 05 · 核差续批：正文、SaaS 与人工卡同属 s1 输出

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

<a id="tx06"></a>
#### 06 · 核差尾批：操作完成，步骤仍 RUNNING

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

<a id="tx07"></a>
#### 07 · A 要求周复核处理：只改变 s1；s2 和整单继续运行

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

<a id="tx08"></a>
#### 08 · 周复核打开自己的讨论会话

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

<a id="tx09"></a>
#### 09 · 周复核在产品卡片提交，业务系统核实在途款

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

<a id="tx10"></a>
#### 10 · A 同步恢复 RUNNING，本轮人工入口随之失效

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

<a id="tx11"></a>
#### 11 · s1 第二次操作：同一步、新 operationId；步骤输出序号不归零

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

<a id="tx12"></a>
#### 12 · A 显式结束 s1，交接整单给 B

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

<a id="tx13"></a>
#### 13 · B 显式接手 s2，更新执行方而非回写历史操作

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

<a id="tx14"></a>
#### 14 · B 报告 s2 完成；全部步骤已完成但整单仍 RUNNING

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

<a id="tx15"></a>
#### 15 · B 单独上报整单完成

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

<a id="chatcreate"></a>
### 对话建单旁路：不重复建单、不共享原会话

本例使用一份独立任务演示 CHAT 渠道。Agent 把本轮请求中的 chatSessionId 作为 sessionId 提交给建单接口。任务创建和来源会话绑定在同一事务提交。若回执含有 referenceToken，Agent 可在对应 Run 的响应流中返回 task.reference。SSE 中断仅影响任务卡展示。

<a id="tx16"></a>
#### 16 · 独立分支：原对话创建另一份任务，并原子绑定来源会话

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

<a id="tx17"></a>
#### 17 · 独立分支：责任人在来源会话点击启动；只是向 Agent 下达指令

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

<a id="acceptance"></a>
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
