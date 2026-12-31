# FinanceEXChatService 前端联调文档

本文档面向 Web 前端联调，覆盖会话、文档上传、创建 run、WebSocket 实时订阅、Event Resume 断点恢复、停止回答和常见排障。当前正式版采用“后台 run + 实时订阅 + 事件恢复”的单一对话流协议：HTTP 负责创建和控制后台 run；WebSocket 负责当前页面新建 run 的实时订阅；Event Resume 负责恢复链路，其中会话级事件恢复是有限补发，run 级事件恢复在 active run 场景会先补发再接续 live 事件直到 run 终态。

流式事件的事实源、批量落库、Redis 跨实例扇出、WebSocket 队列及跨浏览器恢复原理，参见
[Chat 流式输出、断点续传与跨浏览器恢复设计](architecture/chat-streaming-and-resume.md)。

智能工作台的[前端手册](architecture/workbench/workbench-frontend-integration.md)与[前端 Swagger](openapi/workbench-frontend-v1.json)描述任务目标契约。工作台用户请求（含订阅）复用对话的 `AuthContextProvider` Bean；无需工作台专用身份接口。浏览器身份由登录上下文提供。机器建单和同步的租户由服务端配置，调用方无需传租户头。控制走已关联会话的 Runs，受理不等于状态迁移。任务 topic 用 feedSeq、展开的步骤用本步 outputSeq，WS/SSE 同范围恢复；Run 保留自己的游标。卡片只从授权步骤帧和 Parts 读取。

日历 POC 的建卡、查卡和提醒见[前端日历指南](architecture/workbench/前端日历对接指南.md)及[独立 OpenAPI](openapi/workbench-calendar-v1.json)。共享提醒不返回私聊引用；定时问答在安排人名下、带日历应用 ID，在对应应用或全应用会话列表查找，不在 `MAIN_SITE` 列表中。

聊天公开接口的 OpenAPI 3.0.3 定义见
[FinanceEX ChatService OpenAPI](openapi/financeex-chatservice-v1.yaml)。Swagger 文档中的命名 examples
覆盖普通请求、全部 Interaction WAIT、前端触发超时动作、页面恢复和等待态 stop；本联调文档继续说明
前端状态组织与调用顺序。

后端到 Relay/DomainAgent 的出站参数及请求头统一见
[Agent 后端转发接口说明](agent-runtime-forwarding.md)。前端无需也不能自行组装下游 config 或 approval-response。

### 最近六项变更联调索引

| 变更 | Swagger示例 / 接口 | 前端处理与兼容要点 |
| --- | --- | --- |
| Relay专家候选切换 | switch-domain-agent 的 relayExpert / replacement | skillId原样提交；新Run订阅；普通专家完成后Binding直连，non-sticky除外 |
| 拒答切换确认 | runs 的 refusalSwitchApprove / refusalSwitchDecline | BEFORE_INTENT阶段同意后才重新意图；仍提交原approved字段，不传action |
| 会话转主站 | promote；响应mainSiteSession | 无body；appId/appName变null；清空cursor重查MAIN_SITE，续聊省略旧应用标签 |
| 消息channel | CreateChatRunRequest / SwitchDomainAgentRequest / ChatMessage | 每次提交当前端来源；仅新消息写入，复用消息不覆盖；旧值可空 |
| Stop有界等待 | stop 的 runningStopped / waitingCancelled | 活动Stop等待下游；断连转后台本地收尾；纯WAIT仍取消Interaction，重连校准 |
| 逐题忽略原因 | runs 的 questionnaireIgnoreUser/Timeout/Mixed、questionnairePartialAnswer/IgnoreOnly | reason逐题USER/TIMEOUT；期限来自持久化卡片，旧label/ignore请求仍兼容 |

六项均沿用原身份与错误处理；不要因收到HTTP 200就忽略 `ACCESS_DENIED` 提示体。
新动作和新字段须全部后端实例及对应下游支持后再启用；历史存量卡片仍按原字段解析。

完整 WebSocket Envelope、逐层字段字典及各场景的流式消息顺序，见
[WebSocket 响应示例与字段说明](websocket-response-examples.md)。手册覆盖 DomainAgent/Relay、专家与
Binding、澄清/问卷、拒答/候选切换、附件拒绝、异步回填、Stop 和刷新恢复；示例为虚构协议数据。

本文档以 FinanceEXChatService 的正式接口为准，采用系统自身的设计术语描述接口边界、调用顺序和错误处理；下游 Runtime、domain-agent 或浏览器实现细节只作为内部 adapter 行为说明，不作为前端协议依赖。

## 基础约定

- HTTP base URL：`http://localhost:8080`
- WebSocket URL：`ws://localhost:8080/v1/chat/ws`
- 如果后端配置了上下文根，例如 Servlet/MVC 模式下 `server.servlet.context-path=/fin/ex`
  或 WebFlux 模式下 `spring.webflux.base-path=/fin/ex`，则 WebSocket URL 也必须带上同一前缀：
  `ws://localhost:8080/fin/ex/v1/chat/ws`。
- 所有时间字段均为 ISO-8601 字符串。
- `seq` / `sequence` 是数据库生成的事件恢复游标，前端断点恢复只保存最后收到的最大 `sequence`。
- 前端只把 `sequence` 当作不透明数字游标，不要自行推算生成方式；服务端以事件表事实源保证同一会话内的恢复顺序。
- 前端不要传 `tenantId`、`userId`，也不要通过 Header/Query/Body 伪造用户身份；身份由后端请求入口通过 `AuthContextProvider` 从服务端上下文解析一次，后台 run 不会再次读取请求 ThreadLocal。
- 本文档中的 WebSocket 默认指前端到 FinanceEXChatService 的 `/v1/chat/ws` 连接。FinanceEXChatService 到下游 Relay 使用另一条服务端出站 WebSocket，承载普通问答、Interaction 续接和 stop；前端不直接连接 Relay，也不通过前端 WebSocket 发起 `AgentRuntime.query`。
- 当前 `ApplicationAuthContextProvider` 直接构造完整 `UserContext`，不再通过配置文件或环境变量模拟 tenant/user；工作台直接使用对话选中的同一 Provider。默认 `1111` 会让所有请求表现为同一个用户，仅限本地联调；生产必须提供真实登录身份。

## 内部旁路能力

意图识别记录不新增前端接口，也不要求前端增加请求字段。后端只有在 `financeex.intent.enabled=true`
且本轮确实调用意图服务时，才会在 `financeex.intent-record.enabled=true` 的配置下异步记录本轮
query、routeAction、候选意图、最终路由是否采纳和调用耗时。DomainAgent、RuntimeBinding 续接、用例库已命中、
意图服务关闭或未调用时不会写记录。该记录使用专用 Servlet/MVC 线程池 best-effort 写入
`fin_ex_intent_recognition_t`，失败只影响统计排障数据，不影响 `/v1/chat/runs`、WebSocket 或 Event Resume。
意图服务的连接、超时、HTTP/JSON 异常和协议错误会按 `financeex.intent.max-retries` 重试，默认最多重试 3 次，运行时最多按 10 次生效。重试耗尽后由后端 `financeex.intent.failure-strategy` 决定：默认 `RELAY_FALLBACK` 进入 Relay；`FAIL_RUN` 返回 `INTENT_ROUTING_FAILED` 并提示用户手动选择技能。合法的 `NO_MATCH/ROUTE_MULTI` 始终进入 Relay，不受该策略影响，前端不需要为策略增加请求字段。`NO_MATCH` 的 `intent-result.payload.intentName` 由服务端组装，默认是“未识别到可用意图，进入 FIN Supervisor Agent”；部署可通过 `FINANCEEX_INTENT_NO_MATCH_AGENT_NAME` 修改其中的 Agent 展示名称，历史已落库事件不会回写。
部署可通过 `financeex.intent.invocation-mode=BLOCKING|STREAMING` 选择阻塞或 SSE 流式意图接口，默认 `STREAMING`。该选择不增加前端请求字段，也不改变最终 `intent-result`、路由、澄清或失败策略。

## 接口总览

| 场景 | 方法 | 路径 | 说明 |
| --- | --- | --- | --- |
| 创建会话 | `POST` | `/v1/chat/sessions` | 显式创建会话；也可以直接调用 `/v1/chat/runs`，不传 `sessionId` 时由后端创建或归一化 |
| 会话列表（游标） | `GET` | `/v1/chat/sessions?limit=20&cursor=...` | 当前用户会话游标分页 |
| 会话列表（页码） | `GET` | `/v1/chat/sessions/page?curPage=1&pageSize=20` | 当前用户历史会话页码分页，返回 totalRows |
| 会话详情 | `GET` | `/v1/chat/sessions/{sessionId}` | 查询单个会话元数据 |
| 应用会话转主站 | `POST` | `/v1/chat/sessions/{sessionId}/promote` | 无请求体，幂等清空appId/appName；不改变消息、Run或Binding |
| 标记会话已读 | `POST` | `/v1/chat/sessions/{sessionId}/read` | 提交已经实际展示到的 `readThroughSeq`，返回最新会话水位 |
| 历史消息 | `GET` | `/v1/chat/sessions/{sessionId}/messages?leafMessageId=...&limit=50` | 查询当前 active path 或指定 leaf path 的最近一页；使用 `nextCursor`向前翻页并 prepend，消息带轻量 `versionInfo` 和附件快照 |
| 运营历史消息 | `GET` | `/v1/chat/sessions/{sessionId}/messages/operations` | 仅限Jalor独立授权；跨租户、跨用户读取未删除会话，分页及响应复用messages；不开放其他接口权限 |
| 消息树视图 | `GET` | `/v1/chat/sessions/{sessionId}/messages/tree` | 查询完整可见消息树 mapping，用于复杂版本树或调试，节点消息同样带附件快照 |
| 消息版本详情 | `GET` | `/v1/chat/sessions/{sessionId}/messages/{messageId}/variants` | 查询同父节点候选版本完整内容；普通聊天页优先使用 `/messages.versionInfo` |
| 切换路径 | `POST` | `/v1/chat/sessions/{sessionId}/path` | 将会话当前 leaf 切换到指定消息 |
| 新建分支 | `POST` | `/v1/chat/sessions/{sessionId}/branches` | 从某条消息创建只读历史快照分支 |
| 重命名会话 | `POST`（兼容`PATCH`） | `/v1/chat/sessions/{sessionId}` | 更新会话标题 |
| 归档/恢复会话 | `POST` | `/v1/chat/sessions/{sessionId}/archive`、`/restore` | 会话列表管理 |
| 删除会话 | `DELETE` | `/v1/chat/sessions/{sessionId}` | 软删除单个会话，历史事实数据保留 |
| 批量删除会话 | `DELETE` | `/v1/chat/sessions` | 提交软删除后后台串行Stop，不等待下游停止响应 |
| 创建 run | `POST` | `/v1/chat/runs` | 唯一提问入口，返回 `streamTopicId` |
| 候选立即切换 | `POST` | `/v1/chat/runs/{sourceRunId}/switch-domain-agent` | 停旧Run后调用DomainAgent或Relay专家，返回替代Run及topic |
| WebSocket | `WS` | `/v1/chat/ws` | 用户级长连接，按 run topic 订阅实时事件 |
| 会话事件恢复 | `GET` | `/v1/chat/sessions/{sessionId}/events/resume?afterSeq={seq}` | 有限补发整个会话缺失事件 |
| Run 事件恢复 | `GET` | `/v1/chat/runs/{runId}/events/resume?afterSeq={seq}` | 跨页签、跨浏览器或跨电脑续接正在输出的当前回答 |
| 流状态 | `GET` | `/v1/chat/sessions/{sessionId}/stream-status` | 查询最新 `seq`、active run 和是否可取消 |
| 停止回答 | `POST` | `/v1/chat/runs/{runId}/stop` | 幂等停止当前 run |
| 消息反馈 | `POST` / `DELETE` | `/v1/chat/messages/{messageId}/feedback` | 对 assistant 消息点赞、点踩、切换或取消 |
| 创建分享 | `POST` | `/v1/chat/messages/{messageId}/share` | 对单条 assistant 消息创建固定问答快照分享 |
| 创建多消息分享 | `POST` | `/v1/chat/shares` | 对同一分支中明确选择的 user/assistant 消息创建固定快照 |
| 发送分享 | `POST` | `/v1/chat/shares/{shareId}/deliveries` | 把已有分享发送到 WeLink 等 provider |
| 创建并发送分享 | `POST` | `/v1/chat/messages/{messageId}/share/deliveries` | 一键创建分享快照并发送 |
| 分享详情 | `GET` | `/v1/chat/shares/{shareId}` | 登录后查看分享快照 |
| 撤销分享 | `DELETE` | `/v1/chat/shares/{shareId}` | 创建者撤销分享 |
| 我的分享 | `GET` | `/v1/chat/shares?curPage=1&pageSize=20` | 分页管理当前用户创建的分享 |
| 上传文档 | `POST` | `/v1/documents` | multipart 上传本地文件 |
| 文档列表 | `GET` | `/v1/documents?sessionId=...&limit=20&cursor=...` | 当前用户文档库；`sessionId` 可选，用于筛选会话关联文档 |
| 文档详情 | `GET` | `/v1/documents/{documentId}` | 查询单个文档 |
| 文档更新 | `PATCH` | `/v1/documents/{documentId}` | 更新展示名或元数据 |
| 文档状态 | `GET` | `/v1/documents/{documentId}/status` | 查询处理状态 |
| 文档预览/下载 | `GET` | `/v1/documents/{documentId}/preview-url`、`/download` | 后端受控流式访问 |
| 文档删除 | `DELETE` | `/v1/documents/{documentId}` | 软删除文档 |

正式版只有上表这些对外入口。前端不要再保留历史多入口聊天协议，也不要通过 WebSocket 发送聊天请求体；聊天必须先创建 run，再订阅或恢复 run 的事件。

仓库中提供了一个独立本地联调台：`local-test-frontend/`。它通过本地 Node 代理访问 `/v1/**`，可用于验证会话、消息树、文档库、run、WebSocket topic、Event Resume、stop 和跨页签续接，不会影响后端代码。

本地联调台支持类似 Postman 的自定义请求头配置。由于浏览器不能直接设置 `Cookie` 请求头，也不能给原生 `WebSocket` 自定义握手 header，联调台采用本地代理 profile：页面左侧“鉴权请求头”保存 `Cookie/Authorization/X-*` 后，浏览器只携带非敏感 profileId，`server.mjs` 代理在转发 HTTP、fetch Event Resume、文件下载和 WebSocket 握手时统一注入真实请求头。该能力只用于本地调试企业鉴权框架，不属于生产前端协议。

## 错误响应

HTTP 接口的错误响应结构稳定，前端可以统一解析 `code` 和 `message`：

```json
{
  "timestamp": "2026-05-17T01:06:00Z",
  "path": "/v1/chat/runs",
  "status": 409,
  "error": "Conflict",
  "code": "ACTIVE_RUN_EXISTS",
  "message": "ACTIVE_RUN_EXISTS: 当前会话已有运行中的回答，请先停止或等待完成。activeRunId=run_xxx"
}
```

常见 HTTP 错误码：

| HTTP | `code` | 场景 | 前端建议 |
| --- | --- | --- | --- |
| 400 | `BAD_REQUEST` | 参数为空、文档 ID 为空、非法 topic 等业务参数错误 | 提示用户修正输入或刷新状态 |
| 400 | `VALIDATION_FAILED` | 请求体字段长度、附件数量等 Bean Validation 失败 | 根据 `message` 标记表单字段 |
| 401 | `AUTH_CONTEXT_MISSING` | 后端入口没有解析到企业身份上下文 | 跳转登录或提示重新认证 |
| 200 | `ACCESS_DENIED` | 当前用户访问了不存在或不属于自己的 session/run/document/message | 按业务提示展示 `message`，清理本地缓存并重新加载会话列表 |
| 409 | `ACTIVE_RUN_EXISTS` | 同一 session 已有运行中 run | 保持“生成中/停止”状态，先 stop 或等待终态 |
| 409 | `SHARE_REVOKED` | 分享已被创建者或会话删除动作撤销 | 展示分享已撤销，不再重试 |
| 409 | `SHARE_EXPIRED` | 分享已超过 `expiresAt` | 展示分享已过期 |
| 409 | `CONFLICT` | 会话关闭、文档不可下载、快照消息不可编辑等状态冲突 | 按业务状态禁用相关操作 |

WebSocket 错误不使用 HTTP body，而是 envelope：

```json
{
  "id": "cmd-1",
  "type": "error",
  "topicId": "chat-run-run_xxx",
  "offset": "12019",
  "code": "RECOVER_REQUIRED",
  "message": "实时事件需要恢复，请使用 Event Resume 从 afterSeq=12002 补齐"
}
```

常见 WebSocket `code`：`WS_AUTH_FAILED`、`WS_ORIGIN_FORBIDDEN`、`WS_MESSAGE_TOO_LARGE`、
`BAD_WS_MESSAGE`、`SUBSCRIBE_ERROR`、`NOT_SUBSCRIBED`、`RECOVER_REQUIRED`。

## 接口使用速查

下面先给出前端接入路线图、关键字段关联关系、场景级调用编排和逐接口字段矩阵；后续章节给出更完整的 curl 和前端代码示例。新接入同学可以按本节顺序完成页面联调，不需要先阅读后端代码。

### 前端开发接入路线图

一个新前端开发人员建议按下面顺序完成集成，不要从 WebSocket 或 Event Resume 开始：

1. **身份与基础地址**：确认 HTTP base URL、WebSocket URL、context path、企业 Cookie/header 注入方式。所有接口都依赖同一个后端身份上下文，不在请求体传 `tenantId/userId`。
2. **会话列表与历史消息**：先接 `GET /chat/sessions`、`GET /chat/sessions/{sessionId}` 和 `GET /chat/sessions/{sessionId}/messages`。会话列表负责左侧导航，会话详情只取元数据，历史消息接口负责主面板渲染。
3. **创建 run 与实时输出**：接 `POST /v1/chat/runs`，拿到 `runId/sessionId/userMessageId/firstSeq/streamTopicId` 后，保存本轮user消息关联，通过 WebSocket `subscribe(topicId, afterSeq)` 接实时事件。
4. **事件恢复与停止**：接 `stream-status`、run 级 `/events/resume` 和 `/runs/{runId}/stop`。这三者决定刷新、跨页签、跨电脑和停止回答时的正确行为。
5. **消息树功能**：接 `messages`、`variants`、`path`、`branches`，实现编辑历史问题、重新生成回答、版本切换和从消息新建分支。
6. **文档和反馈**：最后接文档库、附件引用、点赞点踩和取消反馈；这些能力都依赖已经能稳定渲染历史消息。

### 关键字段关联关系

| 字段 | 由哪个接口产生 | 后续在哪些接口使用 | 前端保存建议 |
| --- | --- | --- | --- |
| `sessionId` | `POST /v1/chat/sessions`、`POST /v1/chat/runs`、会话列表 | 所有会话、消息、stream-status、Event Resume、文档上传关联 | 作为路由参数和会话状态 key 持久保存 |
| `runId` | `POST /v1/chat/runs`、`stream-status.activeRunId` | stop、run 级 Event Resume、反馈可选关联、日志排障 | 当前 active run 保存到会话运行态，终态后可清空运行态但保留消息里的 `runId` |
| `userMessageId` | Run及候选切换启动响应、`run.started.payload` | 候选查询、候选切换及本轮user消息定位 | 保存`runId → userMessageId`；复用消息时不要按新runId反查历史user消息 |
| `streamTopicId` | `POST /v1/chat/runs`、`stream-status.activeStreamTopicId` | WebSocket `subscribe/unsubscribe` | 只用于实时订阅，不要手写；格式当前为 `chat-run-{runId}` |
| `sequence` / `seq` | WebSocket `payload.sequence`、Event Resume 事件 | Event Resume `afterSeq`、本地去重 | 每个 session 保存已处理最大值；渲染事件前按 `sessionId + sequence` 去重 |
| `firstSeq` | `POST /v1/chat/runs` | 新建 run 后首次 WebSocket subscribe 的 `afterSeq` | 创建 run 后立即保存；通常 `subscribe.afterSeq=firstSeq` |
| `activeRunFirstSeq` | `stream-status` | 新页签、新浏览器、跨电脑恢复 active run | 恢复 active run 时用 `activeRunFirstSeq - 1`，不要直接用 `latestSeq` |
| `interactionId` | `run.waiting_user`、`stream-status` | `CONTINUE_INTERACTION` 续接 | 只对当前等待请求有效；多页签提交通过同一 Interaction CAS 去重 |
| `assistantMessageId` | `run.waiting_user`、`stream-status`、Interaction 响应事件 | 定位等待卡片及跨 run 合并的 assistant | `AMBIGUOUS_ROUTE` 和 Relay 问卷的 run-A/run-B 复用该消息 ID |
| `messageId` | 历史消息接口、run completed 后的 assistant 消息 | variants、path、branch、feedback、编辑/重新生成入参 | 作为消息树节点 ID 保存到消息状态 |
| `leafMessageId` | 历史消息、variants、会话 `currentLeafMessageId` | `GET /messages?leafMessageId=...`、`POST /path` | 切换历史版本时保存当前选中的 leaf |
| `documentId` | 文档上传或文档列表 | `attachments[].documentId`、文档详情/状态/下载/删除 | 文档库资产 ID；只有 `AVAILABLE` 文档可作为附件 |
| `feedbackId` | 反馈提交/取消接口 | 前端通常只展示，不作为后续必填入参 | 可用于排障；按钮高亮以 `ChatMessageDto.feedback.rating` 为准 |
| `cursor` | 会话列表、文档列表分页响应 | 下一页查询参数 | 只对产生它的列表接口有效，不跨接口复用 |

### 场景级调用编排

| 场景 | 调用顺序 | 关键关联字段 | 前端状态处理 |
| --- | --- | --- | --- |
| 首次打开应用 | `GET /chat/sessions?limit=20` -> 用户选择会话后记录 `latestMessageSeq` -> `GET /chat/sessions/{sessionId}/messages`、`GET /chat/sessions/{sessionId}/stream-status` -> 最新历史真正渲染后 `POST /chat/sessions/{sessionId}/read` -> 可选连接 WS `connect` | `sessionId`、`latestMessageSeq`、`currentLeafMessageId`、`streamStatus.activeRunId` | 左侧列表用 `hasUnread` 展示红点；只提交打开时实际观察到的水位，新到达消息仍保持未读；仅翻看旧 leaf/旧分页不清除当前会话未读 |
| 新会话首轮提问 | 可选 `POST /v1/chat/sessions`，或直接 `POST /v1/chat/runs` 不传 `sessionId` -> WS `subscribe(streamTopicId, firstSeq)` | `runId`、`sessionId`、`firstSeq`、`streamTopicId` | 乐观渲染 user 消息；收到 `message.delta` 创建/追加 assistant 草稿，收到 `message.snapshot` 替换草稿；终态后关闭 loading |
| 已有会话继续提问 | `GET /v1/chat/sessions/{sessionId}/stream-status` 确认无 active run -> `POST /v1/chat/runs(sessionId, runMode=NEXT)` -> WS subscribe | `sessionId`、`parentMessageId` 可选、`streamTopicId` | 同一 session 存在 active run 时不要再次发送；遇到 409 使用 stop 或等待终态 |
| 当前页短暂断线重连 | 本地保存 `lastSeq` -> 重建 WS -> `subscribe(topicId, afterSeq=lastSeq)`；如果收到 `RECOVER_REQUIRED`，先 Event Resume 再重新 subscribe | `topicId`、`lastSeq`、`sequence` | 以 `sessionId + sequence` 去重；不要重复追加同一 delta |
| 新页签/新浏览器/跨电脑打开 active run | `GET /messages` 渲染历史 -> `GET /stream-status` -> 若有 `activeRunId`，调用 `GET /runs/{activeRunId}/events/resume?afterSeq=activeRunFirstSeq-1` | `activeRunId`、`activeRunFirstSeq`、`activeStreamTopicId`；可复用 continuation 还返回 `assistantMessageId` | run 级 Event Resume 会先补发已落库事件再 tail 实时源；`assistantMessageId` 非空时先定位已有 assistant，再把 run-B 事件追加到该消息；live tail 异常时当前恢复流结束且不发送 `done`，前端退避后重新 resume；同一个 run 恢复期间不要再 WebSocket subscribe |
| DomainAgent后台任务 | 收到`run.async_running` -> 保留当前run的运行中和停止按钮 -> 可保留WebSocket topic订阅；刷新后读取`stream-status` | `activeRunId`、`assistantMessageId`、`activeRunPhase=ASYNC_RUNNING`、`asyncExpiresAt` | 原Run Resume在异步边界结束且不发送done，不要立即重连循环；同会话禁止新Query。回调有结果时先收到`run.async_result_started`，再按普通DomainAgent标准事件更新展示；页面关闭后用历史消息和Resume恢复 |
| 停止回答 | 用户点击停止 -> `POST /runs/{runId}/stop` -> 等待 WS 或 Event Resume 收到 `run.cancelled` | `runId`、stop 前本地 `lastSeq` | stop 不是关闭 WebSocket；若 stop 前已有正文或用户可见 parts，历史消息会保存 partial assistant |
| 编辑历史 user 消息 | 用户点击编辑 -> `POST /v1/chat/runs(runMode=EDIT_USER, editedMessageId, message)` -> 订阅新 run -> `run.completed` 后重新 `GET /v1/chat/sessions/{sessionId}/messages` | `editedMessageId`、新 user `messageId`、新 assistant `messageId`、`versionInfo` | 旧消息不覆盖；新 user sibling 进入旧 user 的 `versionInfo.variants` |
| 重新生成 assistant | 用户点击重新生成 -> `POST /v1/chat/runs(runMode=REGENERATE_ASSISTANT, regeneratedMessageId)` -> 订阅新 run -> `run.completed` 后重新 `GET /v1/chat/sessions/{sessionId}/messages` | `regeneratedMessageId`、原父 user messageId、新 assistant messageId、`versionInfo` | 复用原 user 节点，新 assistant sibling 进入旧 assistant 的 `versionInfo.variants` |
| 普通意图澄清等待 | 收到 `run.waiting_user(interactionType=INTENT_CLARIFICATION)` 且 `clarificationType` 不是 `AMBIGUOUS_ROUTE` -> 展示澄清 assistant -> `POST /v1/chat/runs(runMode=CONTINUE_INTERACTION, interactionId)` 提交答案、附件和本轮 metadata -> 订阅新 topic | `interactionId`、`assistantMessageId`、新 `runId/streamTopicId`、`expiresAt` | 使用 `NEW_TURN`：每次提交生成新的 user 回答节点，下一轮澄清或最终 Agent 回答生成新的 assistant 节点；后端以 `routeTrigger=clarify_answer` 继续意图服务 |
| 歧义路由候选等待 | 收到 `run.waiting_user(clarificationType=AMBIGUOUS_ROUTE)` -> 展示 `candidateIntents/actions` -> 按 `autoSelectAt` 建立前端定时器 -> 指定候选、到期代选或提交“其他” -> 订阅 run-B topic | run-A `assistantMessageId`、`interactionId`、`autoSelectAt`、run-B `runId/streamTopicId` | 使用 `REUSE_ASSISTANT`：run-A 和 run-B 是不同 run，但复用同一 user/assistant；指定候选或代选跳过 Intent，其他文本/附件重新调用 Intent；页面恢复时通过 stream-status 重建定时器 |
| 拒答路由切换确认 | 收到 `run.waiting_user(interactionType=ROUTE_SWITCH_CONFIRMATION)` -> 按 confirmationStage 展示重新识别提示或存量候选 -> 按 `autoActionAt` 建立前端定时器 -> 人工同意/拒绝，或到期提交 `approved=true` -> 订阅 run-B topic | run-A `assistantMessageId`、`interactionId`、`autoActionAt`、`autoActionType=APPROVE_ROUTE_SWITCH`、run-B `runId/streamTopicId` | 与 AMBIGUOUS_ROUTE 共用等待时长；后端不设定时任务，页面恢复时通过 stream-status 重建定时器；超时与人工同意共用现有切换流程 |
| Relay 问卷等待 | 收到 `run.waiting_user(interactionType=AGENT_CLARIFICATION)` -> 从历史 `AGENT_CLARIFICATION_REQUEST` part 渲染问卷 -> 手动提交答案，或在 `autoActionAt` 到达后提交忽略 -> 订阅 run-B topic | run-A `assistantMessageId`、`interactionId`、`autoActionAt`、run-B `runId/streamTopicId` | run-A 关闭下游连接但保留 ACTIVE Relay Binding；run-B 跳过 Intent，以同一 Relay session 执行 `RESUME + approval-response`，并把结果追加到原 assistant |
| 等待态主动直连 DomainAgent | `POST /v1/chat/runs(runMode=NEXT,targetType=DOMAIN_AGENT,targetId,message,metadata,attachments)` -> 订阅返回的 `streamTopicId` | 当前 `sessionId`、新 `runId`、所选 `targetId` | 优先于意图、Relay 和开放 Interaction；服务端原子取消该会话的 `WAITING/RESPONDING` Interaction，并把新 user 节点挂到等待 assistant 后。仅使用本轮请求参数，不合并旧澄清上下文；真正存在 `RUNNING/CANCELLING` run 时仍返回 active-run 冲突 |
| 选择或切换聚合意图专家 | `POST /v1/chat/runs(targetType=INTENT_EXPERT,targetId,selectedExpert,intentAccessName)` -> 订阅返回的 `streamTopicId` | 父专家ID、名称及专属Intent入口 | active run时返回409且不切换；WAIT时按直连准入取消等待。后续普通轮次省略专家参数，服务端恢复范围并续接ACTIVE子技能或通过同一入口重新意图 |
| Agent 澄清等待 | 收到 `run.waiting_user(interactionType=AGENT_CLARIFICATION)` 或刷新后 `stream-status.waitingUserInput=true` -> 展示 `/messages` 中的 `AGENT_CLARIFICATION_REQUEST` part -> `POST /v1/chat/runs(runMode=CONTINUE_INTERACTION, interactionId)` -> 订阅返回的 `streamTopicId` | `interactionId`、`assistantMessageId`、`runId`、`streamTopicId`、`expiresAt` | 续接不创建新 user 消息；用户答案会作为 `AGENT_CLARIFICATION_RESPONSE` part 追加到同一 assistant，最终 `run.completed.payload.assistantMessageId` 仍是原 assistant；超过 `expiresAt` 后提交会返回 `INTERACTION_EXPIRED` |
| 切换历史版本 | 从当前消息 `versionInfo.variants` 取目标项 -> `GET /messages?leafMessageId={switchLeafMessageId}` 重渲染 -> 后台 `POST /path` 保存选择 | `versionInfo.currentIndex/total`、`switchLeafMessageId`、`currentLeafMessageId` | 先刷新展示路径，不创建 run，不调用 Runtime；`/path` 只负责持久化当前 leaf |
| 从消息新建分支 | `POST /sessions/{sessionId}/branches(sourceMessageId)` -> 选择新 `sessionId` -> `GET /messages`、`GET /stream-status` | `sourceMessageId`、新 `sessionId`、`sourceSessionId/sourceMessageId` | 分支快照消息 `locked=true`，禁用编辑、删除和重新生成 |
| 上传文件并作为附件提问 | `POST /v1/documents(file, sessionId)` -> 等状态 `AVAILABLE` -> `POST /v1/chat/runs(attachments[{documentId}])` | `documentId`、`sessionId`、`attachments[].documentId` | 附件不是消息类型；PROCESSING/FAILED/DELETED 不可作为聊天附件 |
| 选中 DomainAgent 并带文档提问 | `POST /v1/documents(file,metadata.skillId)` -> `POST /v1/chat/runs(targetType=DOMAIN_AGENT,targetId,attachments,metadata)` | `documentId`、`targetId`、`metadata.sceneParam.docList` | 后端绑定 `provider=domain-agent`、`routeSource=front-selected`；metadata 作为业务扩展传给下游，但 `skillId/query/sessionId` 由服务端按绑定和本轮问题覆盖；attachments 独立校验归属和状态，docList 只校验基本结构，不要求二者匹配 |
| 点赞/点踩/取消 | 历史消息中找到 assistant `messageId` -> `POST /messages/{messageId}/feedback`；再次点击已选按钮 -> `DELETE /feedback` | `messageId`、可选 `runId`、`feedback.rating/status` | 历史消息 `feedback` 非空时高亮；取消后返回 `status=CANCELLED`，历史消息再查为 `feedback=null` |
| 会话归档/恢复/删除 | 单个：`POST /archive`、`POST /restore`、`DELETE /sessions/{sessionId}`；批量：`DELETE /sessions` body `sessionIds[]` | `sessionId`、`sessionIds[]` | 删除是软删除；有 active run 时后端会先主动取消 run |
| 文档库管理 | `GET /documents` -> `GET /documents/{documentId}`/`status`/`preview-url`/`download`/`PATCH`/`DELETE` | `documentId`、`cursor`、`status` | 列表默认不返回 DELETED；下载和预览只允许 AVAILABLE |

对于存在多个Intent入口的前端，`intentAccessName`虽然为兼容旧客户端而保持接口可选，但属于前端联调必传字段。
普通`NEXT`、`EDIT_USER`、`REGENERATE_ASSISTANT`、直连DomainAgent、`forceReroute`以及可能重新调用Intent的
Interaction续接，都应显式提交当前页面入口。ACTIVE Binding可能让本轮跳过首次Intent调用，但DomainAgent在
同一Run内拒答时仍会使用本次值；普通模式不会从上一Run或Binding继承。切换入口且希望立即按新范围选路时，
必须同时提交`forceReroute=true`。聚合意图专家例外，其后续轮次使用会话保存的父专家入口。

前端应提交**不带部署前缀的逻辑入口**。后端配置`financeex.intent.request-access-name-prefix`
（环境变量`FINANCEEX_INTENT_REQUEST_ACCESS_NAME_PREFIX`，默认空）仅在Intent出站时拼接：
前缀和入口均trim、保留大小写；`EX_`加`fin`发送`EX_fin`，加`EX_fin`发送`EX_EX_fin`，不会去重。
未传或空白入口仍使用服务端默认入口，不加前缀。该规则同时适用于直连拒答、候选切换拒答、Interaction
重意图及会话恢复的聚合专家入口；重试不会重复累加。128字符限制仍针对原始逻辑入口，不截断出站结果。
偏好记录请求继续提交同一个逻辑入口，偏好分组、Session专家身份及回显值不会改为带前缀值。
修改前缀不会取消已有Binding，只有实际调用Intent时才生效；不改变DomainAgent、Relay或响应侧技能ID解析。

### 逐接口字段矩阵

| 接口 | 请求字段 | 响应字段 | 后续关联 |
| --- | --- | --- | --- |
| `POST /chat/sessions` | Body：`title` 会话标题，可空；`channel` 来源渠道，可空 | `ChatSessionDto` 全字段 | 使用 `sessionId` 作为会话路由和后续 run 入参 |
| `GET /chat/sessions` | Query：`appId/appScope/title/channel` 可选；`appScope=MAIN_SITE`只查主站；`limit`页大小；`cursor`上一页游标 | `items[]`、`nextCursor`；item带首条assistant摘要、`lastRunStatus`及`activeRunId/activeStreamTopicId` | MAIN_SITE不能同时传appId；后续页沿用全部过滤条件 |
| `GET /chat/sessions/page` | Query：`appId/appScope/keyword/channel`可选；`curPage`默认1；`pageSize`默认20 | `items[]`、`curPage`、`pageSize`、`totalRows`、`totalPages`；item带首条assistant正文、metadata、`lastRunStatus/lastRunSkillId`及`activeRunId/activeStreamTopicId` | keyword搜索标题及已持久化问答；旧title非空返回400；搜索超时返回503 |
| `GET /chat/sessions/{sessionId}` | Path：`sessionId` | `ChatSessionDto` | 只拿元数据，不返回历史和流状态 |
| `POST /chat/sessions/{sessionId}/read` | Path：`sessionId`；Body：`readThroughSeq` 必填且不小于 0 | 更新后的 `ChatSessionDto` | 历史消息或实时终态实际展示后提交；服务端不允许回退或越过最新水位 |
| `GET /chat/sessions/{sessionId}/messages` | Path：`sessionId`；Query：`leafMessageId` 可选，`cursor` 为上一页游标，`limit` | `ChatMessagePageDto.items[]`、`nextCursor`；item 可能带 `versionInfo`，并原样返回 `metadataJson` 字符串 | 首页取最近消息；后续页 prepend。cursor 固定首次 leaf，损坏、跨会话或 leaf 不匹配返回400 |
| `GET /chat/sessions/{sessionId}/messages/operations` | Path：`sessionId`；Query与messages相同，不接受目标tenantId/userId | 同messages；关联数据按数据库中的目标会话归属读取 | Jalor运营授权；跨归属、只读；DELETED拒绝，不标记已读 |
| `GET /chat/sessions/{sessionId}/messages/tree` | Path：`sessionId` | `ChatMessageTreeDto`：`sessionId`、`currentLeafMessageId`、`rootMessageIds[]`、`mapping` | 读取完整可见消息树；不返回 hidden system 或下游工具原始节点 |
| `GET /chat/sessions/{sessionId}/messages/{messageId}/variants` | Path：`sessionId`、`messageId` | `ChatMessageDto[]` | 查询完整候选内容和排障；普通聊天页优先使用 `/messages` 的 `versionInfo` |
| `POST /chat/sessions/{sessionId}/path` | Path：`sessionId`；Body：`leafMessageId` | `ChatSessionDto` | 持久化当前 active leaf；UI 切换可先用 `/messages?leafMessageId=` 刷新，不必阻塞等待该接口 |
| `POST /chat/sessions/{sessionId}/branches` | Path：源 `sessionId`；Body：`sourceMessageId`、`title` 可选 | 新分支 `ChatSessionDto` | 使用返回的新 `sessionId` 进入分支会话 |
| `POST /chat/sessions/{sessionId}`（兼容`PATCH`） | Path：`sessionId`；Body：`title` | `ChatSessionDto` | 更新左侧列表标题 |
| `POST /chat/sessions/{sessionId}/archive` | Path：`sessionId` | `ChatSessionDto(status=ARCHIVED)` | 可从普通列表隐藏；恢复用 restore |
| `POST /chat/sessions/{sessionId}/restore` | Path：`sessionId` | `ChatSessionDto(status=ACTIVE)` | 恢复后可继续发 run |
| `DELETE /chat/sessions/{sessionId}` | Path：`sessionId` | `ChatSessionDto(status=DELETED)` | 删除后清理本地当前会话状态和订阅 |
| `DELETE /chat/sessions` | Body：`sessionIds[]` | `deletedCount`、`items[]` | 批量删除成功后从列表移除这些 session |
| `POST /v1/chat/runs` | Body：`commandId`、`sessionId`、`conversationId`、`message`、`runMode`、`channel`、消息树、Interaction、附件和路由字段；多入口前端每次显式传当前`intentAccessName` | `runId`、`sessionId`、`userMessageId`、`firstSeq`、`createdAt`、`streamTopicId` | 移动端统一传 `channel=mobile`；切换普通入口并立即重新选路时同时传`forceReroute=true` |
| `POST /v1/chat/runs/{sourceRunId}/switch-domain-agent` | Path：当前或历史source Run；Body：可信user `messageId`、目标`skillId`、`selectedIntent`、当前`intentAccessName`及本轮可选metadata | replacement Run的标准`ChatRunStartDto` | 服务端先停止A再创建B；入口不参与首次直连，但供B拒答重意图使用；成功后改订阅B的topic，偏好接口提交相同入口 |
| `POST /v1/chat/runs/{runId}/stop` | Path：运行态传 `activeRunId`，等待态传 `waitingSourceRunId`；Header：可选 Cookie | 原有 run 字段，以及可选 `interactionId/interactionStatus/interactionCancelledAt/effectiveRunId` | 运行态用 Event Resume 补齐 `run.cancelled`；等待态不新增事件，stop 后重新查询 `stream-status` |
| `GET /chat/sessions/{sessionId}/events/resume` | Path：`sessionId`；Query：`afterSeq` | SSE data：`ConversationTurnStreamDto` | 补会话缺失事件；`ConversationTurnStreamDto.payload.encodedItem.data` 中的 ChatEvent 更新本地 `lastSeq` |
| `GET /chat/runs/{runId}/events/resume` | Path：`runId`；Query：`afterSeq` | SSE data：`ConversationTurnStreamDto`；普通active run持续到终态，DomainAgent异步run在`run.async_running`边界结束且不发送done | 新页签/跨设备恢复active run首选；异步回调完成后可再次调用以补发完成通知和终态 |
| `GET /chat/sessions/{sessionId}/stream-status` | Path：`sessionId` | `ChatStreamStatusDto` | 判断active run、stop按钮、恢复起点及`ASYNC_RUNNING`后台任务阶段 |
| `POST /chat/messages/{messageId}/feedback` | Path：`messageId`；Body：`runId`、`rating`、`reasonCode`、`commentText`、`metadata` | `MessageFeedbackDto(status=ACTIVE)` | 更新历史消息按钮高亮 |
| `DELETE /chat/messages/{messageId}/feedback` | Path：`messageId`；Query：`runId` 可选 | `MessageFeedbackDto(status=CANCELLED)` | 取消按钮高亮 |
| `POST /chat/messages/{messageId}/share` | Path：assistant `messageId`；Body：`title`、`expiresAt` 可选 | `ChatShareDto(status=ACTIVE)` | 用 `shareId` 拼接分享页路由 |
| `POST /chat/shares` | Body：`sessionId`、`messageIds[]` 必填；`title`、`expiresAt` 可选 | `ChatShareDto(scope=SELECTED_MESSAGES)` | 只保存明确选择且位于同一分支的消息 |
| `GET /chat/shares/{shareId}` | Path：`shareId` | 单轮返回 `question/answer/parts`；多消息增加 `messages[]` | 登录后访问；过期/撤销返回稳定错误码 |
| `DELETE /chat/shares/{shareId}` | Path：`shareId` | `ChatShareDto(status=REVOKED)` | 默认仅创建者可撤销 |
| `GET /chat/shares` | Query：`curPage`、`pageSize`，默认20、最大100 | `ChatSharePageDto` | 只返回分享元数据，不加载固定快照 |
| `POST /documents` | multipart：`file`；`sessionId` 可选 | `UploadedDocumentDto` | 用返回 `id` 作为 `attachments[].documentId` |
| `GET /documents` | Query：`sessionId` 可选，`limit`，`cursor` | `DocumentLibraryPageDto.items[]`、`nextCursor` | 文档选择器和最近文档列表 |
| `GET /documents/{documentId}` | Path：`documentId` | `UploadedDocumentDto` | 详情弹窗 |
| `PATCH /documents/{documentId}` | Path：`documentId`；Body：`originalName`、`metadataJson` | `UploadedDocumentDto` | 更新文档展示 |
| `DELETE /documents/{documentId}` | Path：`documentId` | `UploadedDocumentDto(status=DELETED)` | 从选择器移除，不再允许作为附件 |
| `GET /documents/{documentId}/status` | Path：`documentId` | `documentId`、`status`、`tokenSize` | 轮询处理状态或展示失败 |
| `GET /documents/{documentId}/preview-url` | Path：`documentId` | `documentId`、`accessUrl`、`accessType`、`expiresAt` | 前端打开后端受控预览/下载地址 |
| `GET /documents/{documentId}/download` | Path：`documentId` | 二进制流 | 浏览器下载或预览 |

### 会话接口

| 接口 | 使用场景 | 入参 | 出参 | 注意事项 |
| --- | --- | --- | --- | --- |
| `POST /v1/chat/sessions` | 用户点击“新建会话”时显式创建。 | JSON body：`title/channel/appId/appName` 均可选。 | `ChatSessionDto`：包含 `appId/appName`。 | `appName` 不能脱离 `appId`；前端不传租户和用户。 |
| `GET /v1/chat/sessions/apps` | 初始化会话分类栏。 | Query：`channel` 可选。 | `ChatSessionAppListDto`：`items[].appId/appName`。 | PC与移动端默认均省略channel，返回全部渠道分类；显式传入仅按创建来源筛选。 |
| `GET /v1/chat/sessions` | 左侧会话列表游标分页加载。 | Query：`appId/appScope/title/channel`可选；主站使用`appScope=MAIN_SITE`；`limit`默认20；`cursor`可选。 | `ChatSessionPageDto`：`items[]`、`nextCursor`；每项含首条assistant摘要、`lastRunStatus`及`activeRunId/activeStreamTopicId`。 | 可直接恢复列表订阅；完整恢复和WAIT详情仍查stream-status。 |
| `GET /v1/chat/sessions/page` | 左侧会话列表页码分页加载。 | Query：`appId/appScope/keyword/channel`可选；`curPage`默认1；`pageSize`默认20，最大200。 | `ChatSessionNumberPageDto`：`items[]`、`curPage`、`pageSize`、`totalRows`、`totalPages`；每项含`lastRunStatus/lastRunSkillId`及`activeRunId/activeStreamTopicId`。 | keyword按标题、user问题和assistant回答搜索；建议300ms防抖；不返回`DELETED`会话。 |
| `GET /v1/chat/sessions/{sessionId}` | 只需要会话元数据时使用。 | Path：`sessionId`。 | `ChatSessionDto`。 | 会校验当前用户是否拥有该会话。 |
| `POST /v1/chat/sessions/{sessionId}/read` | 最新历史消息或实时 assistant 终态已经展示。 | Path：`sessionId`；JSON body：`readThroughSeq` 必填、最小为 0。 | 更新后的 `ChatSessionDto`。 | 提交列表/详情中观察到的 `latestMessageSeq`，或实时 `run.completed/run.waiting_user` 的 sequence；不会更新会话 `updatedAt`。 |
| `GET /v1/chat/sessions/{sessionId}/messages` | 历史消息路径回看。 | Path：`sessionId`；Query：`leafMessageId` 可选，`limit` 默认 50，`cursor` 为上一页返回值。 | `ChatMessagePageDto`：`items[]`、`nextCursor`。 | 首页返回路径最近一页；后续页读取更早消息并 prepend。cursor 固定首次 leaf，后续可调整 limit。 |
| `GET /v1/chat/sessions/{sessionId}/messages/operations` | 运营跨归属历史回看。 | 同messages，不提交目标归属。 | 同`ChatMessagePageDto`。 | 仅Jalor独立授权可用；ACTIVE/ARCHIVED可读，DELETED拒绝；不合并分支。 |
| `GET /v1/chat/sessions/{sessionId}/messages/tree` | 复杂前端读取完整消息树，或联调排查版本关系。 | Path：`sessionId`。 | `ChatMessageTreeDto`。 | 只读接口；不改变当前路径，不创建 run；mapping 只包含业务可见 user/assistant 消息。 |
| `GET /v1/chat/sessions/{sessionId}/messages/{messageId}/variants` | 切换编辑/重新生成后的候选版本。 | Path：`sessionId`、`messageId`。 | `ChatMessageDto[]`。 | 返回同父节点、同角色的 sibling 版本。 |
| `POST /v1/chat/sessions/{sessionId}/path` | 用户选择某个历史版本作为当前路径。 | Path：`sessionId`；JSON body：`leafMessageId`。 | `ChatSessionDto`。 | 只切换 `currentLeafMessageId`，不创建 run。 |
| `POST /v1/chat/sessions/{sessionId}/branches` | 从某条消息新建只读历史快照分支。 | Path：来源 `sessionId`；JSON body：`sourceMessageId` 必填，`title` 可选。 | 新分支 `ChatSessionDto`。 | 复制 root 到来源消息路径；快照消息 locked，不可编辑/重新生成。 |
| `POST /v1/chat/sessions/{sessionId}`（兼容`PATCH`） | 用户重命名会话。 | Path：`sessionId`；JSON body：`title`。 | `ChatSessionDto`。 | `title` 为空时保留原值。 |
| `POST /v1/chat/sessions/{sessionId}/archive` | 用户归档会话。 | Path：`sessionId`。 | `ChatSessionDto`。 | 归档通常用于列表隐藏，不删除历史。 |
| `POST /v1/chat/sessions/{sessionId}/restore` | 用户恢复归档会话。 | Path：`sessionId`。 | `ChatSessionDto`。 | 恢复后可重新出现在普通会话列表。 |
| `DELETE /v1/chat/sessions/{sessionId}` | 用户删除会话。 | Path：`sessionId`。 | `ChatSessionDto`，`status=DELETED`。 | 软删除，不物理删除历史事实数据；如果会话存在 active run，后端会先主动取消 run，再删除会话。 |
| `DELETE /v1/chat/sessions` | 用户批量删除会话。 | JSON body：`sessionIds[]`。 | `BatchDeleteChatSessionsDto`：`deletedCount`、`items[]`。 | all-or-nothing；任意会话不存在或不属于当前用户时整体失败，不做部分删除；运行中的会话会先取消 run。 |

删除接口成功后，前端可以立即从列表和聊天区移除该会话，并主动 unsubscribe 该会话当前 topic。
如果删除前 WebSocket 仍在订阅，随后收到该 run 的 `run.cancelled` 或 `done` 可直接忽略。

### Run 与流式接口

| 接口 | 使用场景 | 入参 | 出参 | 注意事项 |
| --- | --- | --- | --- | --- |
| `POST /v1/chat/runs` | 唯一任务提交入口，创建后台 run 或续接 Interaction。 | JSON body：可选 `channel`，最大64字符。 | `ChatRunStartDto`：`runId`、`sessionId`、`userMessageId`、`firstSeq`、`createdAt`、`streamTopicId`。 | PC/mobile请求可分别传web/mobile；自动建会话时保存，未传或空白默认web。已有会话允许跨端续聊，不比较或改写原channel。 |
| `POST /v1/chat/intent-candidates` | 用户主动查看某条user消息的Intent候选技能。 | JSON body：`messageId`必填，trim后最大64字符。 | 候选裸数组；每项为`intentId/accessName/skillId/intentName/confidence`。 | 仅允许当前用户的user消息；`accessName`保留下游原值，`skillId`只移除一次服务端通用前缀。不缓存候选；本机容量满返回`429/INTENT_CANDIDATES_BUSY`，上游失败返回502，HTTP响应超时重试耗尽返回504。前端收到BUSY后应延迟重试。 |
| `POST /v1/chat/intent-preference-corrections` | 用户勾选“记录我的偏好”后独立保存所选意图。 | `selectionType=INTENT_CANDIDATE`时提交`sourceMessageId + selectedIntent`；`AMBIGUOUS_ROUTE`时提交`interactionId`；两者均可提交`intentAccessName`。 | `204 No Content`。 | 必须先等待对应Run成功受理，再异步调用本接口。偏好失败返回`503/INTENT_PREFERENCE_UNAVAILABLE`，不得取消当前Run；可独立重试。 |
| `POST /v1/chat/runs/{runId}/stop` | 用户停止运行中的回答，或取消当前会话的等待输入。 | Path：运行态传 `activeRunId`；等待态传 `waitingSourceRunId`。 | `ChatRunStopDto`：原有字段，以及 `waitingUserInput`、`interactionId`、`interactionStatus`、`interactionCancelledAt`、`effectiveRunId`。 | 幂等；停止语义不是关闭 WebSocket。等待态历史 run-A 不改写为 `CANCELLED`。 |
| `GET /v1/chat/sessions/{sessionId}/events/resume` | 断线、刷新、复制页签后补齐整个会话缺失 event。 | Path：`sessionId`；Query：`afterSeq` 默认 0。 | `text/event-stream`，data 为 `ConversationTurnStreamDto`。 | 使用本地已处理最大 `sequence` 作为 `afterSeq`；只处理 `stream-item` 中的 `encodedItem.data`。 |
| `GET /v1/chat/runs/{runId}/events/resume` | 跨页签、跨浏览器或跨电脑续接当前正在输出的 active run。 | Path：`runId`；Query：`afterSeq` 默认 0。 | `text/event-stream`，data 为 `ConversationTurnStreamDto`。 | 页面初始化恢复 active run 时，统一使用 `activeRunFirstSeq - 1` 作为 `afterSeq`；该连接会先补发历史事件，再持续输出 live 事件直到 run 终态，并以 `done` 闭合。live source 异常时当前 tail 会结束且不会自动轮询数据库，前端应使用已处理的最大 `sequence` 重新请求。 |
| `GET /v1/chat/sessions/{sessionId}/stream-status` | 判断是否存在 active run、是否可停止、从哪里恢复、是否等待用户澄清输入，以及当前会话绑定的 DomainAgent/Runtime 摘要。 | Path：`sessionId`。 | `ChatStreamStatusDto`：`latestSeq`、`activeRunId`、`activeStreamTopicId`、`activeRunFirstSeq`、`activeRunLastSeq`、`cancellable`、`waitingUserInput`、`waitingSourceRunId`、`interactionId`、`interactionType`、`assistantMessageId`、`expiresAt`、`autoSelectAt`、`autoSelectTimeoutMs`、`autoActionAt`、`autoActionTimeoutMs`、`autoActionType`、`bindingProvider`、`bindingTargetType`、`bindingTargetId`、`bindingIntentCode`、`bindingIntentName`、`bindingRouteSource`、`bindingUpdatedAt`、`bindingAgentMode`、`selectedExpert`。 | `latestSeq` 是服务端事实源最新位置，不是客户端已消费位置；等待态 stop 必须使用服务端返回的 `waitingSourceRunId`。Interaction 默认 24h 过期，且必须长于已配置的前端自动动作等待时间。 |
| `POST /v1/chat/messages/{messageId}/feedback` | 用户对完整 assistant 消息点赞、点踩或切换反馈。 | Path：`messageId`；JSON body：`runId` 可选，`rating=LIKE/DISLIKE`，`reasonCode` 可选，`commentText` 可选，`metadata` 可选。 | `MessageFeedbackDto`：`feedbackId`、`messageId`、`runId`、`rating`、`status=ACTIVE`、`reasonCode`、`commentText`、`metadata`、`createdAt`、`updatedAt`。 | 同一用户同一消息最多一条当前反馈；重复提交表示修改当前反馈。 |
| `DELETE /v1/chat/messages/{messageId}/feedback` | 用户取消已点赞或已点踩状态。 | Path：`messageId`；Query：`runId` 可选。 | `MessageFeedbackDto`：`status=CANCELLED`。 | 幂等；没有历史反馈时也返回取消成功。历史消息中的 `feedback` 会返回 `null`。 |

同一会话同一时间只允许一个 active run。若发送时已有 `RUNNING/CANCELLING` run，
`POST /v1/chat/runs` 会返回 HTTP 409，错误码 `ACTIVE_RUN_EXISTS`。前端应保持“生成中/停止”
按钮状态，先调用 stop 或等待终态后再允许同一会话再次发送。

偏好接口及意图反馈沿用现有`selectedIntent.intentId`，不新增前端字段；模糊候选的偏好ID由持久化Interaction恢复。
后端将该ID作为可选`userPreferenceCorrections[].preferenceIntentId`发送给Intent，新选择没有ID时清空旧ID。
原有请求校验保持不变，旧记录不回填；偏好ID不作为可信路由身份。多意图history的分号ID也由后端组装，
前端无需拼接。完整规则见[Intent协议](intent/intent.md#21-顶层字段)。

### WebSocket 控制消息

| 消息 | 使用场景 | 入参 | 出参 | 注意事项 |
| --- | --- | --- | --- | --- |
| `connect` | WebSocket 打开后声明连接状态。 | `id`、`type=connect`、`presence=foreground/background`。 | `reply(connect)`，含 `connectionId`。 | 用户身份来自握手入口的后端上下文，不通过消息体传入。 |
| `subscribe` | 订阅某个 run 的实时输出。 | `id`、`type=subscribe`、`topicId`、`afterSeq`。 | `reply(subscribe)`，随后收到 `message` envelope。 | `topicId` 必须来自 `/v1/chat/runs` 或 `stream-status.activeStreamTopicId`。 |
| `unsubscribe` | 不再关注某个 run topic。 | `id`、`type=unsubscribe`、`topicId`。 | `reply(unsubscribe)`。 | 切换会话不一定要断开 WebSocket，可以只取消旧 topic。 |
| `presence` | 页面前后台切换。 | `id`、`type=presence`、`state=foreground/background`。 | `reply(presence)`。 | 只作为在线状态和资源治理信号，不影响 run 生命周期。 |

### 文档接口

| 接口 | 使用场景 | 入参 | 出参 | 注意事项 |
| --- | --- | --- | --- | --- |
| `POST /v1/documents` | 上传本地文件到文档库。 | multipart：`file` 必填，`sessionId` 可选，`metadata` 可选 JSON 字符串；Header 可带标准 `Cookie`。 | `UploadedDocumentDto`。 | 存储方式只由后端 `financeex.storage.provider=local/huawei-s3/api-store` 决定。api-store 模式下从 `metadata.skillId` 读取并透传给下游；只要 `metadata` 显式包含 `skillId` 字段就会发送，包括 `{"skillId":""}`；只有 `financeex.storage.api-store.forward-cookie=true` 时入口 Cookie 才会作为下游 upload HTTP header 透传。 |
| `GET /v1/documents` | 文档库列表或最近文档选择器。 | Query：`sessionId` 可选，`limit` 默认 20，`cursor` 可选。 | `DocumentLibraryPageDto`：`items[]`、`nextCursor`。 | 默认不返回 `DELETED` 文档。 |
| `GET /v1/documents/{documentId}` | 查询文档详情。 | Path：`documentId`。 | `UploadedDocumentDto`。 | 可查看 `AVAILABLE/PROCESSING/FAILED` 等非删除状态。 |
| `PATCH /v1/documents/{documentId}` | 修改展示文件名或扩展元数据。 | Path：`documentId`；JSON body：`originalName`、`metadataJson`。 | `UploadedDocumentDto`。 | 空字段表示保留原值。 |
| `DELETE /v1/documents/{documentId}` | 软删除文档。 | Path：`documentId`。 | `UploadedDocumentDto`。 | 删除后不能再作为聊天附件。 |
| `GET /v1/documents/{documentId}/status` | 查询解析状态或失败原因扩展信息。 | Path：`documentId`。 | `DocumentStatusDto`：`documentId`、`status`、`tokenSize`。 | `PROCESSING/FAILED` 可查状态，但不能下载、预览或作为聊天附件。 |
| `GET /v1/documents/{documentId}/preview-url` | 获取后端受控预览地址。 | Path：`documentId`。 | `DocumentAccessDto`。 | 当前返回后端 download 地址；provider 未启用 download 时返回 `DOCUMENT_CONTENT_MANAGED_BY_PROVIDER`。 |
| `GET /v1/documents/{documentId}/download` | 下载文档原始内容。 | Path：`documentId`。 | 二进制流，带 `Content-Disposition`。 | 只允许 `AVAILABLE` 文档下载；provider 未启用 download 时返回 `DOCUMENT_CONTENT_MANAGED_BY_PROVIDER`。 |

### 逐接口最小入参示例

下面是每个对外入口的最小可用入参。复杂场景请继续参考后续章节中的完整 curl 和 JSON body。

| 接口 | 最小入参示例 |
| --- | --- |
| `POST /v1/chat/sessions` | Body：`{"title":"资金分析","channel":"web","appId":"fund-app","appName":"资金助手"}`；四个字段都可省略，但 `appName` 不能单独出现。 |
| `GET /v1/chat/sessions/apps` | 两端默认不传channel；只查看某一创建来源时才增加`?channel=mobile`等筛选。 |
| `GET /v1/chat/sessions` | Query：`?appScope=MAIN_SITE&title=利润&limit=20&cursor=cursor_xxx`；也可使用具体`appId`，同一cursor不得切换过滤条件。 |
| `GET /v1/chat/sessions/page` | Query：`?appScope=MAIN_SITE&keyword=利润&curPage=1&pageSize=20`；省略`appScope/appId`时查询全量。 |
| `GET /v1/chat/sessions/{sessionId}` | Path：`session_xxx`。 |
| `POST /v1/chat/sessions/{sessionId}/read` | Body：`{"readThroughSeq":63252}`；使用已经实际展示的会话水位或实时终态 sequence。 |
| `GET /v1/chat/sessions/{sessionId}/messages` | Query：`?limit=50`；查看指定版本路径时传 `?leafMessageId=msg_xxx&limit=50`。 |
| `GET /v1/chat/sessions/{sessionId}/messages/operations` | Query：`?limit=50`；指定路径及翻页与messages相同；仅经运营授权网关调用。 |
| `GET /v1/chat/sessions/{sessionId}/messages/tree` | Path：`session_xxx`。 |
| `GET /v1/chat/sessions/{sessionId}/messages/{messageId}/variants` | Path：`session_xxx`、`msg_xxx`。 |
| `POST /v1/chat/sessions/{sessionId}/path` | Body：`{"leafMessageId":"msg_leaf_xxx"}`。 |
| `POST /v1/chat/sessions/{sessionId}/branches` | Body：`{"sourceMessageId":"msg_xxx","title":"费用分析分支"}`。 |
| `POST /v1/chat/sessions/{sessionId}`（兼容`PATCH`） | Body：`{"title":"新的会话标题"}`。 |
| `POST /v1/chat/sessions/{sessionId}/archive` | Path：`session_xxx`；无 body。 |
| `POST /v1/chat/sessions/{sessionId}/restore` | Path：`session_xxx`；无 body。 |
| `DELETE /v1/chat/sessions/{sessionId}` | Path：`session_xxx`；无 body。 |
| `DELETE /v1/chat/sessions` | Body：`{"sessionIds":["session_a","session_b"]}`。 |
| `POST /v1/chat/runs` 普通提问 | PC 已有会话：`{"sessionId":"session_xxx","runMode":"NEXT","message":"帮我分析一下费用趋势"}`。移动端自动建会话：`{"runMode":"NEXT","message":"分析资金趋势","channel":"mobile"}`。 |
| `POST /v1/chat/runs` 用户主动纠正路由 | Body：`{"sessionId":"session_xxx","runMode":"NEXT","message":"重新判断应该由哪个技能处理","forceReroute":true,"metadata":{"lastIntentRejectReason":{"lastIntent":"旧意图","domainRejectMessage":"用户主动重新选择"}}}`；`forceReroute` 为非必填，只有用户主动要求重新路由时传 `true`。 |
| `POST /v1/chat/runs` 显式 DomainAgent | Body：`{"sessionId":"session_xxx","runMode":"NEXT","message":"查询支付成功率","targetType":"DOMAIN_AGENT","targetId":"skill_xxx","selectedIntent":{"intentId":"payment_success","intentName":"支付成功率"},"metadata":{}}`；`selectedIntent` 可整体省略。 |
| `POST /v1/chat/runs` 固定 Relay 专家 | Body：`{"sessionId":"session_xxx","runMode":"NEXT","message":"分析当前经营情况","targetType":"DOMAIN_EXPERT","targetId":"financial-analysis","selectedIntent":{"intentId":"finance_analysis","intentName":"经营分析专家"},"metadata":{}}`；`targetId` 直接作为 Relay `chat_expert.roleName`。 |
| `POST /v1/chat/runs` 聚合意图专家 | Body：`{"sessionId":"session_xxx","runMode":"NEXT","message":"分析本期税务风险","targetType":"INTENT_EXPERT","targetId":"tax-expert","selectedExpert":{"expertId":"tax-expert","expertName":"税务专家"},"intentAccessName":"tax_expert_entry","metadata":{}}`；后续轮次无需重传专家字段。 |
| `POST /v1/chat/runs` 编辑 user | Body：`{"sessionId":"session_xxx","runMode":"EDIT_USER","editedMessageId":"msg_user_old","message":"新的问题"}`。 |
| `POST /v1/chat/runs` 重新生成 assistant | Body：`{"sessionId":"session_xxx","runMode":"REGENERATE_ASSISTANT","regeneratedMessageId":"msg_assistant_old"}`。 |
| `POST /v1/chat/runs` 续接 Interaction | 普通澄清：`{"sessionId":"session_xxx","runMode":"CONTINUE_INTERACTION","interactionId":"interaction_xxx","questionnaireAnswers":{"问题":"答案"}}`。Relay 问卷必须使用 `{"label":{"问题":"答案"}}` 或 `{"ignore":true}`，详见后文。 |
| `POST /v1/chat/runs/{sourceRunId}/switch-domain-agent` | Body：`{"messageId":"msg_user_xxx","skillId":"skill_b","selectedIntent":{"intentId":"intent_b","intentName":"候选技能B"},"metadata":{},"intentAccessName":"finance_pc_entry"}`。 |
| `POST /v1/chat/runs/{runId}/stop` | Path：`run_xxx`；无 body。 |
| `GET /v1/chat/sessions/{sessionId}/events/resume` | Query：`?afterSeq=12000`；首次补齐可传 `?afterSeq=0`。 |
| `GET /v1/chat/runs/{runId}/events/resume` | Query：`?afterSeq={activeRunFirstSeq - 1}`。 |
| `GET /v1/chat/sessions/{sessionId}/stream-status` | Path：`session_xxx`。 |
| `POST /v1/chat/messages/{messageId}/feedback` | Body：`{"runId":"run_xxx","rating":"DISLIKE","reasonCode":"INACCURATE","commentText":"金额不准确"}`。 |
| `DELETE /v1/chat/messages/{messageId}/feedback` | Query：`?runId=run_xxx`；`runId` 可选。 |
| `POST /v1/chat/messages/{messageId}/share` | Body：`{"title":"报销流程答复","expiresAt":"2026-06-30T10:00:00Z"}`；两个字段都可省略。 |
| `POST /v1/chat/shares` | Body：`{"sessionId":"session_xxx","messageIds":["msg_user_1","msg_assistant_2"]}`。 |
| `GET /v1/chat/shares/{shareId}` | Path：`share_xxx`。 |
| `POST /v1/chat/shares/{shareId}/deliveries` | Body：`{"provider":"welink","targetAccounts":["u001"],"groupIds":[],"content":"请查看这条问答分享"}`。 |
| `POST /v1/chat/messages/{messageId}/share/deliveries` | Body：`{"provider":"welink","targetAccounts":["u001"],"title":"报销流程答复"}`。 |
| `DELETE /v1/chat/shares/{shareId}` | Path：`share_xxx`；无 body。 |
| `GET /v1/chat/shares` | Query：`?curPage=1&pageSize=20`。 |
| `WS /v1/chat/ws` connect | Message：`{"id":"1","type":"connect","presence":"foreground"}`。 |
| `WS /v1/chat/ws` subscribe | Message：`{"id":"2","type":"subscribe","topicId":"chat-run-run_xxx","afterSeq":12001}`。 |
| `WS /v1/chat/ws` unsubscribe | Message：`{"id":"3","type":"unsubscribe","topicId":"chat-run-run_xxx"}`。 |
| `WS /v1/chat/ws` presence | Message：`{"id":"4","type":"presence","state":"background"}`。 |
| `POST /v1/documents` | multipart：`file=@report.pdf`；可选 `sessionId=session_xxx`、`metadata={"skillId":"skill_xxx"}`。 |
| `GET /v1/documents` | Query：`?sessionId=session_xxx&limit=20&cursor=cursor_xxx`；`sessionId/cursor` 可省略。 |
| `GET /v1/documents/{documentId}` | Path：`doc_xxx`。 |
| `PATCH /v1/documents/{documentId}` | Body：`{"originalName":"费用明细.xlsx","metadataJson":{"tag":"monthly"}}`；两个字段都可选。 |
| `DELETE /v1/documents/{documentId}` | Path：`doc_xxx`；无 body。 |
| `GET /v1/documents/{documentId}/status` | Path：`doc_xxx`。 |
| `GET /v1/documents/{documentId}/preview-url` | Path：`doc_xxx`。 |
| `GET /v1/documents/{documentId}/download` | Path：`doc_xxx`；响应为二进制流。 |

## 公共 DTO 字段

这些字段在多个接口中复用，前端实现时建议按表统一建类型。

### `ChatSessionDto`

| 字段 | 含义 |
| --- | --- |
| `sessionId` | 前端聊天会话 ID，路由参数和列表 key 使用 |
| `tenantId` / `userId` | 服务端身份上下文解析出的归属字段，仅用于调试展示，不要回传 |
| `title` | 会话标题 |
| `status` | `ACTIVE`、`ARCHIVED`、`DELETED` 等会话状态；`DELETED` 会话对列表和详情不可见 |
| `lastRunStatus` | 两个会话列表接口返回最后创建的Run状态，可为`RUNNING/CANCELLING/COMPLETED/WAITING_USER/FAILED/CANCELLED`；无Run、其他接口或批量读取失败时为`null` |
| `lastRunSkillId` | 页码会话列表返回与`lastRunStatus`同一最后Run的最终Runtime调用标识；DomainAgent为技能ID，专家/敏感Relay为规范化accessName，合法NO_MATCH为`NO_MATCH`；普通Relay fallback、无Run、其他接口或批量读取失败时为`null` |
| `activeRunId` | 两个列表中，最后Run为`RUNNING/CANCELLING`时返回同一Run的ID；其余状态、无Run、非列表接口或批量读取失败时为`null`。异步等待仍属于`RUNNING` |
| `activeStreamTopicId` | 上述活动Run对应的WebSocket topic；用于不进入详情也能恢复订阅，不代表订阅已经建立 |
| `channel` | 会话创建来源，例如 `web`、`mobile`、`web-local-test`；跨端续聊不改写，不表示最近使用端 |
| `appId` | 可选、大小写敏感的应用分组键；最大 128 字符，未分组会话为 `null` |
| `appName` | 可选应用展示名称快照；最大 256 字符，创建后不可变，未传为 `null` |
| `currentLeafMessageId` | 当前激活消息树路径的叶子；历史查询默认返回 root 到该 leaf |
| `rootSessionId` | 分支族根会话 ID |
| `branchSourceSessionId` | 当前会话从哪个源会话分支而来，普通会话为空 |
| `branchSourceMessageId` | 当前会话从源会话哪条消息分支而来，普通会话为空 |
| `hasUnread` | 是否存在尚未确认展示的 assistant 消息，等价于 `latestMessageSeq > lastReadSeq` |
| `latestMessageSeq` | 当前会话最新可见 assistant 消息水位；来自已保存消息对应的终态事件 sequence |
| `lastReadSeq` | 前端已确认展示的消息水位；服务端保证单调递增且不超过 `latestMessageSeq` |
| `firstAssistantAnswer` | 会话第一条 assistant 完整回答，仅会话分页列表保证装配；创建、详情、state 等非列表场景可为空 |
| `firstAssistantMetadataJson` | 与`firstAssistantAnswer`来自同一条assistant消息的原始metadata字符串；分页列表保证装配，前端按需`JSON.parse`，非列表场景可为空 |
| `createdAt` / `updatedAt` | 创建和最后更新时间 |

### `BatchDeleteChatSessionsRequest`

| 字段 | 含义 |
| --- | --- |
| `sessionIds` | 待软删除会话 ID 列表；服务端会去重，单次最多处理 100 个。 |

### `BatchDeleteChatSessionsDto`

| 字段 | 含义 |
| --- | --- |
| `deletedCount` | 成功软删除的会话数量。 |
| `items` | 删除后的 `ChatSessionDto[]`，每个状态均为 `DELETED`。 |

### 会话管理请求 DTO

| DTO | 字段 | 含义 |
| --- | --- | --- |
| `CreateChatSessionRequest` | `title` | 新会话标题；为空时后端使用默认标题。 |
| `CreateChatSessionRequest` | `channel` | 会话来源渠道，最大64字符；PC端可省略并默认 `web`，移动端统一传小写 `mobile`。 |
| `CreateChatSessionRequest` | `appId` | 可选稳定分组键；trim 后保存，空字符串按未传处理。 |
| `CreateChatSessionRequest` | `appName` | 可选展示名称快照；不能脱离 `appId` 单独使用。 |
| `UpdateChatSessionRequest` | `title` | 重命名后的会话标题；为空时保留原值。 |
| `SelectChatPathRequest` | `leafMessageId` | 目标 active path 叶子消息 ID；必须属于当前会话。 |
| `CreateChatBranchRequest` | `sourceMessageId` | 从当前会话哪条消息创建只读快照分支。 |
| `CreateChatBranchRequest` | `title` | 新分支会话标题；为空时由后端生成。 |

### `ChatMessageDto`

| 字段 | 含义 |
| --- | --- |
| `messageId` | 完整历史消息 ID |
| `sessionId` | 消息所属会话 ID |
| `parentMessageId` | 消息树父节点 |
| `nodeOrder` | 会话内消息节点创建顺序 |
| `treeDepth` | 消息树深度 |
| `siblingIndex` | 同一父节点下同角色版本序号，用于 `1/3` 版本游标 |
| `role` | `user` 或 `assistant` |
| `content` | 完整消息正文；正常完成保存完整回答，用户主动 stop 且已有正文时保存截至 stop 的 partial 回答；只有卡片/引用/思考等 parts 时可为空字符串 |
| `tokenCount` | token 估算值，可为空 |
| `runId` | 产生该消息的 run ID；分支快照可能为空 |
| `assistantSource` | assistant 消息来源，来自对应 run 的 `runtimeProvider`，典型值为 `relay` 或 `domain-agent`；user 消息、无 runId 或 run 记录缺失时为空 |
| `originType` | `NORMAL` 或 `BRANCH_SNAPSHOT` |
| `locked` | 是否只读；分支快照消息为 `true` |
| `sourceSessionId` / `sourceMessageId` | 分支快照来源 |
| `editedFromMessageId` | 编辑历史 user 消息时的新版本来源 |
| `regeneratedFromMessageId` | 重新生成 assistant 消息时的新版本来源 |
| `metadataJson` | 消息扩展元数据JSON字符串，可为空；前端按需执行`JSON.parse`。新建user消息保存请求边界清理后的`metadata`；assistant消息中的服务端单值字段`skillId`记录当前`message.runId`最后一次实际调用的技能/Intent标识，user消息不会由服务端补写该key |
| `parts` | assistant 消息结构化过程信息，包括思考、工具、进度、agent 调用和 ANSWER 快照；user 消息通常为空数组 |
| `attachments` | 消息关联附件展示快照；通常用于 user 消息回显上传文档，下载/预览仍需调用文档库接口 |
| `feedback` | 当前用户对该 assistant 消息的有效反馈；user 消息或已取消反馈为 `null` |
| `versionInfo` | 同父同角色候选版本摘要；无可切换版本时为 `null` |
| `createdAt` | 消息创建时间 |

### `ChatMessageAttachmentDto`

| 字段 | 含义 |
| --- | --- |
| `attachmentId` | 消息附件引用 ID。 |
| `documentId` | 文档库资产 ID；下载、预览、状态查询继续使用文档库接口鉴权。 |
| `attachmentOrder` | 同一消息内附件展示顺序。 |
| `name` | 附件展示名称快照。 |
| `contentType` | 附件 MIME 类型快照。 |
| `sizeBytes` | 附件大小快照。 |
| `sourceAttachmentId` | 分支复制时的来源附件引用 ID；普通消息为空。 |
| `createdAt` | 附件引用创建时间。 |

### `ChatMessageVersionInfoDto`

| 字段 | 含义 |
| --- | --- |
| `role` | 当前消息角色，通常为 `user` 或 `assistant`。 |
| `currentMessageId` | 当前 active path 中的消息 ID。 |
| `currentIndex` | 当前版本序号，从 1 开始。 |
| `total` | 同父同角色 sibling 版本总数。 |
| `variants` | 轻量候选版本列表，按版本序号排列。 |

### `ChatMessageVersionItemDto`

| 字段 | 含义 |
| --- | --- |
| `messageId` | 候选版本消息 ID。 |
| `index` | 候选版本序号，从 1 开始。 |
| `selected` | 是否为当前 active path 选中的版本。 |
| `switchLeafMessageId` | 切换该版本时应传给 `/messages?leafMessageId=` 和 `/path` 的 leaf。 |
| `locked` | 候选消息是否只读；分支快照通常为 `true`。 |
| `originType` | `NORMAL` 或 `BRANCH_SNAPSHOT`。 |
| `editedFromMessageId` | user 编辑版本来源；非编辑版本为空。 |
| `regeneratedFromMessageId` | assistant 重新生成版本来源；非重生成版本为空。 |
| `createdAt` | 候选消息创建时间。 |

### `ChatMessagePartDto`

| 字段 | 含义 |
| --- | --- |
| `partId` | 消息 part ID。 |
| `messageId` | 所属 assistant 消息 ID。 |
| `runId` | 产生该 part 的 run ID。 |
| `partType` | `ANSWER`、`PROGRESS`、`METADATA`、`AGENT`、`THINKING`、`TOOL`、`RUNTIME_EVENT`。 |
| `sourceType` | 下游原始事件类型，例如 `agent`、`relay-progress`、`tool_call_streaming`。 |
| `contentText` | 可展示文本摘要，例如进度文本、工具输入预览、最终回答正文。 |
| `title` | 前端展示标题，例如“运行进度”“思考过程”“工具调用”。 |
| `status` | 展示状态：`INFO`、`STARTED`、`STREAMING`、`COMPLETED`、`FAILED`、`UNKNOWN`。 |
| `channel` | 展示频道：`answer`、`progress`、`metadata`、`agent`、`thinking`、`tool`、`runtime`。 |
| `displayHint` | 展示建议：`inline`、`collapsible`、`hidden`、`debug`。 |
| `visible` | 是否默认展示；`ANSWER` 和 debug runtime event 默认不展示。 |
| `payload` | 结构化展示载荷，已脱敏和标准化。 |
| `partOrder` | 同一 assistant 消息内的展示顺序。 |
| `createdAt` | part 创建时间。 |

#### 历史移动卡片地址补齐

可选开关 `FINANCEEX_DOMAIN_AGENT_HISTORY_MOBILE_CARD_FALLBACK_ENABLED` 默认 false。
开启后，服务端使用 `financeex.domain-agent.history-mobile-card-urls.<skillId>` 环境映射，
在 messages、messages/tree 和 messages/{messageId}/variants 返回的 assistant Parts 中补齐移动地址。
技能取自该消息的服务端 `metadataJson.skillId`，不取请求参数、不查询当前 Binding、不比较 `cardUrl` 地址。

仅处理 `partType=CARD`、`payload.source=domain-agent` 且 `cardUrl` 为非空白字符串的卡片。
`mobileCardUrl` 缺失、null 或空白时才补齐；已有非空值及错误类型不覆盖。
卡片 `domainAgentId` 缺失/null/空白时按消息技能处理；明确冲突或类型错误时跳过。
无匹配配置、空地址或非法消息 metadata 均保持原响应。没有一个月时间限制，旧消息同样适用。

这是只读展示兜底，不修改原 Parts、Event 或缓存对象，也不影响实时 WS、Resume、分享详情和新旧分享快照。
配置发布后重启实例生效；停用独立开关后原响应恢复，移动端仍须将 `mobileCardUrl` 视为可选字段。
配置方式及 SIT 示例见 [README](../README.md)。本功能不保证外部脚本可访问或移动端渲染兼容。

### `ChatMessageTreeDto`

| 字段 | 含义 |
| --- | --- |
| `sessionId` | 会话 ID。 |
| `currentLeafMessageId` | 当前 active path 叶子消息 ID。 |
| `rootMessageIds` | 根消息 ID 列表，通常是会话第一条 user 消息。 |
| `mapping` | `messageId -> ChatMessageTreeNodeDto` 映射。 |

`ChatMessageTreeNodeDto` 字段：

| 字段 | 含义 |
| --- | --- |
| `id` | 节点 ID，与 `message.messageId` 一致。 |
| `message` | 当前节点的 `ChatMessageDto`，assistant 消息仍包含 `parts` 与 `feedback`。 |
| `parentMessageId` | 父消息 ID；根节点为空。 |
| `children` | 子消息 ID 列表，按会话内创建顺序排列。 |

### `ConversationTurnStreamDto`

WebSocket `message.payload` 和 Event Resume SSE `data` 都使用同一个 turn stream 结构：

| 字段 | 含义 |
| --- | --- |
| `type` | 固定为 `conversation-turn-stream`。 |
| `payload.type` | `stream-item`、`heartbeat` 或 `done`。 |
| `payload.conversationId` | 当前会话 ID，等于 ChatService `sessionId`。 |
| `payload.turnId` | 当前 run ID，等于 ChatService `runId`。 |
| `payload.streamItemId` | stream-item 稳定标识，首版由事件 `sequence` 派生。 |
| `payload.serverTimestampMs` | 服务端生成该片段的毫秒时间戳。 |
| `payload.encodedItem.encoding` | 当前固定为 `chat-event-json-v1`。 |
| `payload.encodedItem.event` | ChatService 标准事件类型，例如 `message.delta`。 |
| `payload.encodedItem.data` | 真正的 `ChatEventDto`，只有 `payload.type=stream-item` 时存在。 |
| `payload.lastSeq` | heartbeat/done 看到的最新事件 seq；不代表新的事件。 |
| `payload.terminalEventType` | done 对应的终态事件类型，例如 `run.completed`。 |

前端只把 `ConversationTurnStreamDto.payload.encodedItem.data` 当聊天事件渲染，并在本地更新 `lastSeq`。`heartbeat` 只更新连接活跃时间，
不要推进 `afterSeq`；`done` 只表示本轮 turn 传输闭合，通常可关闭 loading 或释放 run topic 订阅。

### `ChatEventDto`

| 字段 | 含义 |
| --- | --- |
| `runId` | 事件所属 run |
| `sessionId` | 事件所属会话；前端必须按该字段分发到对应会话面板 |
| `sequence` | 数据库生成的事件恢复游标；WebSocket offset 和 Event Resume `afterSeq` 都使用它 |
| `type` | `run.started`、`message.delta`、`message.snapshot`、`message.completed`、`runtime.progress`、`runtime.metadata`、`runtime.agent`、`runtime.thinking`、`runtime.tool`、`runtime.reference`、`runtime.card`、`runtime.event`、`run.completed`、`run.failed`、`run.cancelled`、`run.recovered` |
| `payload` | 事件载荷；`message.delta` 使用 `payload.delta` 追加文本，`message.snapshot` 使用 `payload.content` 替换当前草稿 |

### `ChatAttachmentDto`

| 字段 | 含义 |
| --- | --- |
| `documentId` | 文档上传或文档库选择后得到的文档 ID；这是聊天附件唯一可信引用。 |
| `name` | 附件展示名称；前端可传但服务端会按文档库事实源回填。 |
| `contentType` | MIME 类型；前端可传但不作为事实源。 |
| `sizeBytes` | 文件大小，单位字节；前端可传但不作为事实源。 |
| `tokenSize` | 文档解析后的 token 数；可为空。 |
| `source` | 附件来源，例如 `LOCAL_UPLOAD`、`LIBRARY`、`CONNECTOR`。 |

### `ChatRunStartDto`

| 字段 | 含义 |
| --- | --- |
| `runId` | 本轮后台 run 标识；stop、run 级事件恢复、排障使用。 |
| `sessionId` | 本轮 run 所属会话；前端应以服务端返回值为准。 |
| `userMessageId` | 本轮实际关联的user消息ID，启动时即可使用；缺少可信关联的兼容调用可为空。 |
| `firstSeq` | `run.started` 的事件序号；当前页面首次订阅该 run topic 时通常作为 `afterSeq`。 |
| `createdAt` | run 创建时间。 |
| `streamTopicId` | 本轮回答的 WebSocket run topic；必须来自服务端返回，不允许前端拼接或手写。 |

启动响应和`run.started.payload.userMessageId`使用同一份准入消息关联，不需要等待Agent产生正文。
`NEXT`、`EDIT_USER`及普通意图澄清返回本次新建user消息ID；`REGENERATE_ASSISTANT`、候选技能切换、
`AMBIGUOUS_ROUTE`候选或OTHER、Relay问卷及路由确认等复用路径返回原user消息ID。
复用的user消息自身可能仍记录旧runId，前端不得以此否定新Run返回的关联，也不要取最后一条消息推断。

新开始事件的payload示例：

```json
{
  "type": "run.started",
  "payload": {"status": "STARTED", "userMessageId": "msg_user_xxx"}
}
```

前端优先保存启动响应中的`runId → userMessageId`。使用`afterSeq=firstSeq`订阅通常不会重放开始事件；
刷新后仅在Resume游标覆盖`run.started`时才能从该事件恢复ID，任意增量Resume并不保证包含它。
旧事件不回填字段，旧版本及缺少关联的响应允许字段缺失或为null；此时保持既有历史查询方式，不阻断事件消费。
FULL和no-store均保留新开始事件中的关联；本次不扩展`stream-status`，也不新增事件或改变sequence。

### `ChatRunStopDto`

| 字段 | 含义 |
| --- | --- |
| `runId` | 被停止的 run 标识。 |
| `sessionId` | run 所属会话。 |
| `status` | stop 后 run 状态，通常为 `CANCELLED`；已终态 run 会幂等返回当前状态。 |
| `latestSeq` | 服务端事实源中该 run 或会话当前最新事件序号；不是当前页签已消费游标。 |
| `stoppedAt` | stop 完成或幂等响应时间。 |
| `messageReady` | stop 后是否已经固化出可反馈的 assistant 消息。 |
| `assistantMessageId` | `messageReady=true` 时返回，表示 partial assistant 消息 ID。 |
| `feedbackTargetMessageId` | `messageReady=true` 时返回，前端点赞/点踩使用该 ID。 |
| `waitingUserInput` | stop 完成后是否仍在等待输入；当前成功取消等待时固定为 `false`。 |
| `interactionId` | 等待态 stop 实际定位到的 Interaction。普通运行态 stop 时为空。 |
| `interactionStatus` | stop 后 Interaction 状态；成功取消时为 `CANCELLED`。 |
| `interactionCancelledAt` | Interaction 的服务端取消时间。 |
| `effectiveRunId` | run-A 正在切换到 continuation run-B 时，实际被停止的 run-B；否则为空。 |

### `ChatStreamStatusDto`

| 字段 | 含义 |
| --- | --- |
| `sessionId` | 被查询的会话 ID。 |
| `latestSeq` | 当前会话已落库的最大事件序号。 |
| `activeRunId` | 仍在运行或取消中的 run；无 active run 时为空。 |
| `activeRunStatus` | active run 状态，例如 `RUNNING`、`CANCELLING`。 |
| `activeStreamTopicId` | active run 的 WebSocket topic；当前页重连时可用。 |
| `activeRunFirstSeq` | active run 首个事件序号；跨页签/跨电脑恢复时使用 `activeRunFirstSeq - 1`。 |
| `activeRunLastSeq` | active run 最近一个已持久化事件序号。 |
| `cancellable` | 当前 active run 是否允许调用 stop。 |
| `waitingUserInput` | 当前会话是否停在等待用户交互输入状态。 |
| `waitingSourceRunId` | 当前等待请求的来源 run-A；取消等待时必须将该值作为 stop 路径中的 `runId`。 |
| `interactionId` | 等待态返回待续接请求 ID；active run 是 `REUSE_ASSISTANT` continuation 时继续返回，用于刷新后关联 run-B。 |
| `interactionType` | 等待或 active continuation 的交互类型，例如 `INTENT_CLARIFICATION`、`AGENT_CLARIFICATION`、`ROUTE_SWITCH_CONFIRMATION`。 |
| `assistantMessageId` | 等待卡片挂载的 assistant 消息 ID；`REUSE_ASSISTANT` 的 run-B active 期间继续返回，前端据此把 Resume 事件追加到原 assistant。普通 run 和 `NEW_TURN` Intent 澄清为空。 |
| `expiresAt` | Interaction 过期时间；为空表示不过期。 |
| `autoSelectAt` | `AMBIGUOUS_ROUTE` 前端提交代为选择的服务端截止时间；其他 Interaction 为 `null`。 |
| `autoSelectTimeoutMs` | `AMBIGUOUS_ROUTE` 前端建议等待毫秒数；其他 Interaction 为 `null`。 |
| `autoActionAt` | Relay 问卷前端提交自动动作的绝对截止时间；未配置时为 `null`。 |
| `autoActionTimeoutMs` | Relay 问卷前端建议等待毫秒数；未配置时为 `null`。 |
| `autoActionType` | 当前固定为 `IGNORE_QUESTIONNAIRE`；未配置时为 `null`。 |
| `bindingProvider` | 当前会话绑定 provider，例如 `domain-agent` 或 `relay`。 |
| `bindingTargetType` / `bindingTargetId` | 当前有效ACTIVE绑定的目标类型和ID；DomainAgent返回技能ID，Relay专家（包括Intent命中）返回`DOMAIN_EXPERT`及roleName。 |
| `bindingIntentCode` / `bindingIntentName` | 当前绑定对应的意图编码和名称；无意图来源时为空。 |
| `bindingRouteSource` | 绑定来源，例如 `front-selected`、`intent-agent`、`use-case-library`。 |
| `bindingUpdatedAt` | 当前绑定最近更新时间。 |
| `bindingAgentMode` | 当前 active DomainAgent binding 的 Agent 模式记录；Relay、未设置或当前无 active DomainAgent 时为 `null`。 |
| `activeRunPhase` | DomainAgent后台任务等待时为`ASYNC_RUNNING`；普通运行态为空。此阶段`activeRunStatus`仍为`RUNNING`。 |
| `asyncExpiresAt` | DomainAgent后台任务等待截止时间；超时由服务端收口为`run.failed(code=DOMAIN_AGENT_ASYNC_TIMEOUT)`。 |
| `selectedExpert` | 当前聚合意图父专家，包含`expertId/expertName/intentAccessName`；未选择或已显式切换到普通目标时为`null`。 |

Intent命中Relay专家后，Binding默认正常完成仍保持ACTIVE。服务端`non-sticky-role-names`名单内角色完成后转为RESUMABLE，不再回显为当前ACTIVE技能，聚合专家范围不受影响；具体见下文“指定Relay技能不持续绑定”。`stream-status`相关字段示例（非完整响应）：

```json
{
  "activeRunId": null,
  "activeRunStatus": null,
  "bindingProvider": "relay",
  "bindingTargetType": "DOMAIN_EXPERT",
  "bindingTargetId": "financial-analysis",
  "bindingIntentCode": "finance_analysis",
  "bindingIntentName": "经营分析专家",
  "bindingRouteSource": "intent-agent"
}
```

没有活动Run不代表没有Binding。下一轮未显式换目标时优先续接专家；需要重新意图时传现有
`forceReroute=true`。Binding尚未建立、已取消或不可路由时不返回有效绑定摘要；旧Binding缺失的
意图摘要不额外查询补齐。`bindingTargetId`是roleName，不保证等于assistant记录的实际`skillId`。
此变更不新增WebSocket选择事件，Intent命中的专家不会被标记为前端手动选择。

### `MessageFeedbackDto`

| 字段 | 含义 |
| --- | --- |
| `feedbackId` | 反馈记录 ID。 |
| `messageId` | 被反馈的 assistant 消息 ID。 |
| `runId` | 反馈关联 run，可为空；传入时必须与消息属于同一会话。 |
| `rating` | `LIKE` 或 `DISLIKE`；取消后可能保留最后一次评级，仅用于审计展示。 |
| `status` | `ACTIVE` 表示当前反馈有效；`CANCELLED` 表示已取消。 |
| `reasonCode` | 可选结构化原因编码，例如 `INACCURATE`、`UNHELPFUL`。 |
| `commentText` | 可选用户反馈文本；历史消息也会返回当前 ACTIVE 反馈的该字段。 |
| `metadata` | 反馈扩展诊断对象；未提供时返回空对象 `{}`，无需前端再次解析。 |
| `createdAt` / `updatedAt` | 创建和最后更新时间。 |

### `MessageFeedbackRequest`

| 字段 | 含义 |
| --- | --- |
| `runId` | 可选 run ID；存在时服务端校验它与消息属于同一会话。 |
| `rating` | 必填反馈评级，取值 `LIKE` 或 `DISLIKE`。 |
| `reasonCode` | 可选结构化原因编码，例如 `INACCURATE`、`UNHELPFUL`；具体枚举可由前端产品定义。 |
| `commentText` | 可选用户补充说明。 |
| `metadata` | 可选前端诊断扩展，例如 `clientTraceId`；不要放 Cookie、token 等敏感信息。 |

### `UploadedDocumentDto`

| 字段 | 含义 |
| --- | --- |
| `id` | 文档库资产 ID；聊天附件使用 `attachments[].documentId` 引用它 |
| `tenantId` | 文档所属租户 |
| `userId` | 文档所属用户 |
| `sessionId` | 文档关联会话，可为空 |
| `originalName` | 展示文件名 |
| `contentType` | MIME 类型 |
| `sizeBytes` | 文件大小 |
| `status` | `AVAILABLE`、`PROCESSING`、`FAILED`、`DELETED`；只有 `AVAILABLE` 可下载、预览和作为聊天附件 |
| `source` | 来源，例如 `LOCAL_UPLOAD`、`LIBRARY`、`CONNECTOR`、`EDM_UPLOAD`、`S3_UPLOAD` |
| `bucket` | 存储位置字段；local/huawei-s3 表示对象存储 bucket，api-store 固定为 `api-store` |
| `objectKey` | 存储稳定定位符；local/huawei-s3 表示对象 key，api-store 可为下游 `docId` 或 `api-store-url:{sha256(url)}` |
| `metadataJson` | JSON object/null；存储扩展元数据。api-store 文档的 `providerDocument` 是组装 DomainAgent `sceneParam.docList` 的事实源。数据库内部仍以 JSON 字符串保存，但响应会解析成对象返回 |
| `tokenSize` | 解析后 token 数，可为空 |
| `createdAt` / `updatedAt` | 创建和更新时间 |

### 文档访问 DTO

| DTO | 字段 | 含义 |
| --- | --- | --- |
| `DocumentLibraryPageDto` | `items` | 当前页 `UploadedDocumentDto[]`。 |
| `DocumentLibraryPageDto` | `nextCursor` | 下一页游标；为空表示没有更多数据。 |
| `DocumentStatusDto` | `documentId` | 被查询状态的文档 ID。 |
| `DocumentStatusDto` | `status` | 文档处理状态，例如 `AVAILABLE`、`PROCESSING`、`FAILED`、`DELETED`。 |
| `DocumentStatusDto` | `tokenSize` | 文档解析后的 token 数，可为空。 |
| `DocumentAccessDto` | `documentId` | 被访问的文档 ID。 |
| `DocumentAccessDto` | `accessUrl` | 后端受控预览或下载地址。 |
| `DocumentAccessDto` | `accessType` | 访问方式，当前为 `BACKEND_STREAM`。 |
| `DocumentAccessDto` | `expiresAt` | 访问地址过期时间；后端受控流当前可为空。 |
| `UpdateDocumentRequest` | `originalName` | 新展示文件名；为空时保留原值。 |
| `UpdateDocumentRequest` | `metadataJson` | 新扩展元数据 JSON 字符串；为空时保留原值。注意这是写入请求字段，和响应里的结构化 `metadataJson` 不同。 |

## 协议边界

### 短期记忆字段

短期记忆由 ChatService 根据当前会话消息路径组装，前端不提交历史 `messages`，也不在 metadata 中维护
上下文窗口。功能关闭时，下游请求保持原格式；功能开启时，ChatService 只在普通 Relay
`user-message.messages` 或 DomainAgent 请求根节点 `messages` 中增加受轮次和 Token 预算限制的历史。
当前用户输入继续使用 `content/query`，不会重复进入 `messages`。历史数组中的assistant使用服务端保存的
单值`skillId`，同轮user使用当前active path直接子assistant的相同标识；存量消息或普通fallback没有可信
标识时省略该字段。该字段由ChatService组装，前端metadata不能覆盖。

Intent 的短期上下文不是公开请求字段。它只在领域拒答、用户纠偏及其后续澄清中，以
`domainSessionMessages` 附加到服务端生成的最近 route history；普通首次意图、普通澄清、Relay 问卷、
stop 和其他控制请求不携带该字段。冻结快照只保存在 Interaction 私有上下文，不会出现在 ChatEvent、
历史 Parts、RouteMemory 事实或前端响应中。

前端只需要理解 FinanceEXChatService 对外协议：

```text
POST /v1/chat/runs
 -> 创建后台 run，拿到 runId/sessionId/firstSeq/streamTopicId
WS /v1/chat/ws
 -> connect / subscribe(streamTopicId, afterSeq)
GET /v1/chat/runs/{activeRunId}/events/resume?afterSeq=resumeSeq
 -> active run 恢复时补发当前 run 已生成事件，并接续 live 事件直到终态
POST /v1/chat/runs/{runId}/stop
 -> 停止本轮回答
```

`streamTopicId` 是 ChatService 的 run 级订阅 topic，不是 Relay 的会话 ID。后端内部 `AgentRuntime.query` 固定通过出站 Relay WebSocket 执行，但这个内部实现不改变前端协议。

如果 `POST /v1/chat/runs`、`POST /v1/chat/runs/{runId}/stop` 或 `POST /v1/documents` 请求携带标准 `Cookie` 头，后端会在入口捕获一次，并只把它透传给可信下游：Relay WebSocket、DomainAgent chat/cancel、DomainAgent技能配置查询，以及配置了 `forward-cookie=true` 的 api-store 文档上传。该 Cookie 不会出现在请求 body、multipart form、metadata、事件、历史消息、文档元数据或前端响应中。

DomainAgent chat、绑定续接和 stop 会统一发送后端配置的标准 `Referer` 请求头。该值来自 `FINANCEEX_DOMAIN_AGENT_REFERER`，未配置或为空时回退到 `FINANCEEX_DOMAIN_AGENT_BASE_URL`；前端无需也不能通过 metadata 或 Cookie 覆盖，Referer 配置值不会进入下游 body、ChatEvent 或历史数据。

集成服务鉴权请求头由后端 `AuthHeaderProviderRegistry` 统一注入，前端不需要传 Sgov token，也不要在请求体中放服务鉴权信息。当前可配置接入的 serviceCode 包括 `welink-share`、`intent-service` 和 `use-case-library`；Relay Runtime、DomainAgent、技能配置查询和文档存储 adapter 默认不走该集成服务鉴权层。技能配置查询使用独立 Provider 防腐接口，默认HTTP实现只透传当前run入口Cookie；前端无需提供配置查询参数，也不得把Cookie放入metadata。

DomainAgent 技能配置可能要求 assistant 历史使用占位投影。该策略不增加任何前端请求字段或 ChatEvent 字段：

- WebSocket 仍实时返回完整业务 ChatEvent，事件 JSON 格式不变；
- Event Resume 只返回已持久化的 Intent、路由、WAIT、拒答、确认和 run 终态，不补发业务内容 Event；
- 历史消息中的 assistant `content` 返回服务端配置的占位文案；
- 历史 `parts` 不包含真实回答、思考、工具、引用或普通卡片，只保留完成 WAIT 流程所需的控制 Parts；
- 分享和反馈仍引用原 assistant messageId，但分享内容同样是占位投影；
- 业务 Event 的 sequence 可能不会出现在事件表，前端不得把 sequence 缺口视为丢包；
- `stream-status.latestSeq` 只表示最新持久化位置。页面未提前订阅或断线期间遗漏的业务内容不可恢复。

因此前端无需识别策略字段，但必须在创建 run 后立即订阅 `streamTopicId`。在占位策略可能生效的环境中，
不能承诺通过刷新页面、Event Resume 或历史消息恢复完整回答；Resume 只负责恢复控制状态和终态。

## 推荐前端流程

```mermaid
sequenceDiagram
    autonumber
    participant UI as "Frontend"
    participant API as "FinanceEXChatService"
    participant WS as "WebSocket"

    UI->>API: "POST /v1/chat/runs"
    API->>API: "服务端后台启动 run 并内部调用 DomainAgent 或 Runtime"
    API-->>UI: "runId, sessionId, firstSeq, streamTopicId"
    UI->>WS: "connect"
    WS-->>UI: "reply(connect)"
    UI->>WS: "subscribe(streamTopicId, afterSeq=firstSeq)"
    WS-->>UI: "reply(subscribe)"
    WS-->>UI: "message(delta/completed/run.completed)"

    opt "当前页面短暂断线后恢复新建 run"
        UI->>API: "GET /sessions/{sessionId}/events/resume?afterSeq=lastSeq"
        API-->>UI: "补发缺失事件"
        UI->>WS: "重新 subscribe(streamTopicId, afterSeq=lastSeq)"
    end

    opt "新页签、新浏览器或跨电脑打开同一会话"
        UI->>API: "GET /sessions/{sessionId}/stream-status"
        API-->>UI: "activeRunId, activeRunFirstSeq, activeStreamTopicId"
        UI->>UI: "不要先 replay 本地未完成 run 缓存"
        UI->>API: "GET /runs/{activeRunId}/events/resume?afterSeq=activeRunFirstSeq-1"
        API-->>UI: "补发当前 run 已生成事件，并持续 tail live 到 run 终态"
    end

    opt "用户点击停止"
        UI->>API: "POST /v1/chat/runs/{runId}/stop"
        API-->>UI: "status=CANCELLED"
        WS-->>UI: "message(run.cancelled)"
    end
```

注意：上图里的 WebSocket 只负责订阅 `streamTopicId` 对应的 ChatEvent。后台 run 的执行由 `POST /v1/chat/runs` 在服务端启动，WebSocket `subscribe` 不会触发 DomainAgent 或 Runtime query。

### Intent目标、DomainAgent绑定与切换

- 意图服务完成 `ROUTE_SINGLE` 后会先推送 `runtime.progress(payload.sourceType=intent-result)`。其中 `intentId` 是原始意图编码，`skillId` 是后端完成可选通用前缀归一化后的可信 `accessName`；普通 DomainAgent 目标还会返回相同值的 `targetId`：
  ```json
  {
    "source": "intent-agent",
    "sourceType": "intent-result",
    "routeAction": "ROUTE_SINGLE",
    "intentId": "4e455fe219e64920bc5f0628ea0c6ed5",
    "intentName": "知识问答",
    "skillId": "cccaaadfsfsfsf",
    "targetProvider": "domain-agent",
    "targetId": "cccaaadfsfsfsf"
  }
  ```
- 意图技术或协议失败重试耗尽后也会先返回 `intent-result`。默认 Relay 兜底示例：
  ```json
  {
    "source": "intent-agent",
    "sourceType": "intent-result",
    "routeAction": "DEGRADED",
    "failureStrategy": "RELAY_FALLBACK",
    "targetProvider": "relay"
  }
  ```
- 后端配置 `FAIL_RUN` 时，事件顺序为 `run.started -> intent-start -> intent-result -> run.failed`，不会调用 Relay/DomainAgent，也不会生成 assistant 历史消息。`intent-result` 和终态示例：
  ```json
  {
    "source": "intent-agent",
    "sourceType": "intent-result",
    "routeAction": "DEGRADED",
    "failureStrategy": "FAIL_RUN",
    "targetProvider": "none",
    "suggestedAction": "SELECT_DOMAIN_AGENT"
  }
  ```
  ```json
  {
    "code": "INTENT_ROUTING_FAILED",
    "message": "暂时无法自动识别合适的技能，请手动选择技能后重试",
    "source": "intent-agent",
    "failureStrategy": "FAIL_RUN",
    "suggestedAction": "SELECT_DOMAIN_AGENT",
    "retryable": true
  }
  ```
  前端可展示技能选择入口，用户选中后重新调用 `/v1/chat/runs`，传 `targetType=DOMAIN_AGENT,targetId=<skillId>`。
- 前端手动选择领域 Agent 时，调用 `/v1/chat/runs` 传 `targetType=DOMAIN_AGENT,targetId=...`。后端会把该会话绑定到目标 DomainAgent，`stream-status` 中可通过 `bindingProvider/bindingTargetId/bindingRouteSource` 查看当前绑定。
- 未传target时，后端优先续接当前ACTIVE DomainAgent或Relay专家Binding。Relay Delegate回答正常完成后把Binding改为`RESUMABLE`，因此下次提交问题仍调用用例库或意图服务；再次进入 Relay 时只恢复 Profile、`appMode` 和 `roleName` 都匹配的 session。意图服务 `ROUTE_SINGLE.items[0].accessName` 先移除一次可选通用前缀；归一化值若精确命中后端敏感信息配置则进入 Relay Delegate，否则命中专家前缀时移除该前缀并把剩余后缀作为 Relay Domain Expert 的动态 `roleName`，均未命中才作为 `DomainAgentId/skillId`。前端直接选择同名 DomainAgent不会触发该转换。

- 敏感信息和 Domain Expert 的公开 `intent-result` 都保留原始 `routeAction=ROUTE_SINGLE`、`intentId/intentName/skillId`，但返回 `routeType=AGENT_RUNTIME,targetProvider=relay`，不返回 DomainAgent `targetId`。敏感信息使用普通 Delegate `user-message`并共享 Delegate Binding；专家使用动态 `roleName` 和独立 Profile。前端不需要提交 Runtime Profile、`appMode` 或 `roleName`。敏感信息 run 仍逐帧接收 `message.delta/message.snapshot`及必要的会话状态和问卷卡片，但不会收到 Relay thinking、progress、agent、tool、reference、普通 card 或未知过程事件；这些过程事件也不支持 Resume。下一轮普通 Delegate 不继承该过滤模式。
- DomainAgent 下游 body 以 `metadata` 为业务扩展，但 `skillId/query/sessionId` 由后端按当前绑定和本轮问题强制写入，前端传同名字段也不会覆盖。
- 意图服务上下文由后端 RouteMemory 维护：首次路由传 `routeTrigger=first_turn`；最新 Relay/no_match route 的来源 run 正常完成时传 `fallback_followup`；DomainAgent 拒答重路由传 `domain_reject` 和本次拒答摘要；提交意图澄清后传 `clarify_answer`；前端 `forceReroute=true` 由后端转换为用户纠正触发原因。目标 binding 成功后、调用 Runtime 前即异步记录 `ROUTE`，所以后续任务失败、取消或拒答仍会保留本次路由；但 `routeSource=front-selected` 只作为路由事实保存，不进入发送给 IntentAgent 的 history，也不占用 TopK，前端无需为直选结果提供意图名称。`user-confirmed` 和 `intent-agent` 路由仍进入 history；已有 binding 的普通追问和 Agent Interaction 续接不新增 route。只有 `ROUTE_MULTI/NO_MATCH/RELAY_FALLBACK` 的 Delegate route 保存为 `intent=no_match,intentCode=relay` 并在正常完成后影响下一轮 trigger；敏感信息 Delegate保留原始 `ROUTE_SINGLE` 意图，不视为 no-match fallback。手动 Agent 拒答后的候选在默认确认模式下要等用户确认并成功绑定后才记录；开启拒答自动切换后则在新 Binding 生效、调用候选 Runtime 前记录。RouteMemory 始终 best-effort，不阻断 `/v1/chat/runs`。
- DomainAgent 流式返回 `type=agent.refusal,code=FN-EX-CAHT-BIZ-DAG-001` 后，后端立即终止旧 Agent 流。`recoverable/refusalRecoverable` 仅保留拒答信息，不决定是否弹窗。自动路由来源按原流程以 `routeTrigger=domain_reject` 重新调用 intent-agent；受保护来源先等待用户同意，确认后才重新识别。若意图返回澄清，后续每轮请求使用 `routeTrigger=clarify_answer` 并继续携带本次拒答摘要；普通澄清不携带该字段。旧拒答编码和单独的 `reasonCode` 不再触发重路由。
- 如果当前绑定来自意图或用例库，后端自动切换到新 DomainAgent；合法 `NO_MATCH/ROUTE_MULTI` 或失败策略为 `RELAY_FALLBACK` 时执行 Relay。后端直接采用本次 Intent 结果，返回当前或曾拒答技能时仍会重新调用，并由 `max-reroutes` 防止无界循环。若当前绑定来源为 `front-selected/user-confirmed`，默认会先返回 `run.waiting_user`，消息 parts 包含 `DOMAIN_AGENT_REFUSAL` 和 `ROUTE_SWITCH_CONFIRMATION_REQUEST`；新卡片标记 `confirmationStage=BEFORE_INTENT`，不含尚未产生的 `candidate*` 字段。同意后使用原问题直接调用 Intent，不经过 ACTIVE Binding 或用例库；确认响应及 Intent 结果分别提交并 ACK 后才进入下一阶段。拒绝后保留原绑定，不调用 Intent、用例库或新技能。确认调用需要附件时，前端必须在本次 `approved=true` 请求中重新提交完整 `attachments`；后端不继承 run-A 附件，也不改写原 user 消息附件。等待事件返回 `autoActionAt/autoActionTimeoutMs/autoActionType=APPROVE_ROUTE_SWITCH`，并与 AMBIGUOUS_ROUTE 共用默认30秒配置；到期后前端提交现有 `approved=true` 请求。一次同意只授权一次识别及后续可执行目标，即使仍命中原技能也可执行；新技能再次拒答需重新确认，重路由次数不因新建 Run 重置。Intent 澄清/模糊候选延续未消费授权，选出目标后不再重复确认。部署配置 `financeex.domain-agent.refusal-auto-switch-enabled=true` 后，手动来源拒答时也会原子取消旧 Binding，并直接调用重意图得到的 DomainAgent 或 Relay，不生成路由切换 Interaction。意图本身要求澄清时仍进入 `INTENT_CLARIFICATION`。等待确认阶段不生成 `ANSWER`，最终回答、拒答与确认过程复用同一个 assistantMessageId。

前端统一使用原有“同意重新识别／拒绝”确认，不根据 `refusalRecoverable` 展示原技能重试选项。
已保存的确认仍提交原 `approved=true/false`；已撤销的 `RETRY_CURRENT` 在 claim 前返回400，不消耗等待状态。

仅上传文件而未输入文字时，确认重新意图仍需在本次请求携带原文件的 `documentId`，无需重新上传。
Intent 的 `query` 使用 `[用户上传文件] 文件名1，文件名2`；后续目标为 Relay Delegate 或专家时，
服务端也会在其普通问答 `content` 为空白时，用本次可信文档名称补齐上述文本。
Relay 已有文字时不追加、不 trim；DomainAgent 的 `query` 仍保留原问题，文件继续通过原 metadata 链路传递。
该 Relay 规则同样适用于普通提问、绑定直连、候选切换及 NEW/RESUME，不修改前端请求字段、历史正文或消息事件。
确认未带附件、仅有业务 metadata 文件信息或没有有效文件名时，不自动补文件名，也不恢复上一轮附件。

同一 Run 内发生拒答重意图时，发送给 Intent 的 `history` 排除本 Run 的全部中间路由，数据库过滤发生在
TopK 前，内存中的本轮路由也不会补回。之前 Run（包括 Ask User 或澄清续跑的来源 Run）的记录仍保留，
不按相同问题文本或技能名称去重。`routeTrigger=domain_reject`、本次拒答原因和澄清链继续传递。
这只是下游 Intent 上下文过滤：前端仍收到原有的技能命中、拒答、重路由事件，历史 Parts 和路由事实不删除，
无需改变请求参数、WebSocket 或 Resume 处理；下一次独立问答仍可能使用前一 Run 的路由历史。

新确认流程仍提交 `CONTINUE_INTERACTION + interactionId + approved`。普通模式使用本次请求的
`intentAccessName`（缺失回退默认），聚合专家使用发问时保存且准入锁内校验一致的入口；
专家范围已变化时不能继续旧确认。metadata和附件仅来自本次显式提交，私有拒答状态不公开。
新Interaction没有候选名称，不访问不存在的候选字段；统一使用“重新识别”提示。
存量无 `confirmationStage` 的候选卡片继续原处理；未知阶段不能当作旧卡片提交。
发布需避免新Interaction被不支持该阶段的旧实例处理。Run-B中的Intent仍可读取Run-A的路由历史。
新确认链在接管或替换Binding后失败时取消本次确认，不恢复引用旧Binding归属的WAITING；
尚未接管时仍沿用可重试等待。收到失败后读取stream-status校准，不自动重发旧确认。

路由切换等待事件的关键字段示例：

```json
{
  "type": "run.waiting_user",
  "payload": {
    "interactionType": "ROUTE_SWITCH_CONFIRMATION",
    "interactionId": "interaction_xxx",
    "assistantMessageId": "msg_xxx",
    "currentProvider": "domain-agent",
    "currentTargetId": "tax-agent",
    "currentRouteSource": "front-selected",
    "confirmationStage": "BEFORE_INTENT",
    "message": "当前技能无法处理该问题，是否重新识别并选择合适技能继续回答？",
    "refusalCode": "FN-EX-CAHT-BIZ-DAG-001",
    "refusalReasonCode": "OUT_OF_DOMAIN",
    "refusalRecoverable": false,
    "originalQuery": "原始用户问题",
    "autoActionAt": "2026-08-05T10:00:30Z",
    "autoActionTimeoutMs": 30000,
    "autoActionType": "APPROVE_ROUTE_SWITCH"
  }
}
```

## 会话接口

创建会话：

```bash
curl -X POST http://localhost:8080/v1/chat/sessions \
  -H 'Content-Type: application/json' \
  -d '{"title":"资金分析","channel":"web","appId":"fund-app","appName":"资金助手"}'
```

响应示例：

```json
{
  "sessionId": "session_xxx",
  "tenantId": "tenant_dev",
  "userId": "user_dev",
  "title": "资金分析",
  "status": "ACTIVE",
  "channel": "web",
  "appId": "fund-app",
  "appName": "资金助手",
  "currentLeafMessageId": null,
  "rootSessionId": "session_xxx",
  "branchSourceSessionId": null,
  "branchSourceMessageId": null,
  "hasUnread": false,
  "latestMessageSeq": 0,
  "lastReadSeq": 0,
  "firstAssistantAnswer": null,
  "firstAssistantMetadataJson": null,
  "createdAt": "2026-05-17T01:00:00Z",
  "updatedAt": "2026-05-17T01:00:00Z"
}
```

前端展示可以使用 `sessionId` 作为会话路由参数，并按 `appId` 分组、用 `appName` 展示分组名称。普通请求不能改写tag；分支会话自动继承，专用promote接口可以清空标签转主站。移动端创建会话时传 `channel=mobile`，PC端省略后默认创建 `web` 会话。租户和用户字段只用于调试展示，不应回传给聊天接口。

同一租户、同一用户的PC与移动端可互相查看并继续会话。已有会话请求仍可分别传`channel=web/mobile`，包括`NEXT`、`EDIT_USER`、`REGENERATE_ASSISTANT`及各类`CONTINUE_INTERACTION`；原`sessionId/channel`、消息路径、Binding和专家范围不会因渠道不同而更换。会话channel只表示创建来源。App Tag、消息与Interaction归属、Session状态和并发保护仍有效，不能同时创建两个活动Run或重复回答同一问卷。

两端默认查询以下三个列表时均省略channel；从旧的`channel=mobile`列表切换到全渠道时，清空cursor并从第一页加载，不能复用旧过滤游标。跨端进入会话后仍通过历史、`stream-status`及已有WS/Resume恢复消息和等待状态。本次没有新增跨端操作广播，需由前端同步调整查询参数；双端身份必须解析为相同`tenantId + ownerUserId`。

初始化分类栏时查询：

```bash
curl "http://localhost:8080/v1/chat/sessions/apps"
```

```json
{
  "items": [
    {
      "appId": "fund-app",
      "appName": "资金助手"
    },
    {
      "appId": "tax-app",
      "appName": null
    }
  ]
}
```

分类按各 `appId` 最近一条非删除会话的活动时间倒序返回；时间相同时按 `appId` 升序。同一 `appId`
只返回一次，`appName` 使用最近更新会话中的非空快照。接口包含 `ACTIVE/ARCHIVED` 会话，排除
`DELETED` 和未设置 `appId` 的主站会话；“全部”和“主站”入口由前端自行增加。PC与移动端默认均省略
`channel`以查询全部渠道；显式增加`channel=mobile`仍只返回移动端创建的会话分类。

查询会话列表，游标分页用于无限滚动：

```bash
curl "http://localhost:8080/v1/chat/sessions?appId=fund-app&title=%E5%88%A9%E6%B6%A6&limit=20"
```

主站会话使用独立范围参数：

```bash
curl "http://localhost:8080/v1/chat/sessions?appScope=MAIN_SITE&limit=20"
```

响应按更新时间倒序返回：

```json
{
  "items": [
    {
      "sessionId": "session_xxx",
      "tenantId": "tenant_dev",
      "userId": "user_dev",
      "title": "财经问答",
      "status": "ACTIVE",
      "lastRunStatus": "RUNNING",
      "lastRunSkillId": null,
      "activeRunId": "run_xxx",
      "activeStreamTopicId": "chat-run-run_xxx",
      "channel": "web",
      "appId": "fund-app",
      "appName": "资金助手",
      "currentLeafMessageId": "msg_002",
      "rootSessionId": "session_xxx",
      "branchSourceSessionId": null,
      "branchSourceMessageId": null,
      "hasUnread": true,
      "latestMessageSeq": 63252,
      "lastReadSeq": 63180,
      "firstAssistantAnswer": "从趋势看，差旅费在三月出现明显上升...",
      "firstAssistantMetadataJson": "{\"finishReason\":\"STOP\"}",
      "createdAt": "2026-05-17T01:00:00Z",
      "updatedAt": "2026-05-17T01:10:00Z"
    }
  ],
  "nextCursor": null
}
```

`title` 最大256字符，服务端 trim 后执行大小写不敏感的包含搜索；空白值等同未传，`%`、`_` 和 `!`
按普通标题字符匹配。`appScope=MAIN_SITE`严格匹配数据库`app_id IS NULL`，不能与具体`appId`同时使用；
省略`appScope/appId`时查询主站和作业系统全量会话。范围、标题与渠道条件取交集，channel精确匹配并区分大小写。
后续游标页必须继续提交相同的`appScope/appId/title/channel`；切换条件时应丢弃旧`cursor`并从第一页重新查询。
无keyword的主站查询继续使用v5游标；既有v2/v3/v4游标继续兼容。`lastRunStatus`按Run创建时间返回最后一轮业务状态；
没有任何Run时为`null`。游标列表不读取最后Run metadata，因此`lastRunSkillId=null`。前端可将
`RUNNING/CANCELLING`视为运行中；`WAITING_USER`表示需要恢复交互，不能当作成功回答。状态为null表示无Run或摘要不可用，不代表任务已完成。

游标列表也支持与页码接口相同范围的统一关键字搜索：

```bash
curl "http://localhost:8080/v1/chat/sessions?keyword=%E5%88%A9%E6%B6%A6&limit=20"
curl "http://localhost:8080/v1/chat/sessions?keyword=%E5%88%A9%E6%B6%A6&limit=20&cursor=<上一页nextCursor>"
```

`keyword`搜索标题和会话内已持久化user/assistant正文，包括旧分支，不读取Parts、附件或metadata作为匹配内容。
它与原`title`参数互斥：两者同时非空返回400；仅title仍只搜索标题。keyword的长度、转义及超时语义与下面页码搜索一致。
keyword请求返回绑定搜索词及`appScope/appId/title/channel`的v6游标；搜索词先trim并规范化大小写。
换词、移除keyword、更换过滤条件或切换title/keyword搜索模式时，清空cursor重新查询，否则有效游标校验返回400；旧v2～v5游标不能直接用于keyword搜索。
游标由服务端生成，前端不自行解析或构造。响应仍为`items/nextCursor`，无总数、命中片段或高亮，列表摘要和活动topic保持不变。
先完成全部后端实例部署，再启用前端keyword请求，避免旧实例忽略新参数或不识别v6游标。

**第三方应用会话转主站（两个列表均适用）**：

各系统继续使用真实appId/appName创建会话，不约定固定临时值：

```json
{
  "message": "查询本月费用",
  "appId": "expense-app",
  "appName": "费用系统"
}
```

以上是`POST /v1/chat/runs`请求。会话、消息正常持久化；“临时”仅指暂不出现在主站列表，不表示
不留存或自动过期。主站列表必须传`appScope=MAIN_SITE`且不传appId；省略应用范围的全应用查询、
按appId筛选及应用分类仍能返回该会话，不构成权限隔离。

用户携sessionId跳转主站后，显式调用以下接口，无需请求体或应用标签：

```bash
curl -X POST http://localhost:8080/v1/chat/sessions/session_xxx/promote
```

接口返回原`ChatSessionDto`，其中appId/appName为null。仅当前租户、当前用户可操作；不存在或已删除
会话被拒绝，已转主站重复调用幂等，归档会话不会自动恢复ACTIVE。原sessionId、历史、Run、Binding、
未读水位及时间不变，运行中、问卷等待或异步等待也可转换。读取详情、历史和Resume不触发转换。

返回关键字段片段如下（完整结构见Swagger的mainSiteSession；不会新增promoted字段）：

```json
{"sessionId":"session_xxx","status":"ACTIVE","channel":"mobile","appId":null,"appName":null}
```

转换成功后，加载原历史、stream-status及现有WS/Resume，清空列表cursor，从第一页刷新主站列表。
后续Run和Interaction请求应省略旧appId/appName；显式携带旧值仍按原一致性校验被拒绝。
原系统按旧appId查询不再命中，其他已有应用会话不会自动转换；不提供反向转换或额外广播。
第三方和主站需解析为相同tenantId及ownerUserId，本接口不转移归属。网关放行并部署所有后端实例后，
前端再接入新接口；本仓库不包含主站跳转及第三方前端实现。

**刷新后恢复列表任务监听（两个列表均适用）**：

1. 从已加载会话收集`activeRunId/activeStreamTopicId`，使用一条WebSocket按topic去重订阅；四个任务对应四个订阅，不是四条连接。列表与详情共用同一订阅，不同时建立重复HTTP Resume。
2. 按Run使用可靠的已消费`afterSeq`；没有游标时使用`0`。会话`latestMessageSeq/lastReadSeq`及服务端最新水位不能替代Run游标。监听游标只表示事件已处理，不表示用户已阅读正文，也不能让详情恢复误跳过尚未渲染的数据。
3. 任务可能在列表查询后、订阅前完成；订阅复用已有历史补发后接实时机制，仍可收到已持久化终态。无游标的补发可能包含正文和Parts事件，不是仅订阅状态，前端可不渲染但需按序处理游标。
4. 收到`run.completed/run.failed/run.cancelled/run.waiting_user`后按实际状态处理并合并刷新列表；旧Run迟到事件不得清除同会话新Run的转圈提示。绿点继续取刷新后的`hasUnread`，后台监听不调用已读接口。
5. 不新增常态轮询；终态、重连、订阅异常时按需合并校准，失败退避。摘要读取失败时保留未知状态，不伪造完成。WebSocket和Redis不是可靠通知队列，不能保证任意故障下实时获知终态。
6. 每连接默认最多8个topic，保留现有限额；超过容量时明确降级为非实时状态，不无限建连接。未加载分页不保证实时提示。异步等待没有正文时继续监听；no-store只恢复已持久化控制事实，不承诺补发业务正文。

列表仍采用原有单次Run批量查询，无逐会话`stream-status`查询。打开详情时保留`stream-status`调用，以恢复Binding、Interaction、自动动作期限及异步阶段；该接口并未被列表取代。
上述列表订阅管理需要前端实现；完整控制帧示例见[WebSocket手册](websocket-response-examples.md#session-list-reconnect)。

查询会话列表，页码分页用于传统分页组件：

```bash
curl "http://localhost:8080/v1/chat/sessions/page?appId=fund-app&keyword=%E5%88%A9%E6%B6%A6&curPage=1&pageSize=20"
```

`keyword` trim后为空表示不搜索，非空时为1到128个Unicode码点，支持单个汉字、英文字母或Emoji；它对会话标题、已持久化user问题和
assistant回答执行大小写不敏感的连续子串匹配，并与`appId/appScope/channel`取交集。`%`、`_`和`!`
按普通字符处理。两种分页均搜索全部已保存分支的正文，不覆盖Parts、附件、metadata及no-store未持久化内容；旧`title`参数仅属于游标接口，
在页码接口提交非空`title`会返回400。建议输入防抖约300毫秒；数据库搜索超过配置预算时返回
`503/SESSION_SEARCH_TIMEOUT`，前端应保留当前列表并提示稍后重试。
单字符可能匹配更多历史内容并增加搜索耗时，仍受上述超时保护。
两种分页的keyword数据库搜索均默认使用2秒只读事务；该期限不是整个HTTP请求期限，不覆盖此前排队及后续摘要查询。

页码分页响应会返回总行数：

```json
{
  "items": [
    {
      "sessionId": "session_xxx",
      "tenantId": "tenant_dev",
      "userId": "user_dev",
      "title": "财经问答",
      "status": "ACTIVE",
      "lastRunStatus": "COMPLETED",
      "lastRunSkillId": "skill_finance_query",
      "activeRunId": null,
      "activeStreamTopicId": null,
      "channel": "web",
      "appId": "fund-app",
      "appName": "资金助手",
      "currentLeafMessageId": "msg_002",
      "rootSessionId": "session_xxx",
      "branchSourceSessionId": null,
      "branchSourceMessageId": null,
      "hasUnread": true,
      "latestMessageSeq": 63252,
      "lastReadSeq": 63180,
      "firstAssistantAnswer": "从趋势看，差旅费在三月出现明显上升...",
      "firstAssistantMetadataJson": "{\"finishReason\":\"STOP\"}",
      "createdAt": "2026-05-17T01:00:00Z",
      "updatedAt": "2026-05-17T01:10:00Z"
    }
  ],
  "curPage": 1,
  "pageSize": 20,
  "totalRows": 42,
  "totalPages": 3
}
```

选择会话后推荐按职责分别查询会话元数据、历史消息和流状态：

```bash
curl "http://localhost:8080/v1/chat/sessions/session_xxx"
curl "http://localhost:8080/v1/chat/sessions/session_xxx/messages?limit=50"
curl "http://localhost:8080/v1/chat/sessions/session_xxx/stream-status"
```

会话详情只返回元数据：

```json
{
  "sessionId": "session_xxx",
  "tenantId": "tenant_dev",
  "userId": "user_dev",
  "title": "财经问答",
  "status": "ACTIVE",
  "channel": "web",
  "currentLeafMessageId": "msg_002",
  "rootSessionId": "session_xxx",
  "branchSourceSessionId": null,
  "branchSourceMessageId": null,
  "hasUnread": true,
  "latestMessageSeq": 63252,
  "lastReadSeq": 63180,
  "firstAssistantAnswer": null,
  "firstAssistantMetadataJson": null,
  "createdAt": "2026-05-17T01:00:00Z",
  "updatedAt": "2026-05-17T01:10:00Z"
}
```

最新历史消息渲染完成后，使用打开会话时观察到的水位标记已读：

```bash
curl -X POST "http://localhost:8080/v1/chat/sessions/session_xxx/read" \
  -H 'Content-Type: application/json' \
  -d '{"readThroughSeq":63252}'
```

服务端执行 `lastReadSeq=max(lastReadSeq,min(readThroughSeq,latestMessageSeq))`。如果加载期间又产生了 `sequence=63260` 的新回答，提交 `63252` 后仍返回 `hasUnread=true`；前端不得为了清红点临时重查最新水位后直接提交尚未展示的值。

单独分页查询历史消息：

```bash
curl "http://localhost:8080/v1/chat/sessions/session_xxx/messages?limit=50"

# 查询某个历史版本 leaf 的路径
curl "http://localhost:8080/v1/chat/sessions/session_xxx/messages?leafMessageId=msg_older_leaf&limit=50"

# 使用第一页返回的nextCursor读取紧邻的更早一页；leafMessageId可省略
curl "http://localhost:8080/v1/chat/sessions/session_xxx/messages?cursor=opaque_cursor&limit=50"
```

第一页是所选路径最近的 `limit` 条；每页内部按 root 到 leaf 方向正序返回。收到下一页后应将
`items` 整页 prepend 到已有消息列表，而不是 append。`nextCursor` 固定第一页实际使用的 leaf，
所以翻页过程中即使会话收到新消息或切换 current leaf，旧 cursor 仍沿原路径读取。后续页允许调整
`limit`；若同时携带 `leafMessageId`，它必须与 cursor 固定的 leaf 一致。损坏、跨会话、起点不存在或
leaf 不匹配均返回 `400 BAD_REQUEST`。

**运营历史分页（独立授权）：**

```http
GET /v1/chat/sessions/session_xxx/messages/operations?limit=50
GET /v1/chat/sessions/session_xxx/messages/operations?leafMessageId=msg_older_leaf&limit=50
GET /v1/chat/sessions/session_xxx/messages/operations?cursor=opaque_cursor&limit=50
```

- 只新增此历史分页入口，不新增运营会话列表或详情。可跨租户、跨用户读取ACTIVE/ARCHIVED；
  会话不存在或DELETED沿用`400 BAD_REQUEST`。原messages的归属限制不变。
- 默认50条、最多200条；非正数回退50、超过200按200处理，与原messages一致。
  不传leaf读当前路径，指定leaf读对应分支，不合并全部分支；空历史返回空`items`。
- 响应使用下方相同的`ChatMessagePageDto`，包括Parts、附件快照、版本、普通反馈、assistant来源、
  意图反馈及启用的移动卡片地址补齐。所有关联读取使用数据库中的目标归属，不接受目标tenantId/userId。
- 不自动调用已读、path、分享等写接口；本次授权不放开WS、Resume、附件下载或其他会话接口。
  读取不修改未读水位、Run、Binding或消息路径。
- **发布前必须配置Jalor对该GET路径的独立运营授权，并阻断绕过网关的访问。**
  不可让普通聊天用户的通配规则放行；当前`PermissionChecker`不是运营权限校验。
  后端保留操作者身份解析，日志只记录操作者、目标归属及sessionId，不记录正文或凭据。
- 相比原messages多一次Session主键查询，其余分页与批量装配复用，不新增COUNT或逐消息查询。
  网关授权和目标库性能仍需部署环境验收，不作为普通聊天页替代入口。

上述历史分页（含运营入口）、tree和variants的消息顶层均提供可空`channel`，表示首次创建消息的请求端侧。
与Session创建来源、Part展示channel不同；旧数据未知时为null，不由前端推测为web。
新提问、编辑及普通Intent澄清的新user/assistant记录当前请求值；重新生成和候选纠偏只标记新assistant。
问卷、候选确认、拒答重试及异步更新复用消息时保留原来源，即使本次从另一端发起。
候选切换接口增加可选channel，未传或空白默认web；其余Run入口继续使用原顶层channel。
不改变WS、Resume或分享格式，详见[消息来源口径](message-channel.md)。

响应示例：

```json
{
  "items": [
    {
      "messageId": "msg_001",
      "sessionId": "session_xxx",
      "parentMessageId": null,
      "nodeOrder": 1,
      "treeDepth": 0,
      "siblingIndex": 1,
      "role": "user",
      "channel": "mobile",
      "content": "帮我分析一下这个费用趋势",
      "tokenCount": null,
      "runId": "run_xxx",
      "originType": "NORMAL",
      "locked": false,
      "sourceSessionId": null,
      "sourceMessageId": null,
      "editedFromMessageId": null,
      "regeneratedFromMessageId": null,
      "parts": [],
      "attachments": [
        {
          "attachmentId": "msg_att_001",
          "documentId": "doc_001",
          "attachmentOrder": 1,
          "name": "report.pdf",
          "contentType": "application/pdf",
          "sizeBytes": 1024,
          "sourceAttachmentId": null,
          "createdAt": "2026-05-17T01:00:50Z"
        }
      ],
      "feedback": null,
      "versionInfo": null,
      "createdAt": "2026-05-17T01:01:00Z"
    },
    {
      "messageId": "msg_002",
      "sessionId": "session_xxx",
      "parentMessageId": "msg_001",
      "nodeOrder": 2,
      "treeDepth": 1,
      "siblingIndex": 1,
      "role": "assistant",
      "content": "从趋势看，差旅费在三月出现明显上升...",
      "channel": "mobile",
      "tokenCount": null,
      "runId": "run_xxx",
      "originType": "NORMAL",
      "locked": false,
      "sourceSessionId": null,
      "sourceMessageId": null,
      "editedFromMessageId": null,
      "regeneratedFromMessageId": null,
      "parts": [],
      "attachments": [],
      "feedback": null,
      "versionInfo": null,
      "createdAt": "2026-05-17T01:01:10Z"
    }
  ],
  "nextCursor": "opaque_cursor"
}
```

会话管理：

重命名推荐使用POST；原PATCH继续调用同一实现，暂不移除。URL、请求体和响应不变，
未传请求体、未传`title`、`null`、空字符串或纯空白均保留原标题。部署时先升级支持双方法的后端，
再切换前端；若Jalor按HTTP方法配置放行规则，需同步确认该路径允许POST。文档更新接口仍使用PATCH。

```bash
curl -X POST http://localhost:8080/v1/chat/sessions/session_xxx \
  -H 'Content-Type: application/json' \
  -d '{"title":"新的会话标题"}'

curl -X POST http://localhost:8080/v1/chat/sessions/session_xxx/archive
curl -X POST http://localhost:8080/v1/chat/sessions/session_xxx/restore
curl -X DELETE http://localhost:8080/v1/chat/sessions/session_xxx

curl -X DELETE http://localhost:8080/v1/chat/sessions \
  -H 'Content-Type: application/json' \
  -d '{"sessionIds":["session_xxx","session_yyy"]}'
```

历史消息接口返回的是已经完整落库的 user/assistant 消息，并会批量返回每条消息关联的 `attachments` 快照。
附件快照只用于气泡回显，不授予文件下载权限；下载、预览和状态查询仍应使用 `/v1/documents/{documentId}` 系列接口。
若所选会话仍有 active run 正在输出，前端应继续调用 `stream-status` 和 run 级事件恢复缺失事件，把正在输出的增量接到当前 assistant 草稿上。

## 消息版本与分支

### 完整消息树视图

普通聊天页推荐继续使用 `GET /sessions/{sessionId}/messages`，它只返回当前 active path。
如果前端需要展示完整版本树，或在联调时排查 parent/children 关系，使用只读 tree 接口：

```bash
curl "http://localhost:8080/v1/chat/sessions/session_xxx/messages/tree"
```

响应中的 `mapping` 只包含当前用户当前会话内可见的 user/assistant 消息；不会返回 hidden system、
下游工具原始节点。每个节点的 `message.attachments` 可用于回显文档附件；每个 assistant 节点仍带 `parts`，前端过程面板应优先使用
`part.title/status/channel/displayHint/visible`，而不是解析 Relay 私有 payload。

### 普通聊天页版本游标

当用户编辑历史问题或重新生成回答后，同一个父节点下会出现多个 sibling。普通聊天页优先使用
`GET /sessions/{sessionId}/messages` 返回的 `ChatMessageDto.versionInfo` 展示 `< 1/3 >`：

```json
{
  "messageId": "msg_q3_v2",
  "role": "user",
  "content": "编辑后的问题",
  "versionInfo": {
    "role": "user",
    "currentMessageId": "msg_q3_v2",
    "currentIndex": 2,
    "total": 2,
    "variants": [
      {
        "messageId": "msg_q3_v1",
        "index": 1,
        "selected": false,
        "switchLeafMessageId": "msg_a3_v1"
      },
      {
        "messageId": "msg_q3_v2",
        "index": 2,
        "selected": true,
        "switchLeafMessageId": "msg_a4_v1"
      }
    ]
  }
}
```

`switchLeafMessageId` 由后端按该候选版本所在分支计算。若 `Q3-2/A3-2` 后已经继续产生
`Q4/A4`，切换到 `Q3-2` 时该字段会指向 `A4`，从而让前端直接展示完整分支。

`GET /messages/{messageId}/variants` 仍保留，用于查看候选版本完整内容或排障；普通聊天页不需要为每条消息逐个调用它。

### 切换当前路径

用户在历史版本之间切换时，推荐先刷新展示路径，再保存当前 leaf：

```bash
curl "http://localhost:8080/v1/chat/sessions/session_xxx/messages?leafMessageId=msg_a4_v1&limit=50"
```

前端用返回的 `items[]` 替换聊天区后，再调用 path 接口持久化当前选择：

```bash
curl -X POST http://localhost:8080/v1/chat/sessions/session_xxx/path \
  -H 'Content-Type: application/json' \
  -d '{"leafMessageId":"msg_a4_v1"}'
```

`/messages?leafMessageId=...` 只用于临时展示，不修改会话 `currentLeafMessageId`。`/path`
用于刷新页面后恢复同一路径，以及下一轮不传 `parentMessageId` 时确定默认追加位置。

如果前端切换后马上继续提问，建议把当前展示路径最后一条消息 ID 显式作为 `/v1/chat/runs`
的 `parentMessageId`，这样即使 `/path` 保存还在路上，也不会把新消息挂错分支。

### 编辑历史 user 与重新生成 assistant

编辑历史 user：

```bash
curl -X POST http://localhost:8080/v1/chat/runs \
  -H 'Content-Type: application/json' \
  -d '{"sessionId":"session_xxx","runMode":"EDIT_USER","editedMessageId":"msg_user_old","message":"新的问题"}'
```

重新生成 assistant：

```bash
curl -X POST http://localhost:8080/v1/chat/runs \
  -H 'Content-Type: application/json' \
  -d '{"sessionId":"session_xxx","runMode":"REGENERATE_ASSISTANT","regeneratedMessageId":"msg_assistant_old"}'
```

两种操作都会创建新的 sibling，不覆盖旧消息。前端在新 run 终态后重新查询 `/messages`，
即可在对应 user 或 assistant 的 `versionInfo.variants` 中看到新版本。

### 从某条消息新建分支

```bash
curl -X POST http://localhost:8080/v1/chat/sessions/session_xxx/branches \
  -H 'Content-Type: application/json' \
  -d '{"sourceMessageId":"msg_002","title":"费用分析分支"}'
```

服务端会把 root 到 `sourceMessageId` 的路径复制到新会话。复制出的历史消息：

- `originType=BRANCH_SNAPSHOT`
- `locked=true`
- `sourceSessionId/sourceMessageId` 指向来源消息

这些快照消息只读，不能编辑、删除或重新生成；分支后续新增的普通消息仍然可以使用 `NEXT/EDIT_USER/REGENERATE_ASSISTANT`。

## 创建 Run

请求：

```bash
curl -X POST http://localhost:8080/v1/chat/runs \
  -H 'Content-Type: application/json' \
  -d '{
    "commandId": "cmd_001",
    "sessionId": "session_xxx",
    "conversationId": "session_xxx",
    "message": "帮我分析一下这个费用趋势",
    "runMode": "NEXT",
    "intentAccessName": "finance_pc_entry",
    "language": "zh_CN",
    "parentMessageId": null,
    "editedMessageId": null,
    "regeneratedMessageId": null,
    "attachments": [],
    "metadata": {
      "clientMessageId": "msg_001"
    }
  }'
```

请求字段：

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `commandId` | string | 否 | 前端命令 ID，用于排障和幂等扩展 |
| `sessionId` | string | 否 | 聊天会话 ID；为空时后端会创建或归一化 |
| `conversationId` | string | 否 | 前端对话 ID，通常与 `sessionId` 一致 |
| `message` | string | 条件必填 | `EDIT_USER` 必填；`NEXT` 必须提供非空 message 或至少一个有效附件。附件-only 的历史正文和 DomainAgent 普通问答 query 为 `""`；IntentAgent query 使用可信文件名生成 `[用户上传文件] xxx.pdf，xxx.xls`，Relay 普通问答 content 为空白且有有效文件名时也补齐该文本。未传`sessionId`自动创建会话时，可信文件名去除最后扩展名后同时作为初始标题。`REGENERATE_ASSISTANT` 和 `CONTINUE_INTERACTION` 可为空 |
| `intentAccessName` | string | 否 | 本次Intent调用的逻辑入口名称，最大128字符并保留大小写；前端不带部署前缀，非空时由出站Mapper拼接`FINANCEEX_INTENT_REQUEST_ACCESS_NAME_PREFIX`（默认空，不去重）。字段为兼容旧客户端而保持可选，但多入口前端应在普通提问、直连DomainAgent、EDIT、REGENERATE、`forceReroute`及可能重新调用Intent的Interaction续接中每次显式提交当前入口。ACTIVE Binding可能跳过首次Intent，但同一Run内DomainAgent拒答时仍使用本次值；普通模式不继承上一Run或Binding。未传或空白时使用服务端`FINANCEEX_INTENT_ACCESS_NAME`，不加前缀。`INTENT_EXPERT`首次选择或切换时必填，后续使用会话保存值。该字段不进入业务metadata、DomainAgent或Relay请求。 |
| `runMode` | string | 否 | 消息树写入模式：`NEXT`、`EDIT_USER`、`REGENERATE_ASSISTANT`、`CONTINUE_INTERACTION`，默认 `NEXT` |
| `parentMessageId` | string | 否 | `NEXT` 模式显式父节点；为空时使用会话 `currentLeafMessageId` |
| `editedMessageId` | string | EDIT_USER 必填 | 被编辑的未锁定 user 消息 |
| `regeneratedMessageId` | string | REGENERATE_ASSISTANT 必填 | 被重新生成的未锁定 assistant 消息 |
| `forceReroute` | boolean | 否 | `NEXT/EDIT_USER/REGENERATE_ASSISTANT`可传；`true`取消当前Binding续接资格并重新路由，内部触发原因为`user_correction`。允许与完整`INTENT_EXPERT`参数一起提交，在本轮专家范围内重新意图；显式`DOMAIN_AGENT/DOMAIN_EXPERT`和`CONTINUE_INTERACTION`仍不能与`true`组合。`false/null/未传`优先使用当前范围的ACTIVE Binding，无Binding或DomainAgent拒答时仍可调用Intent。仅本次请求生效。多入口前端切换普通入口时应与新的`intentAccessName`一起提交。 |
| `interactionId` | string | CONTINUE_INTERACTION 必填 | `run.waiting_user` 或 `stream-status` 返回的 Interaction 请求 ID |
| `interactionAction` | string | 否 | `AMBIGUOUS_ROUTE` 支持 `AUTO_SELECT`，不能与 target、答案或附件同时提交 |
| `approved` | boolean | 审批/确认类必填 | 澄清类可省略，服务端默认 true |
| `scope` | string | 否 | 授权或确认范围，澄清类默认 `once` |
| `questionnaireAnswers` | object | 澄清类通常必填 | 普通意图澄清以问题文案为 key；Relay 问卷严格使用 `label` 嵌套对象或 `ignore=true`；`INTENT_CLARIFICATION` 可用有效附件代替文本答案 |
| `attachments` | array | 否 | 文档附件引用列表；Interaction续接中支持`INTENT_CLARIFICATION`，以及`approved=true`的`ROUTE_SWITCH_CONFIRMATION`。路由切换只使用本次显式附件，不继承原run附件。 |
| `targetType` | string | 否 | 普通 run 支持 `DOMAIN_AGENT/DOMAIN_EXPERT/INTENT_EXPERT`，大小写不敏感；前两者直连Runtime，后者选择父专家并通过其专属Intent入口路由子技能；`AMBIGUOUS_ROUTE` 候选选择仍使用 `DOMAIN_AGENT` |
| `targetId` | string | 传入targetType时必填 | `DOMAIN_AGENT` 时为技能 ID；`DOMAIN_EXPERT` 时为区分大小写的 Relay `roleName`；`INTENT_EXPERT` 时为父专家ID；歧义路由选择时必须精确等于等待卡片中的可信候选 `skillId` |
| `selectedIntent` | object | 否 | 显式选择 DomainAgent 或 Relay 专家时的展示摘要；`intentId` 可选且最长 128，`intentName` 必填且最长 256；仅用于生成 binding 和选择事件的展示信息，不写 run metadata，也不发送给用例库、IntentAgent 或 Runtime；专家未传时以 roleName 作为展示名称 |
| `selectedExpert` | object | INTENT_EXPERT必填 | 聚合意图父专家展示摘要：`expertId`最长128且必须等于`targetId`，`expertName`最长256且必填。相同`targetId + intentAccessName`仅名称变化时只更新展示，不取消子Binding或重新意图 |
| `agentMode` | object | 否 | Agent 模式完整快照。`selections` 最多 16 项；每项 `scheme`、`code` 必填，`displayName` 可选，同一请求不允许重复 `scheme`。缺失或 `null` 对同一 active DomainAgent 表示不更新，新 Binding 不继承；`selections=[]` 表示清除。仅记录到 DomainAgent RuntimeBinding，不进入 IntentAgent、Relay 或 DomainAgent 请求。澄清及切换确认的最终请求需要重新提交 |
| `metadata` | object | 否 | 本轮扩展字段，最多50个顶层属性；可通过`bizContext`描述当前业务应用和页面。DomainAgent路由时会作为下游业务扩展，不能覆盖服务端保留的`messageId/skillId/query/sessionId`。NEXT、EDIT_USER及普通Intent澄清新建user消息时，清理后的metadata还会随原INSERT保存到历史`metadataJson` |
| `appId` | string | 否 | 会话分组键，最大 128；无 `sessionId` 时保存到新会话，已有会话中显式传入时必须与原值完全一致 |
| `appName` | string | 否 | 会话分组展示名称快照，最大 256；不能脱离 `appId`，已有会话中显式传入时必须与原值完全一致 |
| `language` | string | 否 | 会话标题总结语言，最大32字符；中文使用 `zh_CN`，英文使用 `en_US`，trim后为空使用服务端默认 `zh_CN`。不进入 metadata、IntentAgent、DomainAgent 或 Relay 请求，不改变本轮路由和回答 |
| `channel` | string | 否 | 请求来源渠道，最大64字符，trim后使用。新会话保存该值，未传或空白默认`web`；已有会话及`CONTINUE_INTERACTION`允许跨端提交`web/mobile`，不比较或改写会话的创建来源，归属和App Tag等其他校验不变 |

响应：

```json
{
  "runId": "run_xxx",
  "sessionId": "session_xxx",
  "userMessageId": "msg_user_xxx",
  "firstSeq": 12001,
  "createdAt": "2026-05-17T01:01:00Z",
  "streamTopicId": "chat-run-run_xxx"
}
```

响应字段：

| 字段 | 说明 |
| --- | --- |
| `runId` | 本轮回答的执行 ID，stop 和排障使用 |
| `sessionId` | 本轮所属会话 |
| `userMessageId` | 本轮关联的user消息ID；新建或复用语义见`ChatRunStartDto`，无需等待任务完成 |
| `firstSeq` | `run.started` 事件序号，订阅时可作为 `afterSeq` |
| `createdAt` | run started 时间 |
| `streamTopicId` | WebSocket 订阅 topic，只能由当前用户订阅 |

前端不需要后端返回 WebSocket/Event Resume/stop URL，这些 URL 应由前端环境配置或网关配置管理。

#### 业务上下文 `bizContext`

前端可以在每次`POST /v1/chat/runs`的`metadata.bizContext`中提交用户当前所在的业务应用与页面信息。
该对象只描述业务使用上下文，不表示浏览器、操作系统或开发、测试、生产等部署环境：

```json
{
  "metadata": {
    "bizContext": {
      "contextVersion": 1,
      "application": {
        "appId": "com.huawei.finance.front.one",
        "name": "财经作业平台",
        "description": "面向财经作业人员的业务系统"
      },
      "page": {
        "pageId": "country-cfo-summary",
        "name": "事项进展总结",
        "description": "用于生成事项总结结论"
      }
    }
  }
}
```

| 字段 | 说明 |
| --- | --- |
| `contextVersion` | `bizContext`结构版本，当前使用`1` |
| `application.appId` | 应用服务稳定标识；请求顶层`appId`只用于会话分组，不会自动复制到此处 |
| `application.name` | 应用服务名称 |
| `application.description` | 应用服务业务描述 |
| `page.pageId` | 页面稳定标识 |
| `page.name` | 页面名称 |
| `page.description` | 页面业务描述 |

这些字段当前均为可选扩展信息，ChatService不增加内容校验。普通DomainAgent调用会在下游请求根节点携带
`bizContext`；Relay Delegate在`user-message.metadata.bizContext`中携带，Domain Expert在
`chat_expert.metadata.bizContext`中携带。前端必须在每个需要下游使用该信息的run中显式提交：拒答后的
`ROUTE_SWITCH_CONFIRMATION`确认请求只使用本次`CONTINUE_INTERACTION`重新提交的metadata和attachments，不继承第一轮；
Relay问卷续接只发送`approval-response`控制帧，不携带普通metadata。

`bizContext`不得包含Cookie、Token、Authorization、密码或其他凭据，也不要放入带鉴权参数的完整页面URL。

请求metadata描述user消息创建时的业务上下文。重新生成assistant、候选技能立即切换、模糊候选选择、Agent问卷和路由切换确认等复用历史user消息的请求，不会覆盖原消息的`metadataJson`；未传或清理后为空时返回`null`。分享和消息分支快照沿用已有消息复制逻辑保留该字段。
Relay虽然会递归过滤敏感键，但前端不能依赖该过滤代替输入治理。

#### 会话标题自动总结

服务端启用标题总结后，会在有效 `NEXT` 或 `EDIT_USER` 用户消息提交后异步调用标题服务或模型网关。当前消息路径中的
第1、2、3个有效业务问题会分别触发一次调用，`queries` 按路径顺序累计并保留重复值；普通意图澄清回答、
`AMBIGUOUS_ROUTE` 选择、Relay问卷、拒答确认、重新生成和分支快照消息不参与统计。如果完整前三问总结尚未成功，
第4个及后续有效问题会继续触发补偿，但`queries`仍只包含前三问；完整总结成功后不再触发。

标题更新不阻塞 `/runs` 首事件、Intent或Runtime调用。订阅用户级通知后，实际提交成功会尽力发送
`session.title.updated`，前端再查询单会话详情获取 `title`，无需常态轮询。接入及合并查询规则见
[用户级公共实时通知](user-notifications.md)。该通知不是Run事件，也不进入SSE/Resume。
显式创建标题、用户手动重命名、只读分支和没有标题状态
标记的存量会话不会被自动覆盖。每实例默认最多执行8个在途标题请求，容量不足或调用超过配置期限（最大60秒）时仅保留当前标题，
不将标题失败传播为本轮聊天失败。`language`只用于标题总结，不能放入`metadata`代替该字段。

后端默认`mode=HTTP`沿用原标题接口，可通过部署配置切换为`MODEL`直调模型；前端请求和读取标题的方式不变，
无需也不应传模型密钥。MODEL按`zh_CN/en_US`（大小写不敏感）选择中文/英文，其他语言回退中文。
标题与Run独立执行，标题超时、排队拒绝或保存失败只保留当前标题，不新增`run.failed`，失败不发送标题通知。
通知发布失败不影响已保存标题。用户级通知同样支持DomainAgent异步任务完成、失败、取消及超时，
收到`session.async.finished`后合并刷新列表；正文和APPEND/REPLACE继续使用原Run topic与Resume。
模型最多重试一次且共享生成总期限，不会自动回退调用旧服务。异步任务仍共享数据库资源，不能据此保证数据库故障时聊天完全不受影响。

服务端通过可替换的App排除Provider按当前会话`appId`判断是否提炼。默认实现读取
`FINANCEEX_SESSION_TITLE_EXCLUDED_APP_IDS`配置的逗号分隔集合，trim、忽略空项并去重后按大小写敏感的
精确值匹配；命中的会话保留默认、首问或用户手动标题，不执行前三轮提炼和晚轮补偿。`appId=null`的主站会话
继续提炼。部署可替换Provider改用第三方配置来源，前端无需增加请求字段或分支逻辑。

### `/v1/chat/runs` 不同场景请求体示例

普通首轮提问。`sessionId` 可以不传，后端会创建或归一化会话：

```json
{
  "commandId": "cmd_001",
  "message": "帮我分析一下这个费用趋势",
  "runMode": "NEXT",
  "appId": "fund-app",
  "appName": "资金助手",
  "attachments": [],
  "metadata": {
    "clientMessageId": "msg_001",
    "bizContext": {
      "contextVersion": 1,
      "application": {
        "appId": "com.huawei.finance.front.one",
        "name": "财经作业平台",
        "description": "面向财经作业人员的业务系统"
      },
      "page": {
        "pageId": "country-cfo-summary",
        "name": "事项进展总结",
        "description": "用于生成事项总结结论"
      }
    }
  }
}
```

已有会话继续提问。`parentMessageId` 可选；不传时后端使用当前会话 active leaf：

```json
{
  "commandId": "cmd_002",
  "sessionId": "session_xxx",
  "conversationId": "session_xxx",
  "message": "继续看华南区域",
  "runMode": "NEXT",
  "parentMessageId": "msg_assistant_leaf",
  "attachments": [
    {
      "documentId": "doc_xxx"
    }
  ],
  "metadata": {
    "clientMessageId": "msg_002"
  }
}
```

普通附件-only 提问。`message` 可以省略、传 `null` 或空字符串；附件校验成功后，历史 user 消息正文
保存为 `""` 并返回标准附件。若本轮实际调用 IntentAgent，服务端使用真实文件名生成临时路由 query；
最终 Relay/DomainAgent query 仍为 `""`。前端传入的附件名称不会被采用。若同时省略`sessionId`，服务端
使用文档库第一个可信附件的文件名生成初始会话标题：移除其最后扩展名，并直接写入创建
会话的原INSERT；不会额外查询或更新标题。已有会话不执行该标题替换：

```json
{
  "commandId": "cmd_attachment_only_001",
  "sessionId": "session_xxx",
  "runMode": "NEXT",
  "message": null,
  "attachments": [
    {
      "documentId": "doc_xxx"
    }
  ],
  "metadata": {}
}
```

用户主动纠正路由。只有前端明确希望本轮重新判断能力归属时才传顶层 `forceReroute=true`；不传或传 `false` 都按默认路由规则处理：

```json
{
  "commandId": "cmd_correction_001",
  "sessionId": "session_xxx",
  "message": "重新判断一下，我其实想查账务审批方案",
  "runMode": "NEXT",
  "forceReroute": true,
  "metadata": {
    "lastIntentRejectReason": {
      "lastIntent": "旧的领域能力",
      "domainRejectMessage": "用户主动纠正路由"
    }
  }
}
```

前端显式选择 DomainAgent。`targetType=DOMAIN_AGENT,targetId=...` 会绑定该会话；`attachments[]` 会按当前用户校验归属和可用状态，`metadata.sceneParam.docList` 只需符合 DomainAgent 的基本结构，不要求与附件匹配：

```json
{
  "commandId": "cmd_domain_agent_001",
  "sessionId": "session_xxx",
  "message": "请基于附件出具税务意见",
  "runMode": "NEXT",
  "targetType": "DOMAIN_AGENT",
  "targetId": "skill_tax_opinion",
  "selectedIntent": {
    "intentId": "tax_opinion",
    "intentName": "税务意见"
  },
  "attachments": [
    {
      "documentId": "doc_domain_agent_xxx"
    }
  ],
  "metadata": {
    "platform": "PC",
    "qaType": "normalQa",
    "sceneParam": {
      "taxYear": "2026",
      "docList": [
        {
          "docId": "M3T1A4768N1281393779526066372",
          "docName": "AI辅助测试设计穿刺.pptx"
        }
      ]
    }
  }
}
```

附件-only 直连 DomainAgent。历史 user 消息正文和下游 `query` 均为 `""`，附件通过标准
`attachments[]` 和现有 metadata 文档引用传递，不拼接文件名；其他授权规则与带文本的直连请求一致：

```json
{
  "commandId": "cmd_domain_agent_attachment_only_001",
  "sessionId": "session_xxx",
  "runMode": "NEXT",
  "message": null,
  "targetType": "DOMAIN_AGENT",
  "targetId": "skill_tax_opinion",
  "attachments": [
    {
      "documentId": "doc_domain_agent_xxx"
    }
  ],
  "metadata": {
    "sceneParam": {
      "docList": [
        {
          "docId": "M3T1A4768N1281393779526066372"
        }
      ]
    }
  }
}
```

编辑历史 user 消息。新问题会成为被编辑 user 的 sibling，不覆盖旧消息：

```json
{
  "sessionId": "session_xxx",
  "message": "把刚才的问题改成只分析差旅费",
  "runMode": "EDIT_USER",
  "editedMessageId": "msg_user_old",
  "attachments": []
}
```

重新生成 assistant。复用原 user 消息，生成新的 assistant sibling：

```json
{
  "sessionId": "session_xxx",
  "runMode": "REGENERATE_ASSISTANT",
  "regeneratedMessageId": "msg_assistant_old",
  "attachments": []
}
```

普通意图澄清续接。前端收到 `run.waiting_user.payload.interactionType=INTENT_CLARIFICATION` 且
`clarificationType` 不是 `AMBIGUOUS_ROUTE`，或刷新后 `stream-status.waitingUserInput=true`，使用同一个
`/v1/chat/runs` 入口提交答案：

```json
{
  "sessionId": "session_xxx",
  "runMode": "CONTINUE_INTERACTION",
  "interactionId": "interaction_xxx",
  "questionnaireAnswers": {
    "您提到的方案具体是指哪个方案？": "我是说账务审批的方案"
  },
  "metadata": {}
}
```

提交成功后，`questionnaireAnswers` 不会作为旧 assistant 的 response part 保存。服务端会把答案保存为新的普通 user 消息，父节点是本轮 `run.waiting_user.payload.assistantMessageId`；如果 intent-agent 再次返回 `CLARIFY`，新的澄清 assistant 挂在该 user 下并返回新的 `interactionId/assistantMessageId`。如果最终返回 `ROUTE_SINGLE/ROUTE_MULTI/NO_MATCH`，DomainAgent/Relay 的最终 assistant 同样挂在最近的回答 user 下。前端每一轮仍使用 `runMode=CONTINUE_INTERACTION`，不要改用 `NEXT`。

附件-only 的意图澄清请求：

```json
{
  "sessionId": "session_xxx",
  "runMode": "CONTINUE_INTERACTION",
  "interactionId": "interaction_xxx",
  "attachments": [
    { "documentId": "doc_xxx", "name": "前端展示名.pdf" }
  ],
  "metadata": {
    "language": "zh_CN",
    "sceneParam": { "region": "CN" }
  }
}
```

服务端回查真实文件名后，发送给 intent-agent 的本轮 query 类似 `[用户上传文件] 真实文件名.pdf`。
本轮历史 user 消息的 `content` 为 `""`，附件通过标准 `attachments[]` 返回。前端的
`name/contentType/sizeBytes/source` 只用于提交前展示，不作为历史或下游事实。

文本加多附件的意图澄清请求：

```json
{
  "sessionId": "session_xxx",
  "runMode": "CONTINUE_INTERACTION",
  "interactionId": "interaction_xxx",
  "questionnaireAnswers": {
    "请补充分析范围": "帮我看下这个方案"
  },
  "attachments": [
    { "documentId": "doc_pdf" },
    { "documentId": "doc_xls" }
  ],
  "metadata": {
    "language": "zh_CN",
    "sceneParam": { "region": "CN", "docList": [{ "docId": "untrusted" }] }
  }
}
```

发送给 IntentAgent 的本轮 query 类似 `帮我看下这个方案 [用户上传文件] 方案.pdf，测算.xls`，但历史
user 消息正文仍为 `帮我看下这个方案`。多轮澄清按首次出现的 `documentId` 累计附件；metadata 不累计，
最终 DomainAgent/Relay 只使用命中路由这一轮的 metadata，并接收包含各轮可信文件名的完整折叠 query。
服务端保留 `sceneParam` 其他字段，并用累计文档已保存的完整 `providerDocument` 对象覆盖 `docList`；
对象包含上传响应中的 `docId/url/docName/docSize/serverName/docVersion` 等受控字段。累计附件为空时移除前端
传入的 `docList`。IntentAgent 始终只接收文本 query/history，
不接收文档 ID、URL 或完整 metadata。澄清 user 消息的历史 `attachments[]` 与普通 user 消息格式一致。

单个答案直接保存答案值；多个答案按问题名稳定排序并保存为多行 `问题：答案`。文本答案和附件都为空会返回参数错误，Interaction 仍保持 `WAITING`。

### DomainAgent 问卷续接

DomainAgent 也可返回 `runtime.card(source=domain-agent, sourceType=approval-request,
operation_type=questionnaire)`，前端复用下节 Relay 的问卷卡片、`label/ignore` 答案格式及
`CONTINUE_INTERACTION` 请求，并统一支持可选 `ignoredQuestions`。不要将普通卡片视为 Ask User。

1. 收到问卷卡片后，等待 `run.waiting_user` 中的可信 `interactionId/assistantMessageId`。
   Run-A 已停止本轮流式执行，Binding 仍保持 ACTIVE。等待期间普通 NEXT 仍受原等待态规则约束。
2. 正常回答提交 `approved=true, scope=once, questionnaireAnswers={"label":{"问题文本":"答案"}}`；
   多选的值为数组。手动忽略提交 `approved=false, questionnaireAnswers={"ignore":true}`。
   不能附加新附件，不用回传下游 approval_id，也不要重新发送原问题。
3. 启动响应返回 Run-B 和原 `userMessageId`；订阅新的 `streamTopicId`，但继续在原 assistant 上展示。
   DomainAgent 分支保留问卷前正文，后续正文和 Parts 追加到同一 assistant，不创建第二个 user。
4. 刷新后用 `/messages` 恢复问卷及已保存结果、`stream-status` 判断 WAIT 或活动 Run，
   活动 Run 使用其 Run Resume 恢复并续接。重复发问以新 Interaction 为准；旧 Interaction 不能再次提交。
5. `financeex.domain-agent.questionnaire-wait-timeout=0s` 默认关闭自动忽略，不受 Relay 配置影响。
   启用后按 `autoActionAt/autoActionTimeoutMs/autoActionType=IGNORE_QUESTIONNAIRE` 提交同一忽略请求。
   页面关闭时没有后端代为提交；重新打开须先确认 Interaction 仍 WAITING 且未过期，再执行到期动作。

发送前失败可条件恢复 WAITING，此时仅重试同一 Interaction，不创建普通 NEXT；HTTP 提交开始后的结果未知
错误则取消 Interaction，不能自动重发答案。以最新 `stream-status` 为准，不能仅凭 HTTP 启动成功断言下游已收到。
续跑首次调用不走 Intent；之后拒答仍可进入原有重意图、切换确认或 Relay 流程，使用发问时的逻辑入口和专家范围。
问卷续跑专用可信上下文不返回前端。FULL 保留事件与 Parts；no-store 保留问卷、答案和终态控制事实，正文仍为占位。
下游必须支持断流后恢复及 `ignore=true`，实际问卷渲染和自动动作需前后端联合验证。

### Relay 问卷续接

Relay 返回 `approval-request(operation_type=questionnaire)` 时，run-A 保存完整卡片和
`AGENT_CLARIFICATION_REQUEST` part，然后以 `run.waiting_user` 结束。下游 WebSocket 随 run-A 关闭，
但 Interaction 会保存 `runtimeBindingId/runtimeSessionId/approvalId/assistantMessageId`，对应 Relay Binding
保持 `ACTIVE`。前端不直接连接 Relay。

等待事件的关键字段如下；`financeex.relay.questionnaire-wait-timeout=0s` 时三个 `autoAction*` 字段为空：

```json
{
  "type": "run.waiting_user",
  "payload": {
    "interactionType": "AGENT_CLARIFICATION",
    "interactionId": "interaction_xxx",
    "assistantMessageId": "msg_assistant_xxx",
    "expiresAt": "2026-08-02T10:00:00Z",
    "autoActionAt": "2026-08-01T10:00:30Z",
    "autoActionTimeoutMs": 30000,
    "autoActionType": "IGNORE_QUESTIONNAIRE"
  }
}
```

单选、多选和自定义文本统一放在 `questionnaireAnswers.label` 中。key 必须与卡片中的问题文本一致；
单选值为非空字符串，多选值为非空字符串数组：

```json
{
  "sessionId": "session_xxx",
  "runMode": "CONTINUE_INTERACTION",
  "interactionId": "interaction_xxx",
  "approved": true,
  "scope": "once",
  "questionnaireAnswers": {
    "label": {
      "请选择技术方案": "方案A",
      "请选择部署环境": ["开发环境", "测试环境"]
    }
  },
  "metadata": {}
}
```

到达 `autoActionAt` 后，前端使用同一个接口提交忽略。后端不注册定时任务；页面关闭时不会自行执行，
再次打开后应查询 `stream-status`，若截止时间已过则立即提交：

```json
{
  "sessionId": "session_xxx",
  "runMode": "CONTINUE_INTERACTION",
  "interactionId": "interaction_xxx",
  "approved": false,
  "scope": "once",
  "questionnaireAnswers": {
    "ignore": true
  },
  "metadata": {}
}
```

`label` 与 `ignore` 互斥；旧扁平答案、未知问题、单选数组、多选字符串以及
`approved=true + ignore=true` 会在 Interaction claim 前返回参数错误，原 Interaction 仍为 `WAITING`。
续接请求不支持附件。Cookie 只使用本次 HTTP 请求头，不得写入 metadata。

**逐题忽略原因（DomainAgent 与 Relay 共用）**

仅对支持新协议的后端及下游启用 `questionnaireAnswers.ignoredQuestions`。例如用户主动忽略第一题，
随后第二题超时，前端仍提交整份忽略，并保留各题真实原因：

```json
{
  "sessionId": "session_xxx",
  "runMode": "CONTINUE_INTERACTION",
  "interactionId": "interaction_xxx",
  "approved": false,
  "scope": "once",
  "questionnaireAnswers": {
    "ignore": true,
    "ignoredQuestions": [
      {"question": "请选择技术方案", "reason": "USER"},
      {"question": "请选择部署环境", "reason": "TIMEOUT"}
    ]
  }
}
```

| 提交方式 | 参数 |
| --- | --- |
| 整份人工忽略 | `approved=false + ignore=true`，可附全部题目及 `USER` 原因 |
| 整份超时忽略 | 同上，全部原因为 `TIMEOUT`，或保留已有人工忽略项的 `USER` |
| 部分回答、部分人工忽略 | `approved=true + label + ignoredQuestions`，不传 `ignore` |
| 仅逐题忽略 | `approved=true + ignoredQuestions`，可省略 `label` 或传空对象 |

以下是四个可独立提交的完整请求示例；以问卷仅包含“请选择分析期间”和“请选择部署环境”两题为前提，
第二题为多选。两种Provider的前端请求相同，interactionId使用实际等待对象，不由前端指定Provider。
混合USER/TIMEOUT示例见上；对应完整下游报文见[问卷转发](agent-runtime-forwarding.md#questionnaires)。

**整份人工忽略（questionnaireIgnoreUser）：**

```json
{"sessionId":"session_001","runMode":"CONTINUE_INTERACTION","interactionId":"interaction_questionnaire_001","approved":false,"scope":"once","questionnaireAnswers":{"ignore":true,"ignoredQuestions":[{"question":"请选择分析期间","reason":"USER"},{"question":"请选择部署环境","reason":"USER"}]}}
```

**整份超时忽略（questionnaireIgnoreTimeout，须已到有效截止时间）：**

```json
{"sessionId":"session_001","runMode":"CONTINUE_INTERACTION","interactionId":"interaction_questionnaire_001","approved":false,"scope":"once","questionnaireAnswers":{"ignore":true,"ignoredQuestions":[{"question":"请选择分析期间","reason":"TIMEOUT"},{"question":"请选择部署环境","reason":"TIMEOUT"}]}}
```

**部分回答、部分人工忽略（questionnairePartialAnswer）：**

```json
{"sessionId":"session_001","runMode":"CONTINUE_INTERACTION","interactionId":"interaction_questionnaire_001","approved":true,"scope":"once","questionnaireAnswers":{"label":{"请选择分析期间":"本月"},"ignoredQuestions":[{"question":"请选择部署环境","reason":"USER"}]}}
```

**仅逐题忽略（questionnaireIgnoreOnly，第一题未提交）：**

```json
{"sessionId":"session_001","runMode":"CONTINUE_INTERACTION","interactionId":"interaction_questionnaire_001","approved":true,"scope":"once","questionnaireAnswers":{"ignoredQuestions":[{"question":"请选择部署环境","reason":"USER"}]}}
```

- 列表非空，每项仅有 `question/reason`；题目精确匹配原文本，不可重复、未知或与答案重叠。
  `reason` 大小写敏感，仅接受 `USER/TIMEOUT`；未知字段、null、空白及错误类型拒绝。
- 整份忽略附明细时必须覆盖全部题目，不可携带 `label`；人工逐题提交不必覆盖全部题目，
  未列出的题目仍是未提交，不自动视为忽略。单选、多选有效答案的格式保持不变。
- `TIMEOUT` 校验该 Interaction 已保存的 `autoActionType=IGNORE_QUESTIONNAIRE` 与 `autoActionAt`，
  早于截止时间或未启用自动忽略时，在 claim 前返回参数错误，问卷仍等待。前端不要自行使用另一 Provider 的期限。
- 自动忽略不提交草稿答案：前端保存用户明确忽略的题目，其余记为 `TIMEOUT`；不能覆盖原 `USER`。
  用户重新填写时移除对应忽略记录。没有服务端草稿保存，刷新后不能推测已丢失的人工选择。
- 两种下游都接收 `questionnaire_answers.ignored_questions`；逐题提交由后端补 `ignore=false`，无答案时省略 `label`。
  新字段沿用现有 Interaction 响应与历史留存，不增加独立保存或服务器定时任务。
- 不传新字段的旧请求保持原校验及报文，不推测原因；新参数须等全部后端实例和对应下游支持后启用。
  服务端验证超时资格，但原因仍是客户端声明，不证明实际人工点击。

提交成功返回新的 `ChatRunStartDto`：

```json
{
  "runId": "run_B",
  "sessionId": "session_xxx",
  "userMessageId": "msg_user_xxx",
  "firstSeq": 4201,
  "createdAt": "2026-08-01T10:00:31Z",
  "streamTopicId": "chat-run-run_B"
}
```

前端使用 `firstSeq` 订阅 run-B。ChatService 不调用 IntentAgent，而是校验 run-A 保存的 ACTIVE Relay
Binding 和 execution owner/fencing，建立新的下游短连接，发送 `config(sessionMode=resume)`；收到
`session-ready` 后再发送严格的 `approval-response`。run-A 与 run-B 的事件按 runId 分开，但复用同一个
assistant。刷新页面时先用 `/messages` 恢复 run-A 卡片，再通过
`stream-status.activeRunId/assistantMessageId` 定位该 assistant，并用 run 级 Resume 追加 run-B；最终
`run.completed` 后重新读取历史即可得到同一 assistant 的完整 parts 和正文。

Relay 入站问卷卡片继续返回 `approval_id`，前端不需要读取或回传该字段。ChatService 使用 Interaction
保存的值组装出站 `request_id`；前端正常回答仍只提交 `questionnaireAnswers.label`，adapter 转发时自动增加
`questionnaire_answers.ignore=false`。忽略问卷仍使用 `questionnaireAnswers.ignore=true`。

run-B 启动 Relay 前会先以 execution owner/fencing 条件持久化本轮最终 Runtime 路由。路由写入失败或
`approval-response` 发送前发生 config 握手、`session-ready` 等错误时，Relay 不会收到答案；run-B 返回
`run.failed`，Interaction 恢复为 `WAITING`，前端可以保留问卷卡片并使用同一 `interactionId` 重试。
如果答案已进入 WebSocket outbound 后才断连、超时或协议失败，Relay 处理结果无法判定，后端会将
Interaction 和仍由 run-B 持有的 ACTIVE Binding 取消。此时前端应禁用原卡片并发起新的 `NEXT`，不得自动
重发同一个 `request_id`。`RUNTIME_SESSION_UNAVAILABLE` 以及 Binding 条件恢复失败也按不可重试处理。

多页签提交竞争同一 Interaction CAS。收到 `INTERACTION_ALREADY_HANDLED` 的页签应重新查询
`stream-status`；若存在 active run，使用 `activeRunFirstSeq - 1` 打开 run 级 Resume。run-B 再次收到问卷时，
后端会保存新的 WAITING Interaction，并重复相同流程。

### AMBIGUOUS_ROUTE 候选选择

当 intent-agent 返回 `routeAction=CLARIFY` 且
`clarification.type=AMBIGUOUS_ROUTE` 时，ChatService 把候选 `accessName` 按
`financeex.intent.response-access-name-prefix` 规则规范化为 `skillId`。run-A 输出候选卡片后进入
`WAITING_USER`，不会创建 RuntimeBinding 或占用 Runtime 连接。

候选卡片的关键 payload：

```json
{
  "source": "intent-agent",
  "sourceType": "intent-clarification-request",
  "interactionType": "INTENT_CLARIFICATION",
  "routeAction": "CLARIFY",
  "clarificationType": "AMBIGUOUS_ROUTE",
  "clarifyQuestion": "请选择处理技能",
  "candidateIntents": [
    {
      "intentId": "finance_data_query",
      "intentName": "财经智能问数",
      "confidence": 0.91,
      "accessName": "domain_agent_finance_data_query",
      "skillId": "finance_data_query",
      "resourceInstruction": {
        "resourceId": "resource_finance_data_query"
      }
    }
  ],
  "actions": [
    {
      "type": "AUTO_SELECT",
      "displayName": "代为选择"
    },
    {
      "type": "OTHER",
      "displayName": "其他"
    }
  ],
  "autoSelectAt": "2026-07-30T10:00:30Z",
  "autoSelectTimeoutMs": 30000
}
```

只有存在有效 `skillId` 时才返回 `AUTO_SELECT` 和前端代选截止时间；`OTHER` 始终返回。随后
`run.waiting_user.payload` 会返回同一组 `candidateIntents/actions/autoSelectAt/autoSelectTimeoutMs`，
并补充：

```json
{
  "status": "WAITING_USER",
  "interactionType": "INTENT_CLARIFICATION",
  "interactionId": "interaction_xxx",
  "assistantMessageId": "msg_assistant_xxx",
  "messageReady": true,
  "expiresAt": "2026-07-31T10:00:00Z",
  "clarificationType": "AMBIGUOUS_ROUTE"
}
```

指定候选技能。`targetId` 必须精确匹配卡片中的 `skillId`：

```json
{
  "sessionId": "session_xxx",
  "runMode": "CONTINUE_INTERACTION",
  "interactionId": "interaction_xxx",
  "targetType": "DOMAIN_AGENT",
  "targetId": "finance_data_query",
  "metadata": {
    "language": "zh_CN"
  }
}
```

代为选择。服务端立即选择最高 confidence 的有效候选；confidence 缺失或非法按 `0` 处理，
相同 confidence 按候选原始顺序：

```json
{
  "sessionId": "session_xxx",
  "runMode": "CONTINUE_INTERACTION",
  "interactionId": "interaction_xxx",
  "interactionAction": "AUTO_SELECT",
  "metadata": {
    "language": "zh_CN"
  }
}
```

选择“其他”并提交文本。没有 `targetType/targetId/interactionAction` 时按“其他”处理并重新调用
IntentAgent：

```json
{
  "sessionId": "session_xxx",
  "runMode": "CONTINUE_INTERACTION",
  "interactionId": "interaction_xxx",
  "questionnaireAnswers": {
    "请选择处理技能": "我需要分析合同文档"
  },
  "metadata": {
    "language": "zh_CN"
  }
}
```

选择“其他”并仅提交附件：

```json
{
  "sessionId": "session_xxx",
  "runMode": "CONTINUE_INTERACTION",
  "interactionId": "interaction_xxx",
  "attachments": [
    {
      "documentId": "doc_xxx"
    }
  ],
  "metadata": {
    "language": "zh_CN"
  }
}
```

指定候选和代为选择都跳过 IntentAgent，直接创建对应 DomainAgent Binding 并调用 Runtime；不会伪造
`intent-result`。run-B 会先输出一条 `runtime.card(sourceType=intent-clarification-response)`，其中包含：

```json
{
  "interactionId": "interaction_xxx",
  "interactionType": "INTENT_CLARIFICATION",
  "clarificationType": "AMBIGUOUS_ROUTE",
  "assistantMessageId": "msg_assistant_xxx",
  "sourceRunId": "run-A",
  "selectionSource": "USER",
  "interactionAction": "SELECT_CANDIDATE",
  "selectedSkillId": "finance_data_query",
  "selectedIntentId": "finance_data_query",
  "selectedIntentName": "财经智能问数"
}
```

用户点击“代为选择”以及前端到达 `autoSelectAt` 后自动提交时，均使用
`selectionSource=DELEGATED` 和 `interactionAction=AUTO_SELECT`。该关联事件用于把 run-B 的后续事件
追加到 run-A 候选卡片所在的 assistant。随后仍会输出现有 `selectedDomainAgent` 及 DomainAgent 运行事件。

提交候选选择或代选时，不得同时提交 `approved/scope/questionnaireAnswers/attachments`，也不得同时提交
`targetType/targetId` 和 `interactionAction`。非 `AMBIGUOUS_ROUTE` Interaction 携带这些选择字段、
候选 `targetId` 不在服务端列表中、或不存在可自动选择候选时，服务端会在 claim 前返回参数错误，
Interaction 保持 `WAITING`。多个页签或人工操作与到期代选请求竞争同一
`WAITING -> RESPONDING` CAS；失败方收到 `INTERACTION_ALREADY_HANDLED`，不会产生第二个 run。

run-A 和 run-B 使用不同 runId，但消息展示仍是一轮：

```text
原 user
-> 原 assistant:
   INTENT_CLARIFICATION_REQUEST (run-A)
   INTENT_CLARIFICATION_RESPONSE (run-B)
   selectedDomainAgent / Runtime parts (run-B)
   ANSWER (run-B)
```

run-B 不创建新的可见 user 或 assistant 消息，最终更新原 assistant 的正文和关联 runId。选择“其他”时，
本轮文本语义作为 response part 追加到同一 assistant，新附件则追加到原 user 消息的标准
`attachments[]`；若再次得到 `AMBIGUOUS_ROUTE`，新候选卡片继续复用该 assistant。普通
`UNCLEAR_REFERENCE` 等 Intent 澄清仍采用 `NEW_TURN`，不能按此规则合并。

### 候选技能立即切换

对于`POST /v1/chat/intent-candidates`返回的其他候选，不要先分别调用stop和普通`POST /runs`。
使用以下独立接口，由服务端保证A终态后才创建B。支持DomainAgent及Relay专家，URL和请求字段不变：

```http
POST /v1/chat/runs/{sourceRunId}/switch-domain-agent
```

```json
{
  "messageId": "msg_user_xxx",
  "skillId": "skill_b",
  "selectedIntent": {
    "intentId": "intent_b",
    "intentName": "候选技能B"
  },
  "metadata": {},
  "agentMode": null,
  "intentAccessName": "finance_pc_entry"
}
```

`skillId`直接使用候选查询返回值。通用响应前缀为`EX_`、专家前缀为`RE_`时，原始
`EX_RE_national-cfo`的候选值是`RE_national-cfo`；前端原样提交，服务端在Stop前解析为专家
`roleName=national-cfo`。只移除一次专家前缀，不再次处理通用前缀；大小写敏感，空roleName拒绝且不Stop。
未命中专家前缀或命中敏感信息专用标识时沿用DomainAgent路径，本接口不扩展Delegate。

专家切换示例：

```json
{
  "messageId": "msg_user_xxx",
  "skillId": "RE_national-cfo",
  "selectedIntent": {"intentId": "national_cfo", "intentName": "国家CFO专家"},
  "intentAccessName": "finance_pc_entry",
  "channel": "mobile"
}
```

切换退出原聚合专家范围，使用`routeSource=front-selected`、`relayExpertPinned=true`的手动专家绑定。
无开放Interaction时，同名且档案、范围匹配的ACTIVE Binding可复用；匹配的RESUMABLE按原规则恢复，
否则NEW，不恢复CANCELLED。assistant的`metadataJson.skillId`及Binding的`invocationSkillId`为最终roleName；
切换事件`skillId`保留原候选值，`targetType=DOMAIN_EXPERT/targetId=national-cfo`表示实际目标。

普通专家正常完成后Binding仍ACTIVE。下一轮只提交sessionId和问题，不再传目标，也会跳过Intent及用例库，
以同一Binding和真实下游session发送`RESUME + chat_expert`；再次手动选择同名专家仍按现有条件复用。
`stream-status`在完成后activeRun为空，但仍返回有效专家roleName、意图摘要和来源。non-sticky名单中的
专家完成后转RESUMABLE，下一轮恢复路由，再次命中可恢复；问卷等待仍ACTIVE，回答完成后才执行完成策略。
forceReroute、换专家、Stop、失败、删除及下游Session失效均保持既有规则。
所有后端实例支持本扩展后再启用专家候选纠偏，真实Relay会话恢复需联调确认。

普通专家回答完成后下一轮请求例如以下内容；沿用原App Tag约束（应用会话仍需原标签），不再传候选skillId：

```json
{"sessionId":"session_xxx","runMode":"NEXT","message":"继续分析上月数据","channel":"mobile"}
```

channel只写新建消息，候选切换复用的user来源不变；Session来源也不改变。

前端在请求期间继续保留A的订阅，以接收标准`run.cancelled`。接口成功返回标准
`ChatRunStartDto`后，清空A尚未固化的临时正文并改订阅B的`streamTopicId`；B会在自己的事件流中重新给出
需要展示的可信路由过程，漏失事件按普通Run使用`GET /v1/chat/runs/{runB}/events/resume`恢复。页面刷新时，
`stream-status`会把B作为当前active Run。

模糊意图选择OTHER重新意图后，切换请求的`sourceRunId`必须使用本次`CONTINUE_INTERACTION`返回的新Run ID，
不能沿用首次模糊意图的旧Run ID；`messageId`仍为复用的原user消息ID。即使续跑尚未完成、Run的assistant字段
尚未回填，服务端也会验证持久化Interaction中的复用关系，先停止续跑，再基于原assistant创建新版本。

Run-B的前缀事件顺序固定为：

```text
run.started
-> Run-A的Intent start/progress/delta/result
-> Run-A及更早候选Run的技能选择
-> runtime.progress(sourceType=candidate-skill-switch)
-> runtime.metadata(sourceType=selectedDomainAgent或selectedDomainExpert，目标为B)
-> B的Runtime事件和终态
```

继承事件使用Run-B自己的外层`runId/sessionId/sequence`，并在payload中增加
`candidateSwitchReplay.originRunId/originSequence`供前端去重和标识来源；旧事件中的
`runtimeSessionId/runtimeBindingId`不会复制。切换标识payload包含`sourceRunId/skillId/targetType/targetId`及可用的
`intentId/intentName`。只回放Intent过程、技能选择和既有候选切换标识，不回放正文、卡片、引用、工具、
普通Runtime过程、拒答或终态。A到B再到C时沿来源run和sequence累计去重，整体最多32条、256KiB。

FULL留存下，上述事件同时支持WebSocket、Run Resume，并作为Run-B的历史Parts保存；no-store继续遵循原有
控制事实与业务数据留存边界。Run-B后续若拒答，仍进入现有DomainAgent拒答及重意图流程，不需要前端增加
特殊分支。

多入口前端必须在切换请求中显式提交当前页面入口的`intentAccessName`。它不会发送给首次直连的
DomainAgent-B，但B在同一replacement Run内拒答时，后端会使用该值重新调用Intent。该接口不会继承
source Run的入口；省略或传空白值将直接使用服务端默认入口。B成功受理后若记录用户偏好，偏好接口必须
提交同一个未拼接前缀的逻辑`intentAccessName`；部署前缀只在Intent出站时应用，不用于偏好隔离。

服务端复用A关联的可信user正文和附件，不创建第二条query，也不继承A的metadata。A已有可保存assistant时，
B保存为同一user下的新assistant版本，默认`/messages`展示B，`versionInfo`可切回A；A没有可保存assistant时，
历史只有一个user和assistant-B。`CANDIDATE_SWITCH_STOP_PENDING`表示A尚未形成终态，可稍后用相同请求重试；
`CANDIDATE_SWITCH_STALE_SOURCE`表示会话路径已变化，必须刷新后重新选择。

用户人工指定候选并勾选“记录我的偏好”时，必须先等待上述候选切换接口成功受理，再独立提交：

```json
{
  "selectionType": "AMBIGUOUS_ROUTE",
  "interactionId": "interaction_xxx",
  "intentAccessName": "finance_pc_entry"
}
```

从`POST /v1/chat/intent-candidates`结果选择新技能时，Run成功受理后提交原user消息和所选摘要：

```json
{
  "selectionType": "INTENT_CANDIDATE",
  "sourceMessageId": "msg_original",
  "selectedIntent": {
    "intentId": "intent_xxx",
    "intentName": "支付成功率分析"
  },
  "intentAccessName": "finance_pc_entry"
}
```

偏好接口成功返回`204`。不能与Run并行提交，否则Run失败时偏好仍可能保存。偏好保存失败只单独提示或重试，
不得stop或撤销已经启动的Run。使用非默认Intent入口时，两次请求必须提交相同的`intentAccessName`；省略时均
使用服务端默认入口。`AUTO_SELECT`、选择“其他”、取消和过期Interaction不能记录偏好。

Cookie 只通过本次 `CONTINUE_INTERACTION` HTTP 请求头进入下游，禁止放入 `metadata`。后端不保留
run-A 入口 Cookie、TraceContext 或 metadata，也不注册本机自动选择任务。前端到期提交时应携带当前
metadata 和可选 agentMode；刷新后使用当前页面状态重新组装，请求敏感头仍由浏览器会话或企业网关提供。

`autoSelectAt` 是服务端给出的前端触发截止时间。前端处理顺序：

1. 首次收到 `run.waiting_user` 时按 `autoSelectAt` 注册页面定时器；页面恢复可见状态时重新比较当前时间。
2. 到期后提交现有 `CONTINUE_INTERACTION + interactionAction=AUTO_SELECT`，网络或服务端瞬时错误每隔
   1秒重试，最多5次；失败后保留候选卡片供用户操作。
3. 页面刷新或跨页签打开时查询 `GET /v1/chat/sessions/{sessionId}/stream-status`；若仍是同一
   `WAITING` Interaction 且截止时间已到，立即提交代选。
4. 收到 `INTERACTION_ALREADY_HANDLED` 后查询 stream-status；存在 `activeRunId` 时，仅对该 run-B 调用
   `GET /v1/chat/runs/{activeRunId}/events/resume?afterSeq={activeRunFirstSeq-1}`。
5. Interaction 已结束且没有 active run 时刷新历史消息。没有在线前端时服务端不会主动创建run-B。

run 级 Resume 只返回 URL 中指定的一个 runId，不会把 run-A 和 run-B 混在同一条流中。会话级 Resume
可能补发多个 run 的已落库事件，但没有实时 tail。恢复 run-B 时，前端通过 response 事件中的
`assistantMessageId/sourceRunId` 合并展示，并继续按 `(sessionId, sequence)` 去重。

Agent 对话澄清续接。Relay questionnaire 等 Runtime 内部澄清同样使用 `CONTINUE_INTERACTION`，不创建新的普通 user 消息：

```json
{
  "sessionId": "session_xxx",
  "runMode": "CONTINUE_INTERACTION",
  "interactionId": "interaction_agent_xxx",
  "questionnaireAnswers": {
    "您对哪个方向感兴趣？": "约束规范"
  },
  "metadata": {
    "clientAction": "answer-agent-questionnaire"
  }
}
```

受保护路由切换确认。同意切换时传 `approved=true`；拒绝切换时传 `approved=false`，后端不会调用候选 DomainAgent/Relay，并保留原手动绑定：

```json
{
  "sessionId": "session_xxx",
  "runMode": "CONTINUE_INTERACTION",
  "interactionId": "interaction_switch_xxx",
  "approved": true,
  "scope": "once",
  "metadata": {
    "clientAction": "confirm-route-switch"
  }
}
```

```json
{
  "sessionId": "session_xxx",
  "runMode": "CONTINUE_INTERACTION",
  "interactionId": "interaction_switch_xxx",
  "approved": false,
  "scope": "once",
  "metadata": {
    "clientAction": "decline-route-switch"
  }
}
```

当 `autoActionType=APPROVE_ROUTE_SWITCH` 且 `autoActionAt` 已到时，前端发送与人工同意相同的
`approved=true` 请求。页面刷新或重新进入会话后，从 `stream-status` 恢复绝对截止时间；如果截止时间
已经过去则立即提交。多页签并发提交由 Interaction CAS 保证最多一个成功。

`CONTINUE_INTERACTION` 模式只用于等待态续接：必须传 `interactionId`；不要传 `message`、`parentMessageId`、`editedMessageId`、`regeneratedMessageId` 或 `forceReroute=true`。`targetType/targetId` 仅用于 `AMBIGUOUS_ROUTE` 候选操作；`interactionAction` 仅用于 `AMBIGUOUS_ROUTE` 的 `AUTO_SELECT`，其他 Interaction 禁止传入。`INTENT_CLARIFICATION`可以携带附件；`ROUTE_SWITCH_CONFIRMATION`仅在`approved=true`时可以携带本次显式附件。Agent澄清、审批、拒绝路由切换及其他确认携带附件会在claim前返回参数错误。澄清类 `approved/scope` 可省略，服务端默认 `true/once`；审批、确认和路由切换确认类必须显式传 `approved`。

## 反馈

重新生成回答统一使用 `POST /v1/chat/runs`，并传入 `runMode=REGENERATE_ASSISTANT` 与
`regeneratedMessageId`。这样新回答会作为原 user 消息下的 assistant sibling 保存，前端可以通过
`variants` 和 `path` 接口按版本游标切换。

对 assistant 消息提交点赞或点踩：

```bash
curl -X POST http://localhost:8080/v1/chat/messages/msg_002/feedback \
  -H 'Content-Type: application/json' \
  -d '{
    "runId": "run_xxx",
    "rating": "DISLIKE",
    "reasonCode": "INACCURATE",
    "commentText": "金额汇总不准确",
    "metadata": {
      "clientTraceId": "trace_001"
    }
  }'
```

响应：

```json
{
  "feedbackId": "feedback_xxx",
  "messageId": "msg_002",
  "runId": "run_xxx",
  "rating": "DISLIKE",
  "status": "ACTIVE",
  "reasonCode": "INACCURATE",
  "commentText": "金额汇总不准确",
  "createdAt": "2026-05-17T01:05:00Z",
  "updatedAt": "2026-05-17T01:05:00Z"
}
```

再次对同一消息提交另一个 `rating` 会切换当前反馈；点击已高亮的同一按钮时，前端应调用取消接口：

```bash
curl -X DELETE "http://localhost:8080/v1/chat/messages/msg_002/feedback?runId=run_xxx"
```

取消响应：

```json
{
  "feedbackId": "feedback_xxx",
  "messageId": "msg_002",
  "runId": "run_xxx",
  "rating": "DISLIKE",
  "status": "CANCELLED",
  "reasonCode": "INACCURATE",
  "commentText": "金额汇总不准确",
  "createdAt": "2026-05-17T01:05:00Z",
  "updatedAt": "2026-05-17T01:06:00Z"
}
```

历史消息接口会在 `ChatMessageDto.feedback` 返回当前用户的有效反馈状态。`feedback=null` 表示该消息没有当前反馈，或者反馈已取消。

## 聊天消息分享

### 单轮问答分享

分享用于把某一轮问答固定成可访问快照。前端选择一条完整 `assistant` 消息，调用创建接口：

```bash
curl -X POST http://localhost:8080/v1/chat/messages/msg_assistant_001/share \
  -H 'Content-Type: application/json' \
  -d '{
    "title": "报销流程答复",
    "expiresAt": "2026-06-30T10:00:00Z"
  }'
```

请求字段：

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `messageId` | 是 | Path 参数，必须是当前用户可访问的 `assistant` 消息。 |
| `title` | 否 | 分享标题；为空时服务端使用父 user 问题生成。最多120个Unicode字符且UTF-8不超过256字节，服务端超限时安全截断。 |
| `expiresAt` | 否 | 分享过期时间；为空表示不过期，传入时必须晚于当前时间。 |

前端提交前应同时校验字符数和UTF-8字节数，不能只使用输入框的`maxlength`：

```js
function normalizeShareTitle(value) {
  return String(value ?? "").replace(/\s+/gu, " ").trim();
}

function isShareTitleWithinLimit(value) {
  const title = normalizeShareTitle(value);
  return Array.from(title).length <= 120
    && new TextEncoder().encode(title).length <= 256;
}
```

后端仍执行相同边界的安全截断。创建成功后，前端应使用响应中的`title`作为最终展示值。

创建响应：

```json
{
  "shareId": "share_xxx",
  "title": "报销流程答复",
  "scope": "SINGLE_TURN",
  "visibility": "INTERNAL",
  "status": "ACTIVE",
  "expiresAt": "2026-06-30T10:00:00Z",
  "sourceSessionId": "session_xxx",
  "sourceUserMessageId": "msg_user_001",
  "sourceAssistantMessageId": "msg_assistant_001",
  "sourceRunId": "run_xxx",
  "createdAt": "2026-06-21T05:30:00Z",
  "updatedAt": "2026-06-21T05:30:00Z"
}
```

查看分享：

```bash
curl http://localhost:8080/v1/chat/shares/share_xxx
```

详情响应：

```json
{
  "share": {
    "shareId": "share_xxx",
    "title": "报销流程答复",
    "scope": "SINGLE_TURN",
    "visibility": "INTERNAL",
    "status": "ACTIVE",
    "expiresAt": "2026-06-30T10:00:00Z",
    "sourceSessionId": "session_xxx",
    "sourceUserMessageId": "msg_user_001",
    "sourceAssistantMessageId": "msg_assistant_001",
    "sourceRunId": "run_xxx",
    "createdAt": "2026-06-21T05:30:00Z",
    "updatedAt": "2026-06-21T05:30:00Z"
  },
  "question": {
    "messageId": "msg_user_001",
    "sessionId": "session_xxx",
    "role": "user",
    "content": "报销流程是什么？",
    "runId": "run_xxx",
    "metadataJson": "{\"bizContext\":{\"contextVersion\":1,\"application\":{\"appId\":\"finance-workbench\",\"name\":\"财经作业平台\"}}}",
    "attachments": [
      {
        "documentId": "doc_xxx",
        "name": "invoice.pdf",
        "contentType": "application/pdf",
        "sizeBytes": 1024
      }
    ],
    "createdAt": "2026-06-21T05:29:50Z"
  },
  "answer": {
    "messageId": "msg_assistant_001",
    "sessionId": "session_xxx",
    "role": "assistant",
    "content": "请先提交发票和审批单。",
    "runId": "run_xxx",
    "metadataJson": null,
    "attachments": [],
    "createdAt": "2026-06-21T05:30:10Z"
  },
  "parts": [
    {
      "partId": "part_xxx",
      "messageId": "msg_assistant_001",
      "runId": "run_xxx",
      "partType": "REFERENCE",
      "sourceType": "sourcesDocuments",
      "contentText": "引用文档",
      "title": "引用来源",
      "status": "INFO",
      "channel": "reference",
      "displayHint": "collapsible",
      "visible": true,
      "payload": {
        "referenceType": "sourcesDocuments"
      },
      "partOrder": 1,
      "createdAt": "2026-06-21T05:30:10Z"
    }
  ]
}
```

### 多消息可选分享

前端可以从同一会话的一条消息分支中选择任意 user/assistant 消息。允许只选 user、只选 assistant
或混合选择，因此失败后没有 assistant 的 user 消息也可以单独分享：

```bash
curl -X POST http://localhost:8080/v1/chat/shares \
  -H 'Content-Type: application/json' \
  -d '{
    "sessionId": "session_xxx",
    "messageIds": ["msg_user_001", "msg_assistant_002"],
    "title": "财务分析摘录",
    "expiresAt": "2026-09-01T00:00:00Z"
  }'
```

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `sessionId` | 是 | 所选消息共同所属的会话。 |
| `messageIds` | 是 | 原始数组最多50项；服务端 trim、过滤空项并有序去重，结果至少一项。 |
| `title` | 否 | 默认取第一条非空 user 正文；没有 user 时取第一条非空选中消息。沿用120个Unicode字符及256个UTF-8字节限制。 |
| `expiresAt` | 否 | 为空表示不过期；存在时必须晚于当前时间。 |

服务端会校验所有消息属于当前用户、指定会话及同一条 root-to-leaf 分支，然后按真实消息路径排序。
只保存 `messageIds` 明确选择的节点，不会自动补入其父消息、子消息或两个选择之间的消息。序列化后的
固定快照默认最多 5MiB，超限请求返回400且不会创建分享。

纯 user 分享的创建响应示例：

```json
{
  "shareId": "share_failed_user",
  "title": "本轮执行失败",
  "scope": "SELECTED_MESSAGES",
  "visibility": "INTERNAL",
  "status": "ACTIVE",
  "expiresAt": null,
  "sourceSessionId": "session_xxx",
  "sourceUserMessageId": "msg_failed_user",
  "sourceAssistantMessageId": null,
  "sourceRunId": null,
  "createdAt": "2026-08-02T10:00:00Z",
  "updatedAt": "2026-08-02T10:00:00Z"
}
```

多消息分享详情继续使用 `GET /v1/chat/shares/{shareId}`：

```json
{
  "share": {
    "shareId": "share_selected",
    "title": "财务分析摘录",
    "scope": "SELECTED_MESSAGES",
    "visibility": "INTERNAL",
    "status": "ACTIVE",
    "expiresAt": null,
    "sourceSessionId": "session_xxx",
    "sourceUserMessageId": "msg_user_001",
    "sourceAssistantMessageId": "msg_assistant_002",
    "sourceRunId": null,
    "createdAt": "2026-08-02T10:00:00Z",
    "updatedAt": "2026-08-02T10:00:00Z"
  },
  "question": null,
  "answer": null,
  "parts": [],
  "messages": [
    {
      "messageId": "msg_user_001",
      "sessionId": "session_xxx",
      "parentMessageId": null,
      "nodeOrder": 1,
      "role": "user",
      "content": "分析利润变化",
      "runId": "run_001",
      "metadataJson": null,
      "attachments": [],
      "parts": [],
      "createdAt": "2026-08-02T09:59:50Z"
    },
    {
      "messageId": "msg_assistant_002",
      "sessionId": "session_xxx",
      "parentMessageId": "msg_user_002",
      "nodeOrder": 4,
      "role": "assistant",
      "content": "利润同比增长12%。",
      "runId": "run_002",
      "metadataJson": null,
      "attachments": [],
      "parts": [
        {
          "partId": "part_card_001",
          "messageId": "msg_assistant_002",
          "runId": "run_002",
          "partType": "CARD",
          "sourceType": "specificSceneInfo",
          "contentText": "授权信息",
          "title": "卡片展示",
          "status": "INFO",
          "channel": "card",
          "displayHint": "inline",
          "visible": true,
          "payload": {},
          "partOrder": 1,
          "createdAt": "2026-08-02T10:00:00Z"
        }
      ],
      "createdAt": "2026-08-02T10:00:00Z"
    }
  ]
}
```

`messages[].parts` 只包含创建分享时 `visible=true` 的 Parts，并按 `partOrder` 排序。单轮分享详情保持
原有 `question/answer/parts` 结构，响应中不会出现空的 `messages` 字段。多消息分享创建后仍使用
`POST /v1/chat/shares/{shareId}/deliveries` 发送，不提供新的创建并发送快捷接口。

分享规则：

- 分享必须登录后访问；默认实现允许同租户登录用户查看，后续企业权限由后端 `ChatShareAccessPolicy` 替换。
- 分享是固定快照；原会话后续编辑、重新生成、切换版本、反馈变化不会改变分享内容。
- 单轮快照包含父 user 问题、assistant 正文、问题附件展示快照和 `visible=true` 的 parts；多消息快照按消息保存相同展示数据。
- 快照不包含 feedback、下游原始响应、隐藏/debug parts、Cookie、Authorization 或企业鉴权信息。
- 附件只用于展示名称、类型、大小和 `documentId`，不授予下载权限。
- 会话软删除时，当前用户创建的该会话 ACTIVE 分享会被同步撤销。

发送已有分享到 provider：

```bash
curl -X POST http://localhost:8080/v1/chat/shares/share_xxx/deliveries \
  -H 'Content-Type: application/json' \
  -d '{
    "provider": "welink",
    "targetAccounts": ["u001", "u002"],
    "groupIds": ["g001"],
    "title": "报销流程答复",
    "content": "请查看这条问答分享",
    "language": "zh_CN"
  }'
```

发送请求字段：

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `provider` | 是 | 发送 provider 编码，首版支持 `welink`；未知或未启用 provider 返回明确错误。 |
| `targetAccounts` | 否 | 被分享人账号列表，服务端会去空、去重，并转为 WeLink `targetAccount="u001,u002"`。 |
| `groupIds` | 否 | 被分享群组 ID 列表，服务端会去空、去重，并转为 WeLink `groupID="g001"`。 |
| `title` | 否 | 分享卡片标题；为空时使用 `share.title`。沿用120个Unicode字符及256个UTF-8字节限制，服务端超限时安全截断。 |
| `content` | 否 | 分享卡片正文；严格使用本次请求值，null、空字符串或纯空白均发送空字符串且不回退快照。原始值按JavaScript `length`最多8192，超限返回400；非空值由服务端移除HTML并转换为纯文本，默认最多200个Unicode字符。 |
| `language` | 否 | 前端透传给 provider。 |

`targetAccounts` 和 `groupIds` 至少需要一个非空目标。WeLink 发送时，后端会用
`financeex.share.share-url-prefix + shareId` 生成 `linkUrl`，并使用当前登录用户的 `userId`
作为 `userAccount`。发送记录中的 `content` 与 WeLink 请求完全一致；纯文本转换会删除HTML注释、
`script/style`及其他HTML标签，合并空白，同时保留中文、Emoji、标点、斜杠和数学符号。
WeLink 出站请求会自动设置 `Referer`，默认取 `financeex.share.delivery.providers.welink.base-url`，
也可通过 `financeex.share.delivery.providers.welink.referer` 覆盖。如果分享发送接口请求带有标准
`Cookie` header，后端会把该 Cookie 作为 WeLink 出站 header 透传；前端不要把 Cookie 放入 JSON body，
后端也不会把 Cookie 写入分享快照、发送记录或响应。
分享发送有本机并发保护，默认 `financeex.share.delivery.max-concurrency=20`；超过上限时会返回
`delivery.status=FAILED` 和 `errorCode=SHARE_DELIVERY_BUSY`，分享快照仍保留，前端可稍后重试。
WeLink 调用失败后默认最多重试 3 次，可通过 `financeex.share.delivery.providers.welink.max-retries`
调整，运行时最多按 10 次生效。

发送响应：

```json
{
  "deliveryId": "share_delivery_xxx",
  "shareId": "share_xxx",
  "provider": "welink",
  "status": "SUCCESS",
  "linkUrl": "https://finex.example.com/share/share_xxx",
  "errorCode": null,
  "errorMessage": null,
  "sentAt": "2026-06-21T05:31:00Z",
  "createdAt": "2026-06-21T05:31:00Z",
  "updatedAt": "2026-06-21T05:31:00Z"
}
```

**可选移动端分享地址（服务端配置，前端请求不变）**

```text
FINANCEEX_SHARE_URL_PREFIX=https://ai.finance.huawei.com/eureka/aiassistant/#/snapshot?shareId=
FINANCEEX_SHARE_MOBILE_URL_PREFIX=h5://S013536/html/index.html#/share?shareId=
```

移动配置对应 `financeex.share.mobile-share-url-prefix`，默认空。仅 `provider=welink` 且该配置非空时，
后端将两个前缀分别 trim 后拼接可信分享记录的同一个 `shareId`，完整移动地址按 UTF-8 进行标准Base64编码，
再在Web链接末尾追加 `&welink_open_uri=<Base64>`。不移动 `#`、不补分隔符、不替换占位符，
不使用URL-safe Base64、不换行、不再百分号编码；配置应包含原始地址及必要的 `?shareId=`。

例如 `shareId=share_6b2760e8d7164543876d7dcd37da2d2d` 时，发送响应中的链接字段为：

```json
{
  "linkUrl": "https://ai.finance.huawei.com/eureka/aiassistant/#/snapshot?shareId=share_6b2760e8d7164543876d7dcd37da2d2d&welink_open_uri=aDU6Ly9TMDEzNTM2L2h0bWwvaW5kZXguaHRtbCMvc2hhcmU/c2hhcmVJZD1zaGFyZV82YjI3NjBlOGQ3MTY0NTQzODc2ZDdkY2QzN2RhMmQyZA=="
}
```

已有分享发送及一键创建发送共用该规则，WeLink请求、发送记录和接口响应保留相同的最终 `linkUrl`。
单轮和多消息分享均适用；只创建分享仍不返回链接。移动前缀缺失、null、空白或其他Provider保留原行为。
启用拼接后的链接最多1024个Unicode码点；超限返回现有 `409/CONFLICT` 状态异常响应，不调用Provider、不写发送记录、
不截断链接，已经创建的分享快照不撤销。旧分享快照和发送记录不回填。
Base64不提供加密，WeLink实际识别hash内参数、保留 `+` 字符和唤起H5页面的行为仍需联调确认。

发送失败时，响应仍返回发送记录，`status=FAILED`，并带 `errorCode/errorMessage`。已创建的分享快照不会被删除、撤销或回滚，前端可以再次调用发送接口重试。

一键创建并发送：

```bash
curl -X POST http://localhost:8080/v1/chat/messages/msg_assistant_001/share/deliveries \
  -H 'Content-Type: application/json' \
  -d '{
    "title": "报销流程答复",
    "expiresAt": "2026-06-30T10:00:00Z",
    "provider": "welink",
    "targetAccounts": ["u001"],
    "groupIds": [],
    "content": "请查看这条问答分享",
    "language": "zh_CN"
  }'
```

便捷接口会先创建分享快照，再调用 provider 发送。即使 provider 发送失败，返回中也会包含已创建的 `share`
和 `delivery.status=FAILED`，前端可跳转分享详情或展示重试入口。

便捷接口响应：

```json
{
  "share": {
    "shareId": "share_xxx",
    "title": "报销流程答复",
    "scope": "SINGLE_TURN",
    "visibility": "INTERNAL",
    "status": "ACTIVE",
    "expiresAt": "2026-06-30T10:00:00Z",
    "sourceSessionId": "session_xxx",
    "sourceUserMessageId": "msg_user_001",
    "sourceAssistantMessageId": "msg_assistant_001",
    "sourceRunId": "run_xxx",
    "createdAt": "2026-06-21T05:30:00Z",
    "updatedAt": "2026-06-21T05:30:00Z"
  },
  "delivery": {
    "deliveryId": "share_delivery_xxx",
    "shareId": "share_xxx",
    "provider": "welink",
    "status": "FAILED",
    "linkUrl": "https://finex.example.com/share/share_xxx",
    "errorCode": "WELINK_STATUS",
    "errorMessage": "WeLink 返回状态不是成功值: 500",
    "sentAt": "2026-06-21T05:31:00Z",
    "createdAt": "2026-06-21T05:31:00Z",
    "updatedAt": "2026-06-21T05:31:00Z"
  }
}
```

撤销分享：

```bash
curl -X DELETE http://localhost:8080/v1/chat/shares/share_xxx
```

管理当前用户创建的分享：

```bash
curl "http://localhost:8080/v1/chat/shares?curPage=1&pageSize=20"
```

`pageSize` 默认20、最大100。该接口只读取分享元数据，不返回 `snapshot_json` 对应的
`question/answer/parts/messages`；需要查看固定快照时调用分享详情接口。

分页响应：

```json
{
  "items": [
    {
      "shareId": "share_xxx",
      "title": "报销流程答复",
      "scope": "SINGLE_TURN",
      "visibility": "INTERNAL",
      "status": "ACTIVE",
      "expiresAt": null,
      "sourceSessionId": "session_xxx",
      "sourceUserMessageId": "msg_user_001",
      "sourceAssistantMessageId": "msg_assistant_001",
      "sourceRunId": "run_xxx",
      "createdAt": "2026-06-21T05:30:00Z",
      "updatedAt": "2026-06-21T05:30:00Z"
    }
  ],
  "curPage": 1,
  "pageSize": 20,
  "totalRows": 1,
  "totalPages": 1
}
```

## WebSocket 协议

本节说明连接与恢复规则；按实际消息外层封装的场景示例见
[WebSocket 场景手册](websocket-response-examples.md#s01)。特别注意：

- `presence` 更新命令使用 `state`，不是 `presence`；`connect` 才使用 `presence`。
- `subscribe.reply.recovered` 仅表示 `afterSeq > 0`，`reply.lastSeq` 回显请求游标，不表示补发完成或最新数据库水位。
- `streamItemId` 当前为 `evt_<sequence>`；`message.completed` 不等于 Run 终态。
- `run.waiting_user` 后发送 `done` 并退订该 topic；`run.async_running` 不发送 `done`，可继续监听回调。
- 等待态 Stop 没有活动续跑时只取消 Interaction，不额外向旧 Run 发送 `run.cancelled`；按 REST 结果及 `stream-status` 更新卡片。

WebSocket 是用户级长连接，切换会话时不需要重建连接，也不要求释放其他会话的 run topic。
同一连接可以同时订阅多个 session 的多个 run topic，服务端会在订阅前校验 topic 归属，
并在输出前校验 `topicId/runId/sessionId` 一致。前端收到 `message` envelope 后必须按
`payload.sessionId` 分发到对应会话面板；单会话页面如果不想继续接收后台会话输出，可以主动
`unsubscribe(topicId)`。

服务端不会信任 Redis Pub/Sub 或本机 live source 的 payload。所有 WebSocket/Event Resume 输出都来自
已经落库的 ChatEvent，补发查询使用 `tenantId/userId/sessionId/runId` 联合条件；如果实时通道
收到 topic 与 `runId/sessionId` 不一致的事件，会直接丢弃并记录日志。

后端同时支持 WebFlux 和 Servlet/MVC 两种 WebSocket 服务端入口。企业框架引入
`spring-boot-starter-web` 后，应用通常会以 MVC/Servlet 模式启动，此时 WebSocket 仍然使用
同一条 `/v1/chat/ws` 协议路径，只是上下文根应来自 `server.servlet.context-path`。
MVC/Servlet 模式下，后端会在 WebSocket handshake 阶段读取企业权限上下文并固化用户身份；
连接建立后的 subscribe、unsubscribe 不再读取 ThreadLocal。因此前端只需要确保握手请求
携带企业鉴权 cookie/header，协议消息体中不要传 tenantId/userId。

企业 Cookie 有两类用途：请求入口身份解析，以及在进入可信下游 adapter 时透传给 Relay、DomainAgent 或 api-store 文档上传服务。透传只发生在创建 run、stop run 和配置允许的文档上传 HTTP 入口；WebSocket subscribe、Event Resume、历史查询、文档下载等接口不会把 Cookie 继续转发给下游 Agent。

生产环境必须配置 `financeex.websocket.allowed-origin-patterns` 为企业前端域名，避免 Cookie
鉴权场景下的跨站 WebSocket 滥用。服务端还会限制单用户连接数、单连接
订阅数、单 topic 本机订阅数、控制消息大小、出站队列和空闲时间；超限时会返回明确错误并关闭
连接或取消订阅。

实时事件来源由 `financeex.chat-stream.live-source-mode` 控制，生产默认 `redis-only`：WebSocket 和
run 级 Event Resume live tail 只消费 Redis Pub/Sub，避免本机 local sink 与 Redis 双源合并导致
同一 topic 乱序。`merge` 仅用于兼容排障，`local-only` 仅用于单机调试；可靠恢复始终以
`/events/resume` 从事件表补发为准。

### 连接

```js
const ws = new WebSocket("ws://localhost:8080/v1/chat/ws");

ws.onopen = () => {
  ws.send(JSON.stringify({
    id: "1",
    type: "connect",
    presence: "foreground"
  }));
};
```

服务端回复：

```json
{
  "id": "1",
  "type": "reply",
  "reply": {
    "type": "connect",
    "connectionId": "xxx",
    "presence": "foreground"
  }
}
```

### 订阅 run topic

```js
ws.send(JSON.stringify({
  id: "2",
  type: "subscribe",
  topicId: runStart.streamTopicId,
  afterSeq: runStart.firstSeq
}));
```

`afterSeq` 表示“客户端已经处理到的最大事件序号”。`POST /v1/chat/runs` 已经把 `run.started` 的 `firstSeq` 返回给前端，因此首订阅通常可以使用 `afterSeq=firstSeq`；刷新或复制页签时应使用本地保存的 `lastSeq`。服务端会先按 `runId + afterSeq` 补发历史事件，再接入实时事件。订阅成功回复：

```json
{
  "id": "2",
  "type": "reply",
  "reply": {
    "type": "subscribe",
    "topicId": "chat-run-run_xxx",
    "recovered": true,
    "lastSeq": 12001
  }
}
```

实时消息 envelope：

```json
{
  "type": "message",
  "topicId": "chat-run-run_xxx",
  "offset": "12002",
  "payload": {
    "type": "conversation-turn-stream",
    "payload": {
      "type": "stream-item",
      "conversationId": "session_xxx",
      "turnId": "run_xxx",
      "streamItemId": "evt_12002",
      "serverTimestampMs": 1770000000000,
      "encodedItem": {
        "encoding": "chat-event-json-v1",
        "event": "message.delta",
        "data": {
          "runId": "run_xxx",
          "sessionId": "session_xxx",
          "sequence": 12002,
          "type": "message.delta",
          "payload": {
            "delta": "这里是增量文本"
          }
        }
      }
    }
  }
}
```

heartbeat 和 done 使用同一个 envelope，不携带 `encodedItem`，也不推进 `offset`：

```json
{
  "type": "message",
  "topicId": "chat-run-run_xxx",
  "payload": {
    "type": "conversation-turn-stream",
    "payload": {
      "type": "heartbeat",
      "conversationId": "session_xxx",
      "turnId": "run_xxx",
      "lastSeq": 12002,
      "serverTimestampMs": 1770000005000
    }
  }
}
```

事件类型：

| 事件类型 | 说明 | 前端处理 |
| --- | --- | --- |
| `run.started` | run 已创建，新增`payload.userMessageId` | 记录running及user消息关联；兼容旧事件缺少字段 |
| `run.async_running` | DomainAgent已转入后台任务；包含`assistantMessageId/expiresAt` | 保持会话运行中、禁用新Query并保留stop；结束当前Run Resume但不要按终态处理 |
| `run.async_result_started` | DomainAgent后台任务开始回填结果；包含`resultMode/assistantMessageId/messageReady` | `APPEND`保留当前展示，`REPLACE`先清空当前assistant正文及当前run的Parts，再消费后续标准事件 |
| `run.async_finished` | DomainAgent后台任务完成或失败；包含`status/assistantMessageId/messageReady` | 清除异步运行展示，随后按`message.completed`和run终态关闭本轮 |
| `message.delta` | assistant 文本增量 | 追加 `payload.delta` 到当前 assistant 消息 |
| `message.snapshot` | assistant 回答快照，例如 Relay `type=agent,is_streaming=false` 或 `type=generate-response` | 使用 `payload.content` 替换当前 assistant 草稿，不要追加；历史消息会把每个 snapshot 保存为 `MESSAGE_SNAPSHOT` part |
| `runtime.progress` | 运行进度文本，例如 ChatService `route-progress`、Relay `relay-progress` | 展示到运行进度区域，不要拼入 assistant 正文 |
| `runtime.metadata` | 下游 Runtime 元数据，例如 `project_home`、`available-modes` | 更新运行态面板、工作区链接或模式列表，不要拼入 assistant 正文 |
| `runtime.agent` | 下游 agent 调用生命周期，例如 `agent-call` | 展示当前 agent、模型和任务信息 |
| `runtime.thinking` | 下游思考过程开始/结束 | 展示思考状态或可折叠过程 |
| `runtime.tool` | 下游工具调用过程，例如 `tool_call_streaming` | 展示工具名、输入预览和调用状态 |
| `runtime.reference` | 引用来源、网站引用、文件引用或安全 URL 信息 | 展示引用面板，不要拼入 assistant 正文 |
| `runtime.card` | 下游卡片资源或结构化卡片信息；DomainAgent URL 卡片可附带 `mobileCardUrl` | 展示卡片，不要拼入 assistant 正文 |
| `runtime.event` | 未识别但合法的下游 Runtime JSON 事件 | 按 `payload.channel/displayHint/sourceType` 兜底展示，不要拼入 assistant 正文 |
| `message.completed` | assistant 消息结束 | 可停止当前消息输入光标 |
| `run.completed` | 本轮 run 正常结束；若 `payload.messageReady=true`，`payload.assistantMessageId` 即可作为点赞/点踩目标 | 关闭 loading，保存 latestSeq，并用 `assistantMessageId` 绑定当前回答的反馈按钮 |
| `run.waiting_user` | 本轮进入等待用户交互状态，可能是意图澄清、Agent questionnaire、审批/确认或路由切换确认 | 关闭当前 loading，展示对应卡片；后续调用 `POST /v1/chat/runs(runMode=CONTINUE_INTERACTION, interactionId)` 续接 |
| `run.failed` | 本轮 run 失败 | 展示错误信息，关闭 loading |
| `run.cancelled` | 用户停止本轮回答；若 `payload.messageReady=true`，`payload.assistantMessageId` 即为 partial assistant 反馈目标 | 展示已停止，关闭 loading，并在有反馈目标时启用点赞/点踩 |

DomainAgent异步任务先输出`run.async_running`。无结果回调保持
`run.async_finished -> message.completed -> run.completed/run.failed`；有结果回调固定为
`run.async_result_started -> 标准业务事件 -> run.async_finished -> message.completed -> run.completed/run.failed`。
纯`message.completed/agent.async_finished`回调帧仍按无结果处理，不会发送`run.async_result_started`，
即使下游指定`REPLACE`也不要清空已有展示；同帧携带正文、卡片或引用时才按业务结果处理。
`run.async_running`不是终态，不会伴随`message.completed`、`run.completed`或SSE `done`。

ChatService 会在 Runtime adapter 边界把下游 Relay 的 plain text、JSON chunk 或 SSE-like `data:` chunk 归一化成上表事件。下游原始响应不再单独持久化；Relay JSON frame 会作为标准事件的 `payload` 保存、推送和恢复。Relay payload 保留原始字段名和嵌套结构，后端只额外补充 `source=relay`、`sourceType=<Relay原始type>`、`runtimeSessionId`，前端可以按 Relay 接口文档解析 payload。

Relay WebSocket 始终使用短连接：每个 run 新建下游 WS，先发送 `config`，首轮 `config.sessionId` 使用 ChatService `sessionId`，只以 `session-ready` 作为 config 阶段唯一完成信号。adapter 会将 `session-ready` 转成 `runtime.metadata`，payload 保留原始 `session_id/session_mode` 等字段，并补充 `runtimeSessionId` 用于回填 run/RuntimeBinding 的真实会话 ID；其他配置阶段初始化响应会被隔离。`/runs` 入口会通过服务端 `TraceContextProvider` 捕获当前 traceId，存在时发送到 `config.traceId`；普通问答随后还会把同一个值发送到顶层 `user-message.traceId`。该上下文不由前端提供、不持久化，前端 metadata 中同名 `traceId` 会被移除。adapter 把 `/v1/chat/runs.metadata` 中其余非敏感业务扩展作为 `user-message.metadata` 透传给 Relay；Cookie、token、Authorization、secret、password 等敏感 key 会被递归移除。Relay 出站 metadata 会由后端补充 `globalUserId` 和 `userAccount`，来源为入口固化的 `UserContext`，前端不需要传入且同名字段会被后端身份覆盖。本轮输出结束后释放物理连接；如果本轮正常`run.completed`，Delegate Binding转为`RESUMABLE`，下次普通提问重新路由；专家Binding保持ACTIVE，下一轮优先用原真实session ID发送`resume`。如果本轮进入 `AGENT_CLARIFICATION` 等待态，则保留 active RuntimeBinding，后续 `CONTINUE_INTERACTION` 新建短连接并发送 `config(RESUME) -> approval-response`，新的入口 traceId 只进入 config，不修改 approval-response。配置阶段若收到 `clear-session` 或明确的 session not found/corrupted，会永久取消该 binding 并让本轮失败；普通 `error/session-mismatch` 仍直接失败但不会在同一 run 内自动改发 `new`。`user-message` 后会丢弃回答开始前的前置 `session-state=idle/ready/running/agent_thinking` 和迟到 `config`；`relay-start` 或首个业务帧会打开回答阶段，`session-state=completed/waiting_user_input/paused` 即使没有前置业务帧也可闭合空输出轮次。普通问答阶段按 `FINANCEEX_RELAY_WS_HEARTBEAT_INTERVAL` 定时发送 `{ "type": "heartbeat" }`，`heartbeat-response` 不写入事件表、不推送前端；任意业务帧或 `heartbeat-response` 都会刷新活跃时间，超过 `FINANCEEX_RELAY_WS_HEARTBEAT_RESPONSE_TIMEOUT` 无回包时，本轮转为 `run.failed` 并尽力发送 `stop_all_agents`。`FINANCEEX_RELAY_WS_CONFIG_HANDSHAKE_TIMEOUT` 分别约束 HTTP Upgrade opening handshake 和 Upgrade 后的 `config -> session-ready`，每个阶段独立计时；opening 超时会取消待升级连接并以 `RELAY_WS_CONFIG_TIMEOUT` 结束普通或 Interaction run。其他 WS 配置继续分别约束最长运行、stop ack、控制连接空闲和单帧大小。这些配置不改变前端协议，也不负责拆分超大事件。Relay `approval-request(operation_type=questionnaire)` 会创建 `AGENT_CLARIFICATION` Interaction 等待态并输出 `run.waiting_user`；该帧本身会闭合当前用户轮次。单独的 `session-state=waiting_user_input` 仍只作为本次下游连接终态；`session-state=paused` 仅作为 stop 确认。

终态规则以本次统一协议为准：业务消息发送后，终态 `session-state` 即使前面没有 `relay-start`
或正文事件也会被推送并闭合空输出轮次。前端不得自行等待 `agent-call(false)` 或
`generate-response(is_final=true)`。

上一段的 `session-ready/user-message` 描述适用于 Delegate。Domain Expert 还接受明确包含 `Ready to chat` 的 system config 帧，并发送带动态 `roleName` 的 `chat_expert`；专家 Profile 和角色不出现在公开请求字段中。Delegate完成后保留RESUMABLE，专家完成后保持ACTIVE并优先续接；存量专家RESUMABLE不会自动激活，只有再次命中匹配档案后恢复。问卷续接只发送 `approval-response`。Delegate 与专家均只在终态 `session-state=completed/waiting_user_input/paused` 后闭合；`idle`、`agent-call(false)`、`generate-response(is_final=true)`、`stream-complete/[DONE]` 均不得让前端提前结束本轮。

等待用户输入后的续接统一从 `POST /v1/chat/runs` + `runMode=CONTINUE_INTERACTION` 进入。普通 `INTENT_CLARIFICATION` 属于路由阶段，会把回答保存为独立 user 消息并继续调用 intent-agent，下一轮问题或最终回答也保存为新的 assistant；`AMBIGUOUS_ROUTE` 是例外，指定候选或代选时跳过 intent-agent，输入“其他”时才重新调用，并始终复用原 assistant。`AGENT_CLARIFICATION` 属于 Runtime 执行阶段，由 `AgentRuntimeInteraction` 承载并继续复用原 assistant，当前 Relay WebSocket adapter 会发送 Relay `approval-response`；`ROUTE_SWITCH_CONFIRMATION` 属于 ChatService 路由确认，新交互在用户同意后调用 Intent 并执行结果；存量无阶段标记的交互仍执行已保存候选，不重复 Intent。

| 事件类型 | 标准 payload |
| --- | --- |
| `message.delta` | Relay 原始字段 + `{ "source": "relay", "sourceType": "agent", "runtimeSessionId": "可选", "delta": "增量文本" }` |
| `message.snapshot` | Relay 原始字段 + `{ "source": "relay", "sourceType": "generate-response/agent", "runtimeSessionId": "可选", "content": "完整最终回答" }` |
| `runtime.progress` | Relay 原始字段 + `{ "source": "relay", "sourceType": "relay-progress/plan-update/approval-result/approval-response/..." }` |
| `runtime.metadata` | Relay 原始字段 + `{ "source": "relay", "sourceType": "session-ready/session-state/project-home/available-modes/...", "runtimeSessionId": "可选" }` |
| `runtime.agent` | Relay `agent-call` 原始字段 + `{ "source": "relay", "sourceType": "agent-call", "runtimeSessionId": "可选" }` |
| `runtime.thinking` | Relay `agent-reasoning/thinking-*` 原始字段 + `{ "source": "relay", "sourceType": "Relay原始type" }` |
| `runtime.tool` | Relay `tool-call-streaming/tool-execution/tool-structured-result` 原始字段 + `{ "source": "relay", "sourceType": "Relay原始type" }` |
| `runtime.reference` | Relay 引用/来源类原始字段 + `{ "source": "relay", "sourceType": "url-moderation/search-result-groups/content-references/..." }` |
| `runtime.card` | Relay `approval-request`、`expert_rejection` 或 `skill-card-broadcast` 原始字段，补充 `source=relay` 和对应 `sourceType`；domain-agent 卡片仍按 DomainAgent payload 规则返回 |
| `runtime.event` | 未识别合法 Relay JSON 原始字段 + `{ "source": "relay", "sourceType": "未知下游 type" }` |
| `message.completed` | `{ "status": "MESSAGE_COMPLETED", "finishReason": "可选", "runtimeSessionId": "可选", "agentSessionId": "可选" }` |
| `run.failed` | `{ "code": "错误码", "message": "错误说明", "recoverable": "可选", "recoveryOptions": "可选" }` |

Relay 映射规则：

- `type=agent,is_streaming=true` 且存在 `content/context` 时，默认映射为 `message.delta`，前端追加 `payload.delta`。
- `type=agent,is_streaming=false` 且存在 `content/context` 时，映射为 `message.snapshot`，这是更权威的回答快照；前端用 `payload.content` 替换当前草稿。
- `type=generate-response` 且存在 `content` 时映射为 `message.snapshot`，用于以 Relay 最终完整总结覆盖前面的流式草稿；它本身不代表 run 完成，仍等待终态 `session-state`。
- run 结束保存历史消息时，所有 `message.snapshot` 会按接收顺序进入 `parts[]`，partType 为 `MESSAGE_SNAPSHOT` 且默认 `visible=false`；assistant `content` 和最终 `ANSWER` part 仍使用最后一个 snapshot。
- 纯文本 `steam-complete`、`stream-complete`、`stream_complete`、`stream.complete`、`stream-completed`、`[DONE]` 不结束正式 Relay WebSocket 轮次；adapter 会过滤兼容 normalizer 产生的中间完成事件。
- `relay-start/relay-progress/relay-end/clarified-query/plan-update/subagent-plan-created/subagent-subtask/approval-result/approval-response` 映射为 `runtime.progress`；`session-ready/session-state/project-home/available-modes/self-evolution-status/token-update` 映射为 `runtime.metadata`；Relay WebSocket 的 `heartbeat-response` 在 adapter 内部过滤；所有 `agent-call` 都映射为 `runtime.agent`；`agent-reasoning/thinking-operation-*/thinking-content-update` 映射为 `runtime.thinking`；工具和引用事件保持现有映射；`approval-request` 与 `expert_rejection` 映射为 `runtime.card`。`expert_rejection` 不触发 DomainAgent 拒答重路由，仍等待终态 `session-state`。
- ChatService 在调用意图服务前会先推送一条 `runtime.progress`：`payload.source=intent-agent`、`payload.sourceType=intent-start`、`payload.stage=intent_calling`、`payload.message=正在识别问题意图`。该事件只用于等待态提示，不包含意图 prompt、history 或原始响应。SSE 模式下，意图服务的 `progress` 继续映射为 `runtime.progress(sourceType=intent-progress)`，`delta` 映射为 `runtime.thinking(sourceType=intent-delta)`，payload 带 `attempt/maxAttempts`；标准 SSE `: ping` 和未知事件不推送。`intent-start/intent-progress/intent-delta` 可通过实时流和 Event Resume 获取，但不进入历史消息 `parts[]` 或分享快照。只有完整 `result` 参与原有路由并产生 `sourceType=intent-result`，该结果仍保存为历史 part，最终以 `run.completed/run.waiting_user/run.failed` 判断本轮结果。
- DomainAgent `cardUrl` 帧的可选 `mobileCardUrl` 原样进入 `runtime.card.payload`，不会替换原 `cardUrl`，也不改变 `sourceType/cardType/cardSources`。移动端优先使用有效的 `mobileCardUrl`，缺失、null 或空白时沿用原卡片处理策略；服务端不按 channel 选择或加载地址。FULL 的历史 `CARD` Part、Event Resume 和新建分享快照保留该字段，异步回调采用相同映射；no-store 不增加业务留存。不回填旧记录，仅含 `mobileCardUrl` 的帧不新增卡片识别。示例见 [DomainAgent协议](domain.md#url-卡片的移动端地址) 和 [WebSocket手册](websocket-response-examples.md#s02)。
- DomainAgent 的独立 `type=think/tool` 帧分别输出 `runtime.thinking/runtime.tool`，`sourceType=think/tool`。前端直接读取 `thinkState/thinkTitle/thinkContent/thinkTime` 或 `toolTitle/toolMatchRes`，payload 不新增 `status/title/text/toolName`。无状态的 think 增量不补造 start；tool 不推断执行成功或结束。`toolMatchRes` 保留原类型，字符串不自动解析。历史已有 Part 展示字段独立派生：THINKING 状态为 STARTED/STREAMING/COMPLETED，TOOL 沿用 STREAMING；标题和摘要不回写 payload。FULL 的历史、Resume、新建分享及异步回调复用此映射，no-store 仅实时推送；思考、工具均不拼入正文。旧 `state=THINKING`、`content.think` 和 Relay 字段保持原规则，不能要求所有思考事件都含同一组字段。详见 [独立帧协议](domain.md#独立-thinktool-帧) 和 [完整示例](websocket-response-examples.md#domain-think-tool)。
- DomainAgent 新 `type=think` 的历史 Part 展示 `title` 统一使用系统默认“思考过程”，不提取下游标题。完整业务标题仍在 `payload.thinkTitle`；`contentText` 优先使用非空 `thinkContent`，其次使用 `thinkTitle`，不截断。实时事件及Resume保持原值，其他来源和旧思考格式保持原规则；不回填旧历史或改写已有分享快照。
- Relay WebSocket 中 `approval-request(operation_type=questionnaire)` 是 Interaction 等待信号，adapter 会在输出对应 `runtime.card` 后闭合当前用户轮次，由应用层生成 `run.waiting_user`。
- Relay `skill-card-broadcast` 每帧映射为一条 `runtime.card`，`payload.source=relay`、`payload.sourceType=skill-card-broadcast`。`cardType=url` 携带 `cardUrl`，`cardType=diyCardScene` 携带 `diyCardScene`；原始 `cardSources/message/min_selections/isSkillDiy`、实例、会话、版本字段及嵌套业务数据按现有脱敏规则保留。前端按 `cardType` 渲染，按事件顺序消费两帧，不拼入 assistant 正文，不因出现选项而进入 Ask User 等待。
- FULL 模式下，技能广播保存为两条独立可见 `CARD` Part（`sourceType=skill-card-broadcast,channel=card,displayHint=inline,visible=true`）。Event Resume 返回同样的 `runtime.card`；新建单轮分享的 `snapshot.parts` 和多消息分享的 `snapshot.messages[].parts` 包含对应卡片和脱敏后的完整 payload。分享页需支持 `url/diyCardScene` 渲染，外部脚本可访问性及交互另行联调。no-store 和敏感信息 Relay 的过滤规则不变；旧隐藏 Part 及已有固定分享快照不自动转换。
- `tool-structured-result` 是 Relay 内部工具调用的结构化结果，本轮不再拆分 `result_data/resultData.widget.data`，统一作为 `runtime.tool` 输出。payload 完整保留原字段，`result_data.is_last=true` 不表示本轮完成；只认终态 `session-state`，WebSocket 正常关闭但缺少终态帧会被视为 Relay 协议异常。
- domain-agent DomainAgent 指定调用响应中，`content` 的 `<think>...</think>` 片段映射为 `runtime.thinking`，不会拼入 assistant 正文；非 think 内容映射为 `message.delta`。实时流仍按原始事件顺序处理；历史正文若存在“非空正文A -> DomainAgent思维链 -> 非空正文B”，服务端返回 `正文A<!--DOMAIN_AGENT_CONTENT_SEGMENT-->正文B`，前端应在渲染历史消息前按完整标识分割。连续思维链只产生一个标识，开头或结尾不会产生空段；标识会随历史正文进入分享、搜索及下游短期上下文。独立流式 `contentAgent` 是自定义卡片内部 MD，每帧映射为 `runtime.card`，payload 固定包含`source=domain-agent`、`sourceType=contentAgent`、`cardType=contentAgent`、`cardSources=[contentAgent]` 和原始 `contentAgent`；空串及 `<think>` 标记也原样推送，前端按同一 run 的事件顺序追加到最近的自定义卡片，不得拼入普通回答正文。历史消息会把同一段连续片段合并为一个可见 `CARD` part，合并内容只保存在 `payload.contentAgent`，`contentText` 为 `null`；DomainAgent 拒答或新结构化卡片会结束当前聚合段，后续Agent的内容生成新Part。`traceId/sessionId/messageId` 映射为 `runtime.metadata`；单独出现的 `intent/domainAgentId` 映射为 `runtime.metadata`；如果 `intent/domainAgentId` 与某个卡片字段同帧出现，则一起放入 `runtime.card`。当前 domain-agent 协议下 `cardUrl/diyCardScene/cardList/openCard/specificSceneInfo` 通常不会在同一个 chunk 中同时出现，因此卡片事件会保留原始 `sourceType`，例如 `diyCardScene`、`openCard` 或 `specificSceneInfo`；服务端仅保留 `sourceType=domain-agent-card/cardType=mixed` 作为非预期混合帧的防御兜底。`specificSceneInfo` 位于 `payload.specificSceneInfo`，对应历史 `CARD` part 默认可见并进入新创建的分享快照。`processResult` 映射为 `runtime.progress`，`searchList/sourcesDocuments` 映射为 `runtime.reference`，`endFlag=true` 映射为 `message.completed`。
- 启用DomainAgent异步任务协议后，ChatService会在请求根节点补充可信`runId`。DomainAgent返回独立帧`{"type":"agent.async_started","message":"任务已转入后台执行"}`时，当前HTTP响应流结束，但run保持`RUNNING`并发出`run.async_running`。前端可继续保留原Run topic WebSocket；刷新后的Run Resume在该边界完成，不保持长连接。后台回调可只通知终态，也可回填APPEND/REPLACE结果；前端不调用该企业网关ACL保护的内部接口。若实时发布发生在客户端断线期间或提交后发布失败，前端重新进入会话时使用最后成功处理的sequence执行Run Resume，并以历史assistant正文和Parts为最终事实。
- DomainAgent独立返回`type=recommended_questions`且`recommendedQuestions`为数组时，映射为`runtime.card`；payload固定包含`sourceType=recommended_questions`、`cardType=recommendedQuestions`、`cardSources=[recommendedQuestions]`以及完整推荐问，并保留下游`conv_id/run_id/seq`。下游`run_id/seq`仅为卡片业务字段，不参与ChatService的runId和事件sequence。`openCard`同帧返回推荐问时继续保持`openCard`卡片分类，数组顺序、嵌套`metadata`及业务扩展字段保持不变。
- DomainAgent `searchList`同帧返回的`metadata`保存在同一个`runtime.reference.payload.metadata`中，不额外生成metadata事件；`sourcesDocuments/sourceDocuments`保持原有映射。
- 当 domain-agent 的 `diyCardScene/openCard/specificSceneInfo/searchList/sourcesDocuments/processResult` 等结构化对象跨多个网络 DataBuffer 到达时，服务端会在默认 `256KB` 的单帧上限内完成增量 UTF-8 解码和 JSON 闭合，再输出一个完整的 `runtime.card`、`runtime.reference` 或 `runtime.progress`。前端直接读取标准 payload，不再按 `fragment/itemId/delta/complete` 重组 DomainAgent 对象；超出单帧上限的响应会失败且不会输出残缺事件。
- 未识别合法 Relay JSON 映射为 `runtime.event`，payload 仍保留脱敏后的原字段，不再包一层 `sourcePayload`。
- Relay 原始 `type` 不会成为 ChatService 顶层 `type`，只会作为 `payload.sourceType` 等受控字段返回。

当前生产版本按下游标准事件原粒度输出 `message.delta`，前端只需要按 `seq`
顺序追加 `payload.delta`，不要假设一个 delta 等于一个 token，也不要依赖任何 Relay 私有字段。
历史消息中，最终正文保存在 `ChatMessageDto.content`；过程信息通过
`ChatMessageDto.parts` 返回，刷新会话后也可以回显思考、工具、进度和 agent 调用过程。

### 对话中的任务和日程卡片

领域 Agent 返回 `type=task` 或 `type=activity` 时，当前 Run 的 WS 和 Event Resume 使用 `runtime.card`。从 `encodedItem.data.payload` 读取卡片，按 `cardType` 选择渲染方式。下表展示两种最小输入对应的事件载荷。

| Agent 数据帧 | `runtime.card` 的 `payload` |
| --- | --- |
| `{"type":"task","taskId":"task_123"}` | `{"source":"domain-agent","sourceType":"task","cardType":"task","cardSources":["task"],"taskId":"task_123"}` |
| `{"type":"activity","activityId":"act_123"}` | `{"source":"domain-agent","sourceType":"activity","cardType":"activity","cardSources":["activity"],"activityId":"act_123"}` |

在 `FULL` 留存模式下，历史消息 `parts[]` 中每张卡片对应一个 `partType=CARD`、`visible=true`、`displayHint=inline` 的条目。按 `partOrder` 遍历，使用 `part.payload` 复用实时渲染逻辑。`part.contentText` 优先展示 `title` 或 `name`，缺省时显示对应 ID。纯卡片消息的 `content` 为空，仍需渲染卡片。仅保存占位回答时，业务卡片只实时推送。

打开卡片时按对应 ID 调用现有详情接口，以接口返回的可见范围为准。全局 WS 仍通过 `task.created` 和 `activity.created` 通知资源创建，前端无需据此再向对话插入卡片。

**异步待办与当前 Run 的任务卡片不同。** 绑定会话会收到一条独立 assistant 回答，不依赖 Run topic。订阅用户通知后，收到 `session.card.updated` 时按 `data.sessionId` 和 `data.messageId` 插入或替换 `data.message`，不重复追加。可见的 `CARD` Part 位于 `answer` 频道。其 `payload.diyCardScene` 是完整的步骤待办或历史单项，含 `taskId`、`stepId`、`cardId`、业务类型和状态。待办读单项的 `data`；历史只读展示 `resultData ?? displayData`，无需再次合并。渲染地址仅使用服务端配置的外层 `payload.cardUrl`。仅 `workbenchStatus=PENDING` 且 `canHandle=true` 时允许办理。撤回或关闭后保留有权查看的原表单；若 `unavailable=true`，立即清除旧卡面。只收到 ID 或断线重连时重读历史。完整报文见[工作台前端联调说明](architecture/workbench/workbench-frontend-integration.md)。

会话通知和历史中的人工卡与分组摘要都从 `payload.diyCardScene` 读取当前任务的 `taskTitle`、`taskStatus` 和 `responsibleAgent.name`。任务启动后，分组摘要还返回整单的累计秒数 `elapsedSeconds`。人工卡在待办和历史中均省略该字段。

**分组摘要**沿用上述通知和历史入口，`payload.diyCardScene.type=GROUP_SUMMARY`，展示同一对象中的 `groupId`、`title` 和 `summary`。`taskId` 指向所属任务，`stepId` 指向组内首个未移除步骤（按 `sortOrder`、`stepId` 升序），空组返回 `stepId: null`。每组一条只读回答，不用任务 topic 构造重复消息。

### 本次执行耗时

新生成的`run.completed/run.waiting_user/run.failed/run.cancelled`在开始时间可用时携带
`payload.runDurationMs`，类型为非负整数，单位毫秒。前端建议显示“本次执行耗时”，可按展示需要换算为秒。
不要使用Intent的`latencyMs`替代，也不要按收到事件的时间重新计算或跨Run相加。

- 从当前Run创建计时，包含Execution初始化、Intent、全部技能调用、重试及拒答重路由；仅澄清也有耗时。
- 不含Run创建前的附件解析、记忆准备，以及终态提交后到前端收到消息的网络时间。
- 进入WAIT即冻结该Run耗时；等待态Stop不重新计时。用户回答/确认、候选切换和重新生成产生的新Run独立计时。
- DomainAgent异步任务保持原Run计时，包含后台执行及等待回调；`run.async_running/async_finished`不新增耗时字段。
- FULL/no-store沿用控制事实留存；WebSocket及Event Resume返回已保存的相同值。
- 启动响应、`run.started`和`stream-status`不增加计时字段。本轮不提供运行中计时/刷新恢复计时的协议。

历史`/messages`复用已有`metadataJson`返回，解析后读取`runDurationMs`。Interaction复用同一assistant时，
该值更新为消息当前关联Run的耗时，不是累计耗时。未保存assistant的失败不额外生成消息；字段缺失表示
未知或旧数据，前端不要按0显示。不回填旧历史或旧事件，不更改其他metadata。

```json
{
  "role": "assistant",
  "runId": "run_b",
  "metadataJson": "{\"skillId\":\"skill_a\",\"runDurationMs\":12580}"
}
```

### 本地消费游标

前端每处理完一个 `stream-item` 事件后，应在本地保存当前会话的最大 `sequence`，用于后续
`/events/resume?afterSeq=...`。服务端不再接收 WebSocket 消费确认命令，也不保存服务端消费游标；
如果旧前端继续发送消费确认 command，服务端会按不支持的 WebSocket command 返回 `BAD_WS_MESSAGE`。

这个本地游标只能代表当前页面或当前前端存储已经渲染到哪里。恢复 active run 时仍建议从
`activeRunFirstSeq - 1` 打开 run 级事件恢复；该事件恢复连接会补发历史并继续 tail live 事件直到 run 终态。
事件事实源始终是 `fin_ex_chat_event_t`。

### 取消订阅和前后台状态

```js
ws.send(JSON.stringify({
  id: "4",
  type: "unsubscribe",
  topicId: "chat-run-run_xxx"
}));

ws.send(JSON.stringify({
  id: "5",
  type: "presence",
  state: "background"
}));
```

WebSocket 不接受 `{"type":"chat"}` 或旧 `CreateChatRunRequest`。发送旧聊天请求会得到 `BAD_WS_MESSAGE`。

如果服务端检测到当前连接收到乱序实时事件，会返回恢复提示而不是静默丢弃：

```json
{
  "type": "error",
  "topicId": "chat-run-run_xxx",
  "offset": "12019",
  "code": "RECOVER_REQUIRED",
  "message": "实时事件需要恢复，请使用 Event Resume 从 afterSeq=12018 补齐",
  "details": {
    "reason": "SEQ_ROLLBACK",
    "topicId": "chat-run-run_xxx",
    "recoveryAfterSeq": 12018,
    "actualSeq": 12019,
    "highestDeliveredSeq": 12021,
    "lastSentSeq": 12021
  }
}
```

收到 `RECOVER_REQUIRED` 后，前端应暂停该 topic 的实时拼接。错误详情存在 `recoveryAfterSeq` 时直接使用
该值调用 Event Resume；字段缺失时才回退本地最近成功处理的 `lastSeq`。补发期间继续按
`sessionId + sequence` 去重，完成后再按新的 `lastSeq` 重新 subscribe。

`sequence` 是数据库事件游标，不是 run topic 内连续序号；同一个 topic 出现 `19 -> 21` 并不一定是缺口，
可能是其他会话或其他 run 使用了 `20`。前端只需要按 `sessionId + sequence` 去重，不要用
`expectedNextSeq` 做连续性校验。`RECOVER_REQUIRED.details.recoveryAfterSeq` 是服务端建议的最小补发起点。
它可能小于本地最高 `lastSeq`，用于覆盖迟到的低序号事件，因此不能取两者最大值；否则会跳过触发回退的事件。

服务端会在 WebSocket 和 run 级 Event Resume live tail 的实时源后做短窗口排序，默认配置为
`financeex.chat-stream.live-reorder-enabled=true`、`live-reorder-window=20ms`、
`live-reorder-max-events=128`。该阶段只把窗口内已经收到的事件按 `sequence` 升序逐条输出，不合并
`message.delta`，也不会等待 `seq+1`，因此不会把 `19 -> 21` 误判为必须等待 `20`。

`RECOVER_REQUIRED` 也可能由慢客户端、run topic live buffer 溢出、Redis 跨实例实时发布失败或 Redis
订阅注册失败触发。Servlet/MVC 生产模式下，服务端还会用单连接有界发送队列保护 WebSocket 阻塞发送；
如果浏览器、网关或网络过慢导致队列溢出，服务端可能直接关闭当前 WebSocket 连接。此时不要继续等待
同一个 WebSocket 订阅恢复，正确做法仍是关闭当前 topic 拼接、通过 run 级事件恢复补齐、再重新 subscribe。
Redis Pub/Sub 只负责实时 fanout：服务端会先把事件写入数据库事实源，再进入本机 live sink 和 Redis
后台发布队列。Redis 发布会按 topic 串行短重试；重试失败时不会阻塞 run 主链路，但会通过恢复提示要求
前端用 Event Resume 补齐已经落库的缺口。

## Event Resume 断点恢复

Event Resume 不作为本页新建 run 的首选实时通道；新建 run 的实时输出仍由 WebSocket topic 承载。事件恢复有两种粒度：

- 会话级：`GET /v1/chat/sessions/{sessionId}/events/resume?afterSeq={seq}`，适合补齐整个会话缺失事件。
- Run 级：`GET /v1/chat/runs/{runId}/events/resume?afterSeq={seq}`，适合跨页签、跨浏览器或跨电脑续接正在输出的当前回答；如果 run 尚未终止，服务端会在补发后继续 tail live 事件直到 run 终态。live source 异常时当前 SSE 会结束且不会自动轮询数据库；前端应退避后从最后实际处理成功的 `sequence` 再次恢复。

```js
async function resumeEvents(sessionId, lastSeq) {
  const response = await fetch(`/v1/chat/sessions/${sessionId}/events/resume?afterSeq=${lastSeq}`);
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";

  while (true) {
    const { value, done } = await reader.read();
    if (done) {
      break;
    }
    buffer += decoder.decode(value, { stream: true });
    const blocks = buffer.split(/\r?\n\r?\n/);
    buffer = blocks.pop() || "";
    for (const block of blocks) {
      const data = block
        .split(/\r?\n/)
        .filter(line => line.startsWith("data:"))
        .map(line => line.slice(5).trimStart())
        .join("\n");
      if (!data) {
        continue;
      }
      const turn = JSON.parse(data);
      const turnPayload = turn.payload || {};
      if (turnPayload.type === "heartbeat") {
        markConnectionAlive(turnPayload.lastSeq);
        continue;
      }
      if (turnPayload.type === "done") {
        markRunDone(turnPayload.turnId, turnPayload.terminalEventType);
        continue;
      }
      const dto = turnPayload.encodedItem?.data;
      if (!dto) {
        continue;
      }
      handleChatEvent(dto);
      lastSeq = Math.max(lastSeq, dto.sequence);
    }
  }
  return lastSeq;
}
```

跨页签、跨浏览器、跨电脑恢复 active run 时推荐使用 run 级接口：

```js
async function resumeActiveRun(status) {
  const resumeSeq = Math.max(0, status.activeRunFirstSeq - 1);
  const response = await fetch(`/v1/chat/runs/${status.activeRunId}/events/resume?afterSeq=${resumeSeq}`);
  // 解析方式与会话级事件恢复 完全一致。
}
```

前端可以保留本地事件缓存做 UI 加速，但 active run 恢复时不要在 run 级事件恢复之前 replay 未完成 run 的缓存事件，也不要让 BroadcastChannel 抢先渲染当前 run。正确顺序是：加载已完成历史消息 -> 打开 run 级事件恢复 -> 事件恢复先补发再持续 tail live 事件直到本轮 run 终态。这样新页签、新浏览器或新电脑看到的未完成回答都来自服务端事实源和服务端 live topic，而不是某个浏览器实例的内存或 localStorage。

服务端 Event Resume 的 SSE event name 固定为 `conversation-turn-stream`，data 是 `ConversationTurnStreamDto`。会话级事件恢复是有限补发；run 级事件恢复在 run 未终止时会保持连接并继续输出 live 事件直到终态。占位留存策略下，数据库 catchup 不包含 live-only 业务 Event，但建立恢复连接后的新实时 Event 仍会继续输出。推荐使用 `fetch` 读取响应流，避免 `EventSource` 在短流结束后自动重连造成重复补发。若必须使用 `EventSource`，需要监听 `conversation-turn-stream`，并在收到 `done` 后主动关闭。

run 级事件恢复会在无业务事件时发送 turn stream `heartbeat`，用于防止 MVC Servlet async、
网关或代理把连接误判为空闲。前端收到 heartbeat 时只更新连接活跃状态，不要把它渲染成聊天消息，也不要把 `lastSeq` 当作新事件游标写入本地。

```json
{
  "type": "conversation-turn-stream",
  "payload": {
    "type": "stream-item",
    "conversationId": "session_xxx",
    "turnId": "run_xxx",
    "streamItemId": "evt_12003",
    "lastSeq": null,
    "encodedItem": {
      "encoding": "chat-event-json-v1",
      "event": "message.delta",
      "data": {
        "runId": "run_xxx",
        "sessionId": "session_xxx",
        "sequence": 12003,
        "type": "message.delta",
        "payload": {
          "delta": "补发文本"
        }
      }
    }
  }
}
```

建议前端策略：

- 每处理一个 WebSocket/Event Resume 事件后，把最大 `sequence` 保存到当前会话状态。
- 页面重开后先调用 `stream-status` 判断是否存在 active run，但 事件恢复的 `afterSeq` 不能直接用 `stream-status.latestSeq`。
- 如果存在 `activeRunId`，优先用 run 级事件恢复从 `activeRunFirstSeq - 1` 补发当前回答，并保持该事件恢复连接直到 run 终态；不要再对同一个 run 发 WebSocket subscribe。
## 流状态

```bash
curl http://localhost:8080/v1/chat/sessions/session_xxx/stream-status
```

响应：

```json
{
  "sessionId": "session_xxx",
  "latestSeq": 12005,
  "activeRunId": "run_xxx",
  "activeRunStatus": "RUNNING",
  "activeStreamTopicId": "chat-run-run_xxx",
  "activeRunFirstSeq": 12001,
  "activeRunLastSeq": 12005,
  "cancellable": true
}
```

字段说明：

| 字段 | 说明 |
| --- | --- |
| `latestSeq` | 当前会话已落库的最大事件序号；只表示服务端事实源位置，不等于当前页签已消费游标 |
| `activeRunId` | 仍在运行或取消中的 run |
| `activeRunStatus` | `RUNNING`、`CANCELLING`、`CANCELLED`、`COMPLETED`、`FAILED` |
| `activeStreamTopicId` | active run 对应的 WebSocket topic；用于当前页面重连订阅或诊断。新渲染实例恢复 active run 时优先用 run 级事件恢复，不要直接跳到 WebSocket 订阅 |
| `activeRunFirstSeq` | active run 的首个事件序号；新页签、新浏览器或新电脑恢复 active run 时使用 `activeRunFirstSeq - 1` 补发 |
| `activeRunLastSeq` | active run 当前最后一个已持久化事件序号，用于展示当前 run 进度 |
| `cancellable` | 当前 active run 是否可停止 |

## 停止回答

```bash
curl -X POST http://localhost:8080/v1/chat/runs/run_xxx/stop
```

响应：

```json
{
  "runId": "run_xxx",
  "sessionId": "session_xxx",
  "status": "CANCELLED",
  "latestSeq": 12006,
  "stoppedAt": "2026-05-17T01:02:00Z"
}
```

stop 是 REST 生命周期接口，不是 WebSocket command。重复 stop 是幂等的：如果 run 已经 `COMPLETED`、`FAILED` 或 `CANCELLED`，会返回当前状态，不再追加新的取消事件。

前端必须先读取 `stream-status` 决定 stop 目标：存在 `activeRunId` 时停止该运行态 run；不存在 active run 且
`waitingUserInput=true` 时，使用 `waitingSourceRunId` 取消等待。等待态 stop 不追加新的 ChatEvent，也不把历史
run-A 从 `WAITING_USER` 改成 `CANCELLED`；它会把 Interaction 改为 `CANCELLED`，使同一会话可以立即提交新的
`NEXT`。如果 Interaction 已经创建 run-B，响应的 `effectiveRunId` 表示实际被停止的 run-B。stop 完成后应重新查询
`stream-status` 并刷新历史消息，保留原等待卡片但禁用其提交操作。

等待态响应示例：

```json
{
  "runId": "run-A",
  "sessionId": "session_xxx",
  "status": "WAITING_USER",
  "latestSeq": 12006,
  "stoppedAt": "2026-08-01T10:00:00Z",
  "waitingUserInput": false,
  "interactionId": "interaction_xxx",
  "interactionStatus": "CANCELLED",
  "interactionCancelledAt": "2026-08-01T10:00:00Z",
  "effectiveRunId": "run-B"
}
```

用户主动 stop 时，如果该 run 已经有 `message.delta`、`message.snapshot` 或用户可见的 `runtime.progress/runtime.tool/runtime.thinking/runtime.reference/runtime.card` 成功落库，后端会把截至 stop 时的内容保存为一条 assistant 历史消息。该消息的 `metadataJson` 会包含 `partial=true`、`finishReason=USER_STOP`、`runStatus=CANCELLED`。如果 stop 时只有 trace、domain-agent session 等内部 `runtime.metadata`，则不会创建空 assistant 消息；这些内部事件仍可通过 Event Resume 或事件表排障。

前端点击停止后，不应把关闭 WebSocket 当作取消语义。推荐流程是：保存当前本地 `lastSeq`，调用 stop，随后继续通过 WebSocket 等待 `run.cancelled`；如果页面已经断线或没有收到终态事件，则用 stop 前保存的 `lastSeq` 调 Event Resume 补齐 `run.cancelled`。当 stop 前已有正文或用户可见 parts 时，`run.cancelled.payload.messageReady=true`，并携带 `assistantMessageId/feedbackTargetMessageId`；HTTP stop 响应也会返回同样的反馈目标作为兜底。stop 响应里的 `latestSeq` 是服务端事实源位置，不代表当前页签已经消费到该事件。

stop 请求如果携带 Cookie，后端会按同一规则把 Cookie 透传给可信 Relay WebSocket 或 DomainAgent cancel adapter，用于下游企业权限校验。Relay 优先在本机 active WS 上发送 `{"type":"stop_all_agents"}`，并在 `interrupt-ack-timeout` 内等待发送链完成或 stop 后的 `session-state=paused`；这段时间 run 保持 `CANCELLING`，同会话不能创建新 run。如果 stop 请求落到其他实例、本机连接已清理或处于 Relay 问卷等待，后端会新建临时 Relay WS，使用可信 `runtimeSessionId` 发送 `config(sessionMode=resume, supports_incremental_recovery=true)`，收到 `session-ready` 后再发送 `stop_all_agents`，然后等待 `session-state=paused` 或 ack 超时后释放临时连接。确认、失败或超时后都会提交本地取消终态。固定专家的运行态 stop 不取消 Binding，下一轮继续使用同一 `runtimeSessionId` 执行 `RESUME`。DomainAgent 等待链使用 source/effective run 的真实技能标识调用现有 cancel 接口。等待态本地事务会先取消 Interaction 及其精确关联的 ACTIVE Binding；即使下游 cancel 失败，也不会恢复等待，不阻止用户提交下一条问题。无关的 `RESUMABLE` Relay Binding 不会被取消。

### DomainAgent Stop 等待期限

Stop无请求体，不提交下游reason、sessionId或timeout；仍使用`POST /v1/chat/runs/{runId}/stop`。
返回`status=CANCELLED`只能说明本地结果，不能据此展示“领域Agent已经停止计算”。若事务或CAS竞争导致其他
实际结果，按返回/stream-status处理；未知网络结果不要直接把本地状态设成已停止。

普通运行及异步任务等待中的 DomainAgent Stop 按 `CANCELLING -> 等待下游HTTP -> 取消本机订阅 -> 本地终态提交`
处理，再返回实际状态。仅 HTTP 2xx 记为下游受理成功，不解析业务响应体；非2xx、网络错误或超时均告警后
继续本地取消，不自动重试。Ask User 等待态仍先取消本地 Interaction，再后台发送 Stop，不等待下游；已进入
活动续跑 Run 的则按活动 Run 规则处理。未配置 stop-path 或未启用 DomainAgent 时直接本地收尾。

DomainAgent和Relay的活动Stop订阅被取消时，后端结束下游等待，继续后台本地收尾，不等待原Stop期限。
这不代表下游已确认停止；本地取消仍需原终态CAS成功提交。HTTP断开后通过现有WS、Resume或状态查询确认结果，
不要仅凭断开判定已完成。Ask User尚未产生有效续跑Run时保持原逻辑。候选切换请求在等待Stop期间断开，
只收尾旧Run，不继续创建替代Run。

可通过配置中心设置 `financeex.domain-agent.stop-timeout=10s`，或设置环境变量
`FINANCEEX_DOMAIN_AGENT_STOP_TIMEOUT=10s`，实例重启后生效。缺失或空白时在 Java 中回退到旧属性
`financeex.domain-agent.timeout`，默认120s；显式非正值或非法格式启动失败。新配置不改变查询流及问卷等待期限。

该期限只覆盖下游 Stop HTTP，不包含数据库收尾。前端和网关应留出额外时间；候选切换也等待这个过程，
删除成功响应仍不等待Stop；同一删除批次在提交后串行执行Stop，网络等待不阻塞共享工作线程。
HTTP等待不进入数据库事务，不新增线程池。收尾任务调度或数据库失败会记录告警，不自动重试；
进程退出或数据库持续不可用时仍可能依赖原Watchdog期限，不能保证即时完成收尾。
Watchdog、执行权失效及其他终态竞争仍可能先行收尾，不保证所有终态都等待下游确认。
失败或超时后的本地取消不证明下游已停止计算，HTTP 2xx 的实际停止语义也需下游保证。

## Run 故障恢复事件

如果执行 run 的服务实例宕机或长时间没有心跳，后台 watchdog 会把该 run 收敛到终态，避免会话永久显示“生成中”。前端无需调用额外接口，只需要像处理普通流式事件一样处理 `run.failed`：

```json
{
  "type": "run.failed",
  "runId": "run_xxx",
  "sessionId": "session_xxx",
  "sequence": 12008,
  "payload": {
    "code": "RUN_EXECUTOR_LOST",
    "message": "本轮回答执行实例失联，请选择重新生成或作为新问题重试。",
    "recoveryActionRequired": true,
    "recoveryOptions": ["REGENERATE_ASSISTANT", "RETRY_AS_NEW_RUN"]
  }
}
```

`RUN_EXECUTOR_LOST` 表示服务端已经确认当前 run 的执行租约过期，并通过数据库条件抢占完成状态收敛。前端收到该事件后应停止当前 loading 状态，保留已输出草稿作为只读失败草稿，不要保存为正式 assistant 历史消息；用户可以选择用 `runMode=REGENERATE_ASSISTANT` 重新生成，或发起新的 `NEXT` run。

`RUN_EXECUTION_INIT_FAILED` 表示业务 run 已创建，但服务端运行控制面初始化失败，后端已经主动把本轮 run 闭合为 `run.failed` 并释放 active run。前端处理方式与普通 `run.failed` 一致：停止 loading、展示错误、允许用户重新发送或重新生成，不要把半截输出保存为正式 assistant 历史消息。

如果未来 Runtime 支持可靠接管，服务端可能先输出 `run.recovered`，随后继续输出同一个 run 的 `message.delta`。当前正式默认策略链是 `MANUAL_CONFIRMATION,FAIL_FAST`，因此通常表现为 `run.failed`。

## 文档上传与聊天附件

上传本地文件到默认文档库 provider：

```bash
curl -X POST http://localhost:8080/v1/documents \
  -F "file=@./demo.xlsx" \
  -F "sessionId=session_xxx"
```

如果后端配置了上下文根，例如 `server.servlet.context-path=/fin/ex`，则上传地址同步变为
`http://localhost:8080/fin/ex/v1/documents`。前端始终使用标准 multipart 字段：
`file` 放文件内容，`sessionId` 可选；后端在 Servlet/MVC 下绑定为 `MultipartFile`，在纯
WebFlux 下绑定为 `FilePart`，前端不需要区分。

当后端配置 `financeex.storage.provider=api-store` 时，仍然使用同一个
`POST /v1/documents` 接口。前端不再传 `targetProvider`；如果要让下游上传到企业 EDM，
把技能 ID 放到 `metadata.skillId`：

```bash
curl -X POST http://localhost:8080/v1/documents \
  -F "file=@./invoice.pdf" \
  -F "sessionId=session_xxx" \
  -F 'metadata={"skillId":"skill_tax_opinion","source":"skill-picker"}'
```

字段说明：

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `file` | 是 | 用户选择的本地文件内容。 |
| `sessionId` | 否 | 上传时关联的会话；为空时作为用户文档库资产保存。 |
| `metadata` | 否 | 上传上下文 JSON 字符串；api-store 模式下显式存在的 `metadata.skillId` 会透传为下游 multipart `skillId`，包括空字符串；不要放 Cookie、token 等敏感信息。 |

Cookie 说明：当前请求可以携带标准 `Cookie` 头用于后端身份解析。只有当存储方式为 `api-store`
且 `financeex.storage.api-store.forward-cookie=true` 时，后端才会把该 Cookie 作为 upload HTTP header
透传给下游；普通 `local/huawei-s3` 上传不会透传。Cookie 不会进入 multipart form、`metadata`、
`UploadedDocumentDto.metadataJson` 或响应体。

响应中的 `id` 就是聊天附件的 `documentId`：

```json
{
  "id": "doc_xxx",
  "sessionId": "session_xxx",
  "originalName": "demo.xlsx",
  "contentType": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
  "sizeBytes": 10240,
  "status": "AVAILABLE",
  "source": "LOCAL_UPLOAD",
  "metadataJson": {
    "storageProvider": "local",
    "capabilities": {
      "download": true,
      "status": false
    }
  },
  "tokenSize": null,
  "createdAt": "2026-05-17T01:03:00Z",
  "updatedAt": "2026-05-17T01:03:00Z"
}
```

api-store 不带 `metadata.skillId` 字段，或字段为 JSON `null` 时，下游不会收到 `skillId`，通常返回 `url`：

```bash
curl -X POST http://localhost:8080/v1/documents \
  -F "file=@./report.pdf"
```

响应中的 `source` 为 `S3_UPLOAD`，`bucket` 为 `api-store`；如果下游只返回 `url`，则 `objectKey`
会保存为 `api-store-url:{sha256(url)}`，完整 URL 位于 `metadataJson.providerDocument.url`。
`source` 最终以实际响应为准：返回有效 `docId` 时为 `EDM_UPLOAD`，仅返回 `url` 时为 `S3_UPLOAD`，
与上传请求是否携带 `metadata.skillId` 无关；如果同时返回两者，以 `docId/EDM_UPLOAD` 为准。

api-store S3 文档响应示例：

```json
{
  "id": "doc_api_s3_xxx",
  "originalName": "report.pdf",
  "status": "AVAILABLE",
  "source": "S3_UPLOAD",
  "bucket": "api-store",
  "objectKey": "api-store-url:8c195f0a...",
  "metadataJson": {
    "providerCode": "api-store",
    "storageProvider": "api-store",
    "providerDocument": {
      "providerLocatorType": "URL",
      "docName": "report.pdf",
      "url": "https://s3.example/report.pdf"
    },
    "capabilities": {
      "download": false,
      "status": false
    }
  }
}
```

api-store 带 `metadata.skillId` 时，下游通常上传到企业 EDM 并返回 `docId`。这类实际返回 `docId`
的文档 `source` 为 `EDM_UPLOAD`，可作为聊天附件引用。普通提问实际调用 IntentAgent 后，前端只需传
`attachments[].documentId`，服务端在意图确定 DomainAgent/Relay 后把已保存的完整 `providerDocument`
覆盖到 `metadata.sceneParam.docList`。显式 DomainAgent 直连和 active binding 续接不再将前端 `docList`
与附件做权限关联，只校验其基本结构；意图澄清续接仍使用累计可信附件由服务端覆盖。

EDM docId 模式的 `metadataJson.providerDocument` 示例：

```json
{
  "id": "doc_domain_agent_xxx",
  "originalName": "invoice.pdf",
  "status": "AVAILABLE",
  "source": "EDM_UPLOAD",
  "bucket": "api-store",
  "objectKey": "domain_doc_1",
  "metadataJson": {
    "providerCode": "api-store",
    "storageProvider": "api-store",
    "skillId": "skill_tax_opinion",
    "providerDocument": {
      "providerLocatorType": "DOC_ID",
      "docId": "domain_doc_1",
      "docName": "invoice.pdf",
      "docSize": 19800,
      "serverName": "shenzhen",
      "docVersion": "V1"
    },
    "capabilities": {
      "download": false,
      "status": false
    }
  }
}
```

查询文档库和文档状态：

```bash
curl "http://localhost:8080/v1/documents?limit=20&cursor=..."
curl http://localhost:8080/v1/documents/doc_xxx/status
```

更新展示名称或软删除：

```bash
curl -X PATCH http://localhost:8080/v1/documents/doc_xxx \
  -H 'Content-Type: application/json' \
  -d '{"originalName":"费用明细.xlsx"}'

curl -X DELETE http://localhost:8080/v1/documents/doc_xxx
```

预览和下载仍走后端受控流，不直接暴露对象存储临时签名。对于 `domain-agent.download.enabled=false`
这类 provider 托管文档，预览和下载会返回 `DOCUMENT_CONTENT_MANAGED_BY_PROVIDER`，前端应提示“该文档由下游服务托管，当前不可下载”：

```bash
curl http://localhost:8080/v1/documents/doc_xxx/preview-url
curl -OJ http://localhost:8080/v1/documents/doc_xxx/download
```

`preview-url` 响应：

```json
{
  "documentId": "doc_xxx",
  "accessUrl": "/v1/documents/doc_xxx/download",
  "accessType": "BACKEND_STREAM",
  "expiresAt": null
}
```

带附件提问：

```json
{
  "commandId": "cmd_file_001",
  "sessionId": "session_xxx",
  "message": "分析一下这个文件里的费用异常",
  "attachments": [
    {
      "documentId": "doc_xxx"
    }
  ],
  "metadata": {
    "clientMessageId": "msg_file_001"
  }
}
```

后端会按当前用户回查文档库，补齐可信的文件名、MIME、大小、来源和 tokenSize。前端传入的附件展示字段不会被当作事实源。

指定 DomainAgent 调用时，`targetType=DOMAIN_AGENT` 和 `targetId` 触发 `DOMAIN_AGENT` 路由，并把当前会话绑定到该 DomainAgent。
`metadata` 会作为下游业务扩展传递，但后端会按绑定和本轮问题强制写入 `skillId/query/sessionId`，前端传入同名字段也不会覆盖。
`metadata.sceneParam.docList` 存在时必须是 JSON 数组，每项必须是对象并包含非空 `docId` 或 `url`；它不要求与
`attachments[]` 匹配。`attachments[]` 仍由后端独立校验当前用户归属、AVAILABLE 状态和数量上限：

```json
{
  "commandId": "cmd_domain_agent_001",
  "sessionId": "session_xxx",
  "message": "请基于附件出具税务意见",
  "targetType": "DOMAIN_AGENT",
  "targetId": "skill_tax_opinion",
  "selectedIntent": {
    "intentId": "tax_opinion",
    "intentName": "税务意见"
  },
  "attachments": [
    {
      "documentId": "doc_domain_agent_xxx"
    }
  ],
  "metadata": {
    "skillId": "skill_tax_opinion",
    "query": "请基于附件出具税务意见",
    "platform": "PC",
    "qaType": "normalQa",
    "streamFlag": "stream",
    "sceneParam": {
      "regionCode": "CN-SZ",
      "taxYear": "2026",
      "docList": [
        {
          "docId": "M3T1A4768N1281393779526066372",
          "docName": "AI辅助测试设计穿刺.pptx"
        }
      ]
    }
  }
}
```

DomainAgent 路由会跳过用例库和意图服务，并创建或覆盖当前会话的 `provider=domain-agent` RuntimeBinding，后续未指定 target 的普通提问会优先续接该绑定。`selectedIntent` 可整体省略；传入时只作为可信度较低的展示摘要保存到 binding，第二轮续接无需再次传入。`metadata.sceneParam.docList` 可以缺失或为空数组；存在内容时只校验数组项结构，不校验资源归属。ChatService 不校验 `targetId` 或 `docList` 资源是否可调用；相关权限由下游服务负责。

当请求携带标准`attachments[]`且最终路由为DomainAgent时，ChatService会使用文档库返回的可信文件名扩展名
校验技能配置中的`attachmentType`。例如`.xlsx.xls;.rar;.zip`表示支持`.xlsx/.xls/.rar/.zip`，比较忽略大小写；
`attachmentType`缺失、空字符串或纯空白表示该技能不支持上传任何附件，此时所有附件均进入
`unsupportedAttachments`且`supportedAttachmentTypes=[]`。合法非空配置下无扩展名文件仍直接放行。
同一配置查询还读取`allowedUploadCount`：非负JSON整数为技能数量上限，0禁止附件；缺失/null不增加技能数量限制。
负数、小数、错误类型或溢出仅忽略数量配置并告警，不忽略类型/留存配置。无附件时不会因0上限拒绝。
校验顺序为服务端数量上限（默认10，超限不查询配置）→技能配置/留存→技能数量→类型，技能不能放宽服务端上限。
数量超限或任一格式不支持均不调用DomainAgent，事件顺序为：

```text
runtime.progress
-> runtime.card
-> message.completed
-> run.completed
```

`runtime.progress/runtime.card`共享以下结构化字段，前端据此生成本地化提示，不依赖正文文案：

```json
{
  "source": "chatservice",
  "sourceType": "domain-agent-attachment-validation",
  "code": "DOMAIN_AGENT_ATTACHMENT_TYPE_UNSUPPORTED",
  "skillId": "skill_tax_opinion",
  "skillName": "税务意见",
  "supportedAttachmentTypes": [".xlsx", ".xls", ".rar", ".zip"],
  "unsupportedAttachmentTypes": [".pdf"],
  "unsupportedAttachments": [
    {
      "documentId": "doc_xxx",
      "name": "report.pdf",
      "extension": ".pdf"
    }
  ]
}
```

其中progress额外包含`stage=attachment_validation,status=FAILED`，card额外包含
`cardType=domainAgentAttachmentUnsupported,cardSources=[attachmentValidation]`；`message.completed`包含
`finishReason=ATTACHMENT_TYPE_UNSUPPORTED,skillInvocationStarted=false`。该场景按业务完成处理，不产生
`message.delta`；FULL历史保存结构化Parts，no-store历史保存占位正文和这些必要控制Parts，Event Resume可恢复。
只有上述`run.completed`与assistant成功落库后，服务端才在同一终态事务中激活最终选中的DomainAgent Binding，
所以下一轮未显式改选时会继续直连该技能。终态失败、取消或失权不会激活候选Binding；
`skillInvocationStarted=false`仅表示本轮因附件校验失败而没有向该技能发起Runtime请求。
数量超限使用同一progress/card分类及Binding提交规则，公共payload为：

```json
{
  "source": "chatservice",
  "sourceType": "domain-agent-attachment-validation",
  "code": "DOMAIN_AGENT_ATTACHMENT_COUNT_EXCEEDED",
  "skillId": "skill_tax_opinion",
  "skillName": "税务意见",
  "actualAttachmentCount": 3,
  "maxAttachmentCount": 2,
  "limitSource": "SKILL",
  "message": "该技能最多支持上传2个附件，本次上传3个，请减少附件后重试。"
}
```

`limitSource=SERVICE/SKILL`区分限制来源，提前触发SERVICE限制时`skillName`回退skillId。
数量拒绝的`message.completed.finishReason=ATTACHMENT_COUNT_EXCEEDED`、`skillInvocationStarted=false`。
前端先按`code`区分数量与类型提示，只有类型错误才读取`supportedAttachmentTypes`；不要把数量卡片缺少该字段当成“不支持任何格式”。
`message`仅用于进度/卡片及历史Part提示，不写入assistant正文；可以基于计数字段生成本地化提示。
这是对原服务端数量超限`run.failed`行为的调整。请求本身超过API的20个附件上限仍返回400，不保证创建Run。
旧配置缓存缺失数量字段时按未配置处理，技能数量上限在缓存过期/刷新后生效，默认TTL仍为10分钟。

若该结果来自`ROUTE_SWITCH_CONFIRMATION`，`route-switch-confirmation-response`只表示用户确认已受理；
`route-switch-applied`会与候选Binding及`run.completed`在同一终态事务提交，并按
`message.completed -> route-switch-applied -> run.completed`发布。终态被stop抢占或事务失败时不会产生
`route-switch-applied`，Event Resume也不会回放未实际生效的切换成功事实。

该显式路径只有 `runMode=NEXT` 可以绕过等待态。若会话存在意图澄清、Relay/Agent 澄清、审批、确认或路由切换确认，服务端会在消息/run admission 的同一短事务中取消所有开放 Interaction，然后以当前请求的 `message/metadata/attachments` 调用指定 DomainAgent；旧澄清答案和 `questionnaireAnswers` 不会进入下游。旧等待 run 保留为历史，新 user 消息接在等待 assistant 后。当前 ACTIVE Relay/DomainAgent binding 会被取消并替换为 `routeSource=front-selected` 的目标 binding，历史 `RESUMABLE` Relay binding 不删除。该能力不会抢占 `RUNNING/CANCELLING` run。
本轮显式选择的 DomainAgent 会进入 `runtime.metadata`，并在历史 assistant 的 `parts` 返回：
`partType=METADATA`、`payload.metadataType=selected_domain_agent`、`payload.targetType=DOMAIN_AGENT`、`payload.targetId=所选目标 ID`、
`payload.intentId/payload.intentName` 和 `payload.intentResult.intentId/intentName`（有展示摘要时）、
`payload.intentResult.source=front-selected`。前端历史页可以用该 part 展示“本轮调用技能”。自动意图路由会填入真实意图；
后续复用 active binding 时从 binding metadata 恢复相同字段，前端无需重传。
`agentMode` 不写入 `selectedDomainAgent` 实时事件或历史 part。前端需要展示当前记录时，读取
`GET /v1/chat/sessions/{sessionId}/stream-status` 的 `bindingAgentMode`；该字段只对当前 active
DomainAgent binding 返回值。
服务端写入场景及非继承边界参见
[AgentMode 仅记录技术设计](architecture/agent-mode-recording.md)。

```json
{
  "partType": "METADATA",
  "sourceType": "selectedDomainAgent",
  "payload": {
    "metadataType": "selected_domain_agent",
    "targetId": "skill_tax_opinion",
    "routeSource": "front-selected",
    "intentId": "tax_opinion",
    "intentName": "税务意见",
    "intentResult": {
      "accepted": true,
      "source": "front-selected",
      "intentId": "tax_opinion",
      "intentName": "税务意见",
      "skillId": "skill_tax_opinion",
      "resourceId": "skill_tax_opinion"
    }
  }
}
```

### Relay 专家直连与固定 Binding

前端可通过 `targetType=DOMAIN_EXPERT` 直接选择 Relay 专家；`targetId` 会原样作为
`chat_expert.roleName`，该路径跳过用例库和 IntentAgent：

```json
{
  "sessionId": "session_xxx",
  "runMode": "NEXT",
  "message": "分析当前经营情况",
  "targetType": "DOMAIN_EXPERT",
  "targetId": "financial-analysis",
  "selectedIntent": {
    "intentId": "finance_analysis",
    "intentName": "经营分析专家"
  },
  "metadata": {}
}
```

首次选择会创建或恢复与该 `roleName` 精确匹配的 Relay Domain Expert Binding。默认正常完成后 Binding
保持 `ACTIVE`，后续普通提问无需再传 target，仍通过 `chat_expert` 续接同一专家；再次显式选择同一专家时
无开放 Interaction 且 Profile、`appMode` 和专家范围匹配时复用当前 Binding，选择其他专家或 DomainAgent 时取消旧 ACTIVE Binding 并切换。`forceReroute=true`、
等待态 stop、会话删除或 Relay session 不可恢复会取消固定关系；运行中 stop 只停止当前 run，Binding 保留。
由 Intent 动态选择的 Domain Expert 初始没有固定标记，但正常完成后同样保持 `ACTIVE`。
在同一会话手动选择该同名专家时，服务端保留原 Binding ID 和真实 `runtimeSessionId`，发送 `RESUME`，
并将选择来源更新为 `front-selected`、设置固定标记。本次 `selectedIntent` 决定展示摘要，未传时回退为
`roleName`；本轮及后续普通续接的 `skillId` 使用显式选择的 `targetId`，历史消息不改写。
未手动选择的普通续接仍保留原 Intent 的技能标识。
仅同一个 ChatService `sessionId` 不足以跨 Delegate、不同角色或聚合专家范围复用 Binding。
切换到首次使用的其他专家时发送 `NEW`；如有匹配的 `RESUMABLE` 专家 Binding，则按原规则恢复，
不重新激活 `CANCELLED` Binding。已有开放 Interaction 时仍按原等待态替换规则处理，不适用同名保留。

**指定Relay技能不持续绑定**：后端可通过`financeex.agent-runtime.relay.domain-expert.non-sticky-role-names`
配置最终roleName名单，默认空。名单内技能仍在运行期间绑定，正常完成后转为RESUMABLE，
包括前端手动选择、普通Intent及聚合专家子技能；前端无需新增参数，也无需为此主动提交forceReroute。
下一轮省略显式目标即恢复原路由：普通模式允许用例库先匹配，聚合专家模式使用专家Intent；
再次命中相同角色且范围匹配时复用原下游会话并发送RESUME。若前端每轮继续传DOMAIN_EXPERT，
仍会显式直连该专家，而不是重新Intent。完成后stream-status不将该RESUMABLE记录作为有效ACTIVE绑定返回。
Ask User等待期间仍保持ACTIVE并沿用原交互流程，回答完成后才转换；Stop及失败不增加新释放规则。
存量ACTIVE可能再续接一轮，到下次正常完成才生效；不删除历史或下游会话，不自动迁移存量状态。

每轮固定专家调用前会先推送并持久化一个 `runtime.metadata`，历史中对应 `METADATA` Part：

```json
{
  "type": "runtime.metadata",
  "payload": {
    "source": "chatservice",
    "sourceType": "selectedDomainExpert",
    "metadataType": "selected_domain_expert",
    "routeType": "AGENT_RUNTIME",
    "targetType": "DOMAIN_EXPERT",
    "targetId": "financial-analysis",
    "roleName": "financial-analysis",
    "routeSource": "front-selected",
    "intentId": "finance_analysis",
    "intentName": "经营分析专家",
    "intentResult": {
      "accepted": true,
      "source": "front-selected",
      "resourceId": "financial-analysis",
      "skillId": "financial-analysis",
      "intentId": "finance_analysis",
      "intentName": "经营分析专家"
    }
  }
}
```

`selectedIntent` 省略时不返回 `intentId`，`intentName` 使用 roleName。assistant metadata 的
`skillId` 为 roleName；`stream-status` 返回 `bindingProvider=relay`、
`bindingTargetType=DOMAIN_EXPERT`、`bindingTargetId=roleName`，并携带可用的展示摘要和
`bindingRouteSource=front-selected`。

### 聚合意图专家与子技能 Binding

聚合意图专家不是一个直接调用的 Runtime。首次选择或从专家A切换到专家B时提交完整父专家参数；
也允许同时提交`forceReroute=true`，在指定专家范围内重新识别：

```json
{
  "sessionId": "session_xxx",
  "runMode": "NEXT",
  "message": "分析本期税务风险",
  "targetType": "INTENT_EXPERT",
  "targetId": "tax-expert",
  "selectedExpert": {
    "expertId": "tax-expert",
    "expertName": "税务专家"
  },
  "intentAccessName": "tax_expert_entry",
  "forceReroute": true,
  "metadata": {}
}
```

服务端用`targetId + intentAccessName`区分父专家身份，并通过该入口调用现有Intent服务选择小范围
DomainAgent、Relay Domain Expert或Delegate。首次选择和身份切换会先推送
`runtime.metadata(sourceType=selectedIntentExpert,metadataType=selected_intent_expert)`；Intent结果和
子技能选择事件中的`sourceExpert`用于回显来源父专家。`selectedExpert`及内部范围不会进入DomainAgent或
Relay业务metadata，assistant metadata中的`skillId`仍记录实际子技能。

后续普通提问只提交`sessionId/message/metadata`即可。ACTIVE子DomainAgent或子Relay专家会直接续接；
没有ACTIVE子Binding时跳过用例库并继续使用父专家入口调用Intent。需要重新识别时，可仅增加
`forceReroute=true`，无需重传完整专家参数。

| `forceReroute` | 专家范围内的本轮行为 |
| --- | --- |
| `true` | 取消当前Binding续接资格，通过本轮选定或会话保存的专家入口重新意图 |
| `false`、`null`或未传 | 优先续接当前专家范围内的ACTIVE Binding；不存在时调用该专家Intent |

完整参数重复选择同一专家且开关为`true`时也会重新意图；切换不同专家时，无论开关取值如何都不能复用
旧专家Binding。该开关不保存为会话模式，下一轮未传时恢复默认续接策略。`false`不禁止Intent，子DomainAgent
拒答时继续按现有状态机在相同专家入口重意图；`true`也不保证命中不同技能，失败沿用既有处理，不新增旧Binding恢复。
开关支持`NEXT/EDIT_USER/REGENERATE_ASSISTANT`，`CONTINUE_INTERACTION`仍不允许`true`。
显式选择普通`DOMAIN_AGENT`或固定`DOMAIN_EXPERT`会退出父专家范围，且不能同时提交`forceReroute=true`。
切换父专家时会在会话准入事务内取消旧专家的ACTIVE子Binding并保存新范围；存在运行中Run时仍返回409，
不会自动stop。页面刷新通过`stream-status.selectedExpert`恢复父专家展示。

## 前端联调最小示例

```js
let lastSeq = 0;
let currentRunId = null;
let currentTopicId = null;

const ws = new WebSocket("ws://localhost:8080/v1/chat/ws");

ws.onopen = () => {
  ws.send(JSON.stringify({ id: "connect-1", type: "connect", presence: "foreground" }));
};

ws.onmessage = event => {
  const envelope = JSON.parse(event.data);
  if (envelope.type === "error") {
    console.error("ws error", envelope.code, envelope.message);
    return;
  }
  if (envelope.type !== "message") {
    return;
  }

  const chatEvent = envelope.payload;
  lastSeq = Math.max(lastSeq, chatEvent.sequence);

  if (chatEvent.type === "message.delta") {
    appendAssistantDelta(chatEvent.payload.delta || "");
  }
  if (chatEvent.type === "message.snapshot") {
    replaceAssistantDraft(chatEvent.payload.content || "");
  }
  if (chatEvent.type.startsWith("runtime.")) {
    renderRuntimeEvent(chatEvent.payload);
  }
  if ((chatEvent.type === "run.completed" || chatEvent.type === "run.cancelled")
      && chatEvent.payload?.messageReady === true) {
    bindFeedbackTarget(chatEvent.payload.feedbackTargetMessageId || chatEvent.payload.assistantMessageId);
  }
  if (["run.completed", "run.failed", "run.cancelled"].includes(chatEvent.type)) {
    setLoading(false);
  }

};

async function ask(message, sessionId) {
  setLoading(true);
  const response = await fetch("/v1/chat/runs", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      commandId: crypto.randomUUID(),
      sessionId,
      message,
      attachments: [],
      metadata: { clientMessageId: crypto.randomUUID() }
    })
  });
  const runStart = await response.json();
  currentRunId = runStart.runId;
  currentTopicId = runStart.streamTopicId;
  lastSeq = Math.max(lastSeq, runStart.firstSeq);

  ws.send(JSON.stringify({
    id: `sub-${runStart.runId}`,
    type: "subscribe",
    topicId: runStart.streamTopicId,
    afterSeq: runStart.firstSeq
  }));
}

async function stopCurrentRun() {
  if (!currentRunId) {
    return;
  }
  await fetch(`/v1/chat/runs/${currentRunId}/stop`, { method: "POST" });
}
```

本地联调台的“鉴权请求头”如果配置了 `Cookie: finex_proxy_profile=...` 或企业登录 Cookie，Node 代理会把该 Cookie 注入 `/v1/chat/runs`、`/v1/chat/runs/{runId}/stop` 和 `/v1/documents`。后端随后会根据 `financeex.agent-runtime.forward-cookie.*` 与文档存储的 `forward-cookie` 配置决定是否透传给 Relay Runtime、DomainAgent 或 api-store 文档上传接口；前端不需要在请求体或 multipart form 里放 Cookie。

## 排障清单

- `WS_AUTH_FAILED`：后端没有解析到有效用户身份。接入企业身份源后，需检查 `ApplicationAuthContextProvider` 或替换实现是否能解析完整 `UserContext`。
- `SUBSCRIBE_ERROR` 且提示 run 不存在或不属于当前用户：确认 `streamTopicId` 来自当前用户刚创建的 `/v1/chat/runs` 响应，不要手写 topic。
- WebSocket 收不到实时事件：先调用 Event Resume 检查控制和终态事实。`FULL` 策略下若能补发，通常是 WebSocket 连接、订阅 topic 或 Redis 跨实例 fanout 问题；占位策略下业务 Event 本来就不会出现在 Resume，不能据此判断下游没有输出。run 级 Event Resume 若遇到 live source 异常会结束当前连接，不会自动按事件表轮询；前端应使用最后已处理的持久化 `sequence` 重新请求。
- stop 后仍看到少量 delta：前端应以 `run.cancelled` 为终态，忽略同一 run 后续迟到的非终态事件；后端也会在事件追加前检查 cancel flag。
- 上传后聊天提示文档不可用：确认文档 `status=AVAILABLE`，并且上传文档和聊天请求使用同一个后端用户上下文。
- 复制页签后重复显示文本：前端需要按 `sessionId + sequence` 去重。active run 恢复会刻意从 `activeRunFirstSeq - 1` 补发，重复事件是可预期的，不能只依赖“是否大于本地 lastSeq”来判断是否渲染。
## 意图反馈与自动偏好

- 新增独立 `POST/GET /v1/chat/runs/{runId}/intent-feedback`，每个Run首次反馈不可修改，相同请求幂等。
- 准确且有明确目标、或者切换候选技能后，反馈与偏好在独立短事务中原子保存；纯文字错误只保存反馈。
- 独立反馈GET/POST默认最多排队500ms；队列满、排队超时或服务不可用返回503/INTENT_FEEDBACK_UNAVAILABLE。只重试反馈，不重建候选Run；排队过期任务不会稍后写入，已开始事务不受排队期限中断。该期限不代表HTTP总耗时上限。
- 候选切换成功后再提交原Run反馈；失败只重试反馈，新流程不再额外调用旧偏好接口。
- 历史消息在DTO层批量装配 `intentFeedback` 及对应Part的 `payload.intentFeedback`，不修改原Event/Parts或Run主流程。
- 详细请求、回显、错误码及部署脚本见 [意图反馈联调说明](intent/intent-feedback.md)。
