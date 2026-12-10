# FinanceEX 本地联调前端

这是一个独立的本地测试前端，只用于联调 FinanceEXChatService 的正式版接口。它不依赖后端工程构建，也不修改后端代码。

## 启动

先启动后端服务。联调真实用户时，由对话入口的 `AuthContextProvider` Bean 解析企业登录身份。
使用默认 Provider 时，聊天和工作台都使用固定开发用户 `1111`，不能用它测试不同用户的权限。工作台没有额外的身份接口要求；在代理里填写 `X-Tenant-Id` 不能切换用户或租户。
工作台建单和同步是仅网关可达的机器接口，不应通过这个浏览器代理调用。

再启动联调前端：

```bash
cd local-test-frontend
BACKEND_URL=http://localhost:8080 PORT=5173 npm start
```

浏览器访问：

```text
http://localhost:5173
```

`BACKEND_URL` 可以换成任意本地或测试环境后端地址，也可以包含后端 context root，例如
`BACKEND_URL=http://localhost:8080/fin/ex`。前端统一请求自身的 `/v1/**`，
由 `server.mjs` 代理到真实后端，因此不需要额外配置 CORS。

## 企业鉴权请求头

本地调试企业鉴权框架时，可以在页面左侧“鉴权请求头”区域按 Postman 风格填写请求头：

```text
Cookie: your_enterprise_cookie
Authorization: Bearer your-token
X-User-Ticket: value
Origin: http://localhost:8080
Referer: http://localhost:8080/fin/ex/
```

点击“保存请求头”后，配置会保存到浏览器 `localStorage`，并同步到本地 Node 代理内存。后续所有 `/v1/**` HTTP 请求、fetch 方式的 Event Resume、文件上传/下载，以及 `/v1/chat/ws` WebSocket 握手都会由本地代理自动注入这些请求头。

其中 `/v1/chat/runs`、`/v1/chat/runs/{runId}/stop` 和配置为 `api-store` 的 `/v1/documents`
上传请求会被后端按配置透传给可信下游 adapter，用于本地模拟企业 Relay、DomainAgent
或新文档上传服务鉴权。Cookie 不会写入后端数据库、文档元数据或前端事件，也不会发送给未显式开启
`forward-cookie` 的 provider。

需要注意：浏览器出于安全限制，不允许前端 JavaScript 直接设置 `Cookie` 请求头，也不允许给原生 `WebSocket` 设置自定义请求头。因此这里采用本地代理 profile 机制：浏览器只携带非敏感的 profileId，真正的 `Cookie/Authorization/X-*` 由 `server.mjs` 转发到后端。该能力仅用于本地联调，不要把真实 Cookie 提交到仓库或日志。

如果保存 Cookie 后接口返回 `412 Precondition Failed`，通常表示企业鉴权框架已经识别到登录态，但 CSRF、Origin、Referer、签名或票据前置校验没有通过。此时不要只填 Cookie，需要把框架要求的一组请求头一起复制过来，例如 `Origin`、`Referer`、CSRF token header、租户/用户票据 header 等。

## 覆盖范围

- 会话：创建、分页列表、首条回答摘要展示、切换、会话详情、历史消息分页、完整可见消息树视图、重命名、归档、恢复、单个/批量软删除。
- Run：创建、停止回答、stream-status 查询；重新生成通过消息树的 `REGENERATE_ASSISTANT` 操作完成。
- WebSocket：连接、connect、subscribe、unsubscribe、跨 session / 跨 run topic 订阅。
- 多会话隔离：同一 WebSocket 连接可以同时订阅多个 session 的 run topic；本地联调台会按事件
  `sessionId` 更新游标和日志，正式前端应按 `sessionId` 分发到对应会话面板。
- Runtime 扩展事件：Relay 返回非正文 JSON（例如 `project_home/progress/thinking/tool_call_streaming`）
  时会显示为 `runtime.metadata/progress/thinking/tool/agent/event` system 行；历史消息的 `parts`
  会按 `title/status/channel/displayHint/visible` 展示，前端无需解析 Relay 私有 payload。
- 最终回答快照：Relay 返回 `type=agent,is_streaming=false` 时会显示为 `message.snapshot`，
  联调台会用 `payload.content` 替换当前 assistant 草稿，避免重复追加。
- 消息版本：历史消息直接读取 `/messages` 返回的 `versionInfo` 展示 `<1/3>` 游标，
  切换时先用 `switchLeafMessageId` 查询 `/messages?leafMessageId=...` 刷新聊天区，再后台保存 `/path`。
- Event Resume：会话级事件恢复按 `afterSeq` 有限补发缺失事件；run 级事件恢复在 active run 恢复时补发并接续 live 事件到终态。
- 文档库：上传本地文件，后端按 `financeex.storage.provider=local/huawei-s3/api-store` 选择存储方式；支持列表、详情、状态、预览地址、下载、改名、删除。
- 附件：选择文档库中 `AVAILABLE` 文档作为聊天附件发送；指定 DomainAgent 且使用 `api-store` 上传时，可在 multipart `metadata` JSON 中传 `skillId`。
- 跨页签续接：复制页签后通过 run 级事件恢复从 `activeRunFirstSeq - 1` 补发当前 active run 已生成事件，并继续接收 live 事件直到本轮 run 终态；active run 恢复期间不会先 replay 本地缓存，避免把同浏览器缓存误认为服务端续传结果。
- 运行态按钮：active run 存在时发送按钮显示“生成中”并禁用，停止按钮保持可用；刷新、复制页签或切换会话后通过 `stream-status` 恢复同样状态。
- 歧义路由代选：`AMBIGUOUS_ROUTE` 等待事件或 `stream-status` 返回 `autoSelectAt` 后，联调台在页面端到期提交 `CONTINUE_INTERACTION + AUTO_SELECT`；刷新和页面重新可见时会重建检查，多页签冲突通过后端 Interaction CAS 恢复 run-B。
- 故障事件：支持观察 watchdog 或控制面初始化失败产生的 `run.failed`，验证前端能关闭 loading 并保留失败草稿。
- 反馈：历史 assistant 消息支持 LIKE/DISLIKE 反馈提交、切换和再次点击取消。
- 企业鉴权联调：通过本地代理为 HTTP/Event Resume/WebSocket 统一注入自定义请求头和 Cookie。

## 接口映射

联调台页面不会直接访问真实后端域名，而是统一访问自身同源 `/v1/**`，再由 `server.mjs`
拼接 `BACKEND_URL` 代理到后端：

| 页面功能 | 后端接口 | 说明 |
| --- | --- | --- |
| 新建/切换会话 | `POST /v1/chat/sessions`、`GET /v1/chat/sessions/{sessionId}`、`GET /v1/chat/sessions/{sessionId}/messages`、`GET /v1/chat/sessions/{sessionId}/stream-status` | 选择会话时分别恢复会话元数据、历史消息和 active run 状态 |
| 消息树视图 | `GET /v1/chat/sessions/{sessionId}/messages/tree` | 读取完整可见消息树 mapping/currentLeaf，用于版本树调试 |
| 发送问题 | `POST /v1/chat/runs` | 返回 `runId/sessionId/firstSeq/streamTopicId`，随后通过 WebSocket 订阅 |
| 实时输出 | `WS /v1/chat/ws` | 发送 `connect`、`subscribe`、`unsubscribe` 控制消息 |
| 跨页签续接 | `GET /v1/chat/runs/{runId}/events/resume` | active run 恢复时从 `activeRunFirstSeq - 1` 补发并 tail 到终态 |
| 停止回答 | `POST /v1/chat/runs/{runId}/stop` | REST 生命周期控制，不是 WebSocket command |
| Interaction 续接 | `POST /v1/chat/runs` + `runMode=CONTINUE_INTERACTION` | 提交意图澄清、Agent 澄清、审批或 DomainAgent 切换确认 |
| 历史版本 | `GET /messages`、`GET /messages?leafMessageId=...`、`POST /path` | 使用 `versionInfo` 展示 `1/3` 游标，切换时先刷新目标 leaf path，再保存当前 leaf |
| 新建分支 | `POST /branches` | 从指定消息创建只读历史快照分支 |
| 删除会话 | `DELETE /v1/chat/sessions/{sessionId}`、`DELETE /v1/chat/sessions` | 单个或批量软删除会话；active run 存在时由后端自动取消 |
| 文档库 | `/v1/documents/**` | 上传、列表、状态、预览、下载、改名、删除 |

如果 `BACKEND_URL=http://localhost:8080/fin/ex`，页面仍然请求 `/v1/**`；
代理会转发为 `http://localhost:8080/fin/ex/v1/**`。WebSocket 也同理转发到
`/fin/ex/v1/chat/ws`。

## 联调建议

1. 创建会话或直接发送第一条消息。
2. 发送 run 后观察 WebSocket 日志和消息增量输出。
3. 输出中途点击“复制页签”，新页签会读取同一 `sessionId`，先加载历史，再通过 run event resume 持续恢复到本轮 run 终态。
4. 输出中途点击“停止回答”，观察 `run.cancelled` 是否通过 WebSocket 或 Event Resume 到达。
5. 上传文档，选择“作为附件”，再发送消息确认 `attachments[{documentId}]` 能进入请求。
6. 测试 DomainAgent 路径时，如果后端配置 `financeex.storage.provider=api-store`，上传区可在 multipart `metadata` 中填写 `{"skillId":"skill_xxx"}`；发送区使用 `targetType=DOMAIN_AGENT,targetId=skill_xxx` 显式选择领域 Agent。如 DomainAgent 还需要额外业务参数，可在 `metadata.sceneParam` 中填写 JSON object。后端会进入 `DOMAIN_AGENT` 路由并绑定当前会话；若带附件，`metadata.sceneParam.docList` 中的 `docId/url` 必须匹配已选择附件的文档库 `providerDocument.docId/url`。若企业鉴权依赖 Cookie，请先在“鉴权请求头”保存完整 Cookie/header，代理会把 Cookie 注入上传入口，后端再按存储配置决定是否透传给 api-store。
7. 对一条 user 消息点击编辑并重新提问，确认旧消息不变、新 user sibling 出现在版本游标中。
8. 对一条 assistant 消息点击重新生成，确认同一 user 下出现新的 assistant sibling。
9. 从某条历史消息创建分支，确认分支历史消息为只读，后续新增消息仍可继续编辑或重新生成。
10. 输出中途删除会话，确认后端自动取消 active run；页面删除成功后应移除该会话并退订对应 topic，若随后收到 `run.cancelled` 或 `done` 可忽略。

## 跨页签续传测试

测试进行中输出恢复时，建议使用下面的顺序：

1. 在页签 A 中选择或创建会话，发送一条会产生较长输出的问题。
2. 在输出尚未完成时点击“复制页签”，打开页签 B。
3. 页签 B 会先读取历史消息和 `stream-status`，如果发现 active run，则不会 replay `localStorage` 中的未完成 run 事件，而是调用 `runs/{activeRunId}/events/resume?afterSeq=activeRunFirstSeq-1` 补齐当前回答已经生成的事件，并继续接收后续 live event 直到 run 终态。
4. 本轮 run 恢复期间，页签 B 不会再对同一个 run 发 WebSocket `subscribe`；后续新提问仍按 `/v1/chat/runs + WebSocket subscribe` 走实时通道。
5. 也可以手动刷新页签 B，或关闭页签 A 后在页签 B 点击“事件恢复”“恢复 active run”验证恢复链路。

这里的关键点是：`stream-status.latestSeq` 只表示服务端事件事实源的最新位置，不能直接作为客户端已消费游标。active run 恢复统一从 `activeRunFirstSeq - 1` 做 run 级事件恢复 catchup，并通过 `sessionId + sequence` 去重；联调台只在本地维护每个 session 的最大 `sequence`，不会向服务端发送消费确认命令。

## 注意事项

- 该前端不会传 `tenantId/userId`，身份必须由后端入口解析。
- 自定义鉴权请求头只存在于浏览器 localStorage 和本地代理内存；代理重启后刷新页面或重新点击“保存请求头”即可重新同步。
- WebSocket 地址固定为同源代理路径 `/v1/chat/ws`。
- 本页新建 run 的实时输出走 WebSocket topic；active run 恢复走 run 级事件恢复，先补发再接续 live 到终态。
- 本地事件缓存只用于非 active 场景的测试辅助；active run 恢复必须以服务端 run 级事件恢复为准，不是生产前端的持久化方案。

## 工作台步骤详情

在联调台顶部打开「工作台步骤详情」，填入用户可见的任务 ID 和步骤 ID。页面使用当前代理登录身份请求
`GET /v1/chat/tasks/{taskId}/steps/{stepId}/process?include=humanConfirmations`。步骤详情展示以下内容。

- 当前待办和只读的历史人工处理卡。历史卡每页最多 20 张，用 `confirmationCursor` 翻页。
- 执行摘要 `summary`、完成时上报的执行动作 `executionDetails` 和历史执行操作 `operations`。每页最多 20 条操作，用 `cursor` 独立翻页。展开操作可见过程记录，执行动作保留在每一页。
- 步骤为 `COMPLETED` 且当前用户的响应含有效 HTTPS `resultUrl` 时，显示「查看步骤结果」。点击后在新标签页打开业务结果页，保持原有查询位置。缺少该字段的步骤仍可查看执行记录和人工处理历史。

窗口打开时每 5 秒重查，返回窗口和点击「去办理」时立即复核；权限变化、另一位用户办结或者等待轮次变化后，操作入口会随服务端结果更新。

通过启动参数 `WORKBENCH_CARD_ROUTES` 配置各应用和卡片类型对应的产品 HTTPS 办理页。将示例域名换为实际产品地址：

```bash
WORKBENCH_CARD_ROUTES='{"finance":{"transit-review":"https://finance.example.invalid/transit/review"}}' npm start
```

联调台为该地址添加 `taskId`、`stepId`、`waitEventId`、`cardId` 四个查询参数。产品办理页需按这四个标识定位本人可办的工作项，再用产品自己的登录态核验用户、轮次及卡片，加载表单、办理业务并由 Agent 上报办理回执。
业务单号 `caseRef` 可以随卡片展示；办理页应通过上述标识在产品侧取得单号，联调台不会把卡片内的业务数据拼进 URL。
路由配置会发送给浏览器，只填写公开页面地址。未配置的待办保留展示，历史卡始终只读。待办卡可通过与 `cardId` 同层的 `cardUrl` 指定 HTTPS 渲染资源，由宿主渲染器展示。缺省或宿主无法渲染时展示默认卡面。宿主可实现 `window.renderWorkbenchConfirmation({ cardUrl, data, readOnly })`，返回 DOM 元素或解析为 DOM 元素的 Promise。「去办理」入口取自路由配置，步骤结果入口取自步骤顶层 `resultUrl`。业务结果页使用产品自身的登录身份。

内置卡面和宿主渲染器使用同一份数据。待办展示卡片的 `data`。已办理卡有 `resultData` 时，直接展示服务端合并后的问卷，包含原题、选项和回执的答案。其余历史卡展示 `displayData` 中完整的发卡内容。宿主收到历史卡时，`readOnly` 为 `true`。

在此前端目录执行 `node --test` 可校验步骤结果展示、操作与人工历史翻页、办理路由及权限变化后的刷新。
