# 工作台前端：HTTP、WS、SSE 与任务私聊

> 目标契约示例，不是运行记录。示例源：[详细设计与逐笔账本](workbench-task-redesign.md)。

[前端 Swagger](../../openapi/workbench-frontend-v1.json) · [总 Swagger](../../openapi/workbench-tasks-v1.json) · [离线数据流](agent-task-dataflow.html)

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

**列表和详情的读模型。** items 是列表摘要，不是把任务主表直接序列化；未提供的可选属性可以省略。两者都在任务对象顶层返回 appId 和 appName。同名但 appId 不同的应用不合并；不传 appId 只取消应用筛选，不扩大用户的可见范围。公开 Agent/Skill 展示名，不展示内部业务 ID；参与人与责任人只取业务授权所需身份。个人卡片的可见范围不是对卡片后端的业务授权。列表打开时读列表，可复用用户级“列表已变”提示重查；不要为了列表一次订阅每个任务。下面是事务 07 已提交、周复核看到的完整调用示例（未提供的可选值省略）。

`GET /v1/chat/tasks?relation=PARTICIPANT&appId=finance&status=RUNNING&limit=50` → `200`：

```json
{"items":[{"taskId":"task_0123456789abcdef0123456789abcdef","title":"十一月月结账差复核","status":"RUNNING","owner":{"id":"u-lin","name":"林会计"},"appId":"finance","appName":"财务工作台","progress":{"completed":0,"total":2},"responsibleAgent":{"name":"月结主责"},"createdAt":"2026-11-30T01:01:00Z"}],"nextCursor":null}
```

`GET /v1/chat/tasks/task_0123456789abcdef0123456789abcdef` → `200`：

```json
{"taskId":"task_0123456789abcdef0123456789abcdef","title":"十一月月结账差复核","status":"RUNNING","owner":{"id":"u-lin","name":"林会计"},"appId":"finance","appName":"财务工作台","progress":{"completed":0,"total":2},"responsibleAgent":{"name":"月结主责"},"createdAt":"2026-11-30T01:01:00Z","locale":"zh","creator":{"type":"PRODUCT","id":"finance","name":"财务工作台"},"participants":[{"id":"u-zhou","name":"周复核"}],"collaboratingAgents":[{"name":"对账助手"}],"executingAgents":[{"name":"月结主责"}],"recommendedSkills":[],"tags":[],"extensions":{"currency":"CNY"},"startedAt":"2026-11-30T01:03:00Z","elapsedSeconds":240,"taskVersion":"3","assignmentVersion":"1","feedSeq":"5","lastTaskOutputSeq":"2","groups":[{"groupId":"g1","title":"复核","sortOrder":1,"progress":{"completed":0,"total":2}}],"steps":[{"stepId":"s1","groupId":"g1","title":"核差","sortOrder":1,"status":"WAITING_HUMAN","waitEventId":"wait-1","stepVersion":"2","startedAt":"2026-11-30T01:03:00Z","lastOutputSeq":"5","plannedStart":"2026-11-30T09:03","plannedEnd":"2026-11-30T09:59","remainingSeconds":3120},{"stepId":"s2","groupId":"g1","title":"备款","sortOrder":2,"status":"RUNNING","stepVersion":"1","startedAt":"2026-11-30T01:03:00Z","lastOutputSeq":"0"}],"currentStepIds":["s1","s2"],"allowedActions":[],"plannedStart":"2026-11-30T00:00","plannedEnd":"2026-11-30T23:59","remainingSeconds":53520}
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

上例没有结果链接。对于[提供结果链接的完成回调](workbench-task-redesign.md#step-result-url)，同一 `GET /v1/chat/tasks/{taskId}/steps/{stepId}/process` 返回下面的 JSON，无须额外的查询参数。

```json
{"scope":"STEP","stepId":"s-review","status":"COMPLETED","stepVersion":"2","summary":"凭证已复核","resultUrl":"https://finance.example.invalid/reviews/J17","operations":[],"lastOutputSeq":"0","nextCursor":null}
```

`resultUrl` 和 `summary`、`executionDetails`、按需查询的 `humanConfirmations` 同属步骤顶层，跨操作分页只展示一次。有链接时显示“查看步骤结果”，缺少该字段时隐藏入口。

**如何从执行过程得到当前页签：**

1. **确定最新版。** 前端从空集合开始，取完同一快照的所有授权过程页，再应用实时增量；在本任务、本步骤内跨操作按十进制 outputSeq 数值排序、去重。同一 cardId 的 UPSERT 完整替换，REMOVE 撤下；不能因重放、分页或旧响应而复活。正文、其他卡和 message.completed 不撤卡。
2. **决定是否能办。** 有可见的有效 SaaS 卡才显示 SaaS 页签。人工页签还要求当前步骤为 WAITING_HUMAN，且卡片 waitEventId 匹配该步最近一次**实际进入**此状态的已提交事件（从任务事件的 source_event_id 和该步状态迁移取得，不以最新 taskVersion 代替）。同状态补充说明不重开等待。卡先到，只作待生效描述；状态先到，只显示“待人工”，不造空表单。步骤详情以 [humanConfirmations.pending](workbench-task-redesign.md#human-confirmations) 中的可办理卡为准，同一轮已办卡进入只读历史。产品侧收到提交时再校验登录用户、业务权限、本轮待办有效性及幂等。办理成功后由执行 Agent 上报回执，需要推进步骤时再提交 step.updated。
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

### 同时展示可办理卡和已办历史

打开步骤详情使用 `GET /v1/chat/tasks/{taskId}/steps/{stepId}/process?include=humanConfirmations`。按步骤展示 `humanConfirmations.pending` 和 `humanConfirmations.history.items`。两组卡片的 `cardUrl` 均为可选顶层字段，省略时按 `cardType` 默认渲染。办理资格以 `canHandle` 为准。待办卡的 `data` 和授权步骤事件的 `runtime.card` 载荷中保留原始字符串，包括换行和 Markdown 格式。`displayData` 来自原卡；只有 `HANDLED` 项可以另外返回 Agent 上报的 `resultSummary` 和 `resultData`。两者都可省略，不合并、不互相推导；结构化结果保留 JSON 类型、嵌套和数组顺序。省略 `include` 时保留原过程响应。

以下接上文同轮两张卡的例子。操作分页选取一条已结束的操作，卡片集合跨本步骤所有操作查询。即使旧操作的 Parts 中没有已办卡，仍可回看本轮已核实的登记号。

```json
{"scope":"STEP","stepId":"s1","status":"WAITING_HUMAN","stepVersion":"3","summary":null,"waitEventId":"wait-1","lastOutputSeq":"4","operations":[{"operationId":"op-a","status":"COMPLETED","content":"登记第一笔在途款","startedAt":"2026-11-30T01:04:00Z","finishedAt":"2026-11-30T01:05:00Z","parts":[]}],"nextCursor":"opaque-operation-cursor","humanConfirmations":{"pending":[{"cardId":"card-b","waitEventId":"wait-1","appId":"finance","cardType":"transit-review","title":"复核第二笔在途款","status":"PENDING","canHandle":true,"createdAt":"2026-11-30T01:06:00Z","data":{"caseRef":"case-18"}}],"history":{"items":[{"cardId":"card-a","waitEventId":"wait-1","appId":"finance","cardType":"transit-review","title":"复核第一笔在途款","status":"HANDLED","canHandle":false,"createdAt":"2026-11-30T01:04:00Z","handledAt":"2026-11-30T01:09:00Z","resultSummary":"登记号 J17 已核实","resultData":{"decision":"matched","checks":[{"itemCode":"VAT","passed":true}]},"displayData":{"caseRef":"case-17"}}],"nextCursor":null}}}
```

当前可办卡需同时满足当前任务可见、卡片受众可见、执行指派有效、等待轮次匹配、未办结、未撤回。前端仅对 pending 中 `canHandle=true` 的卡启用产品办理组件；业务提交时产品再校验权限与重复办理。历史按轮次和卡号区分，同轮重复更新卡面只展示一项。所有历史项只读，可展示授权的 `displayData`；办理摘要和结构化结果仅随已办项返回。`HANDLED` 有业务回执，`WITHDRAWN` 表示已撤回，`CLOSED_UNCONFIRMED` 表示该卡已无法办理且没有办理回执（包括等待结束或执行授权变更）。旧任务只能依据已有卡片和状态事件还原，不能据此推断办理人或时间。

随步骤进入待人工一起提交的卡片使用相同的读取方式。任务 topic 的 `STATE_CHANGE` 指出受影响的步骤并提示刷新，实际进入等待时会带上状态和 waitEventId。打开步骤的前端从 `task:{taskId}:step:{stepId}` 接收 `STEP_OUTPUT`，授权用户在 `runtime.card` 的 `payload.data` 中取得办理选项，在 `payload.cardUrl` 中取得可选的渲染地址。任务成员如果不在卡片受众中，只收到该步骤相同 offset 的 `refresh:true` 提示。首次打开、重连或收到刷新提示时，查询 `GET /v1/chat/tasks/{taskId}/steps/{stepId}/process?include=humanConfirmations`；当前用户可办理的卡在 `humanConfirmations.pending`，逐卡回执后在 `humanConfirmations.history.items` 只读展示。每张随状态提交的卡占一个步骤输出序号，独立于任务的 feedSeq；这些卡不新增前端执行历史中的 operation。

`cursor/limit` 只控制执行过程分页。`confirmationCursor/confirmationLimit` 只控制历史卡分页，须与 `include=humanConfirmations` 一起使用；后者默认 50，范围 1–200。将 `humanConfirmations.history.nextCursor` 原样传给下一次查询；每次均重新校验当前成员和卡片受众，失权的用户不再看到相应历史。换执行方或主责指派会关闭旧办理入口，仍有读取权限的用户可继续查看旧卡的只读摘要。待办列表不会被历史分页截断。历史游标失效时重新读取第一页。收到步骤状态、卡片或办理回执刷新通知后重取详情；WS/SSE 不推送历史办理摘要或结构化结果。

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

### 来源会话中点击启动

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

### 4.1 变化通知中的刷新与执行授权

事务 13 提交后，`GET /v1/chat/tasks/{taskId}/events?afterFeedSeq=7&limit=1` 的一页如下。两个变化都要重读，但只有既有 s2 真正换了执行授权。判断依据是执行者 ID 集合或授权代数变化，不是数组顺序或显示名。不能把普通 refresh 当成授权变化，也不能从通知得到执行者名单。

```json
{"items":[{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef","offset":"8","details":{"event":{"kind":"STATE_CHANGE","taskVersion":"6","changes":[{"type":"step.updated","objectId":"s2","refresh":true,"executorsChanged":true},{"type":"task.updated","objectId":"task_0123456789abcdef0123456789abcdef","refresh":true}]}}}],"nextAfterFeedSeq":"8","hasMore":false}
```

事务 03 同时给新步骤上报标题和执行方，通知保留标题等公开 data 并标 refresh:true，但不标 executorsChanged。事务 10 的 status 与 statusDescription 混合上报：data 只含 status，仍须 refresh。类似地，task.updated 同时改变 title 和 participants 时，data 保留 title，顶层 refresh:true；成员名单只从授权快照读取。

### 4.2 撤卡旁路：同一游标在实时与回读中的含义

接 §2.2 的 REMOVE 备选批：它替换事务 06 的位置，不与主线的 S5 尾帧同时发生。有权看原卡的用户收到 S5 撤卡，只移除 case-page；transit-17 的状态仍由本轮等待决定。撤卡不重发旧 URL、标题或表单内容。

```json
{"type":"task-event","topicId":"task:task_0123456789abcdef0123456789abcdef:step:s1","offset":"5","details":{"event":{"kind":"STEP_OUTPUT","operationId":"op-check","outputSeq":"5","type":"runtime.card","payload":{"source":"domain-agent","sourceType":"workbench.step_card","cardId":"case-page","purpose":"SAAS","action":"REMOVE","outputSeq":"5"}}}}
```

刷新时同一个 CARD Part 的公开 payload 如下。撤回标记继承原受众，不是给新用户的内容授权；未获准的用户只能收到相同 offset 的无内容刷新。按步骤游标取最新描述，不按相邻 Part 或最新操作猜测。

```json
{"source":"domain-agent","sourceType":"workbench.step_card","cardId":"case-page","purpose":"SAAS","action":"REMOVE","outputSeq":"5"}
```

## 展开 s1 后看到的完整授权流

以下为周复核的步骤事件；同一 offset 的无内容刷新示例见前节。跨操作继续上一个步骤序号，不按 operationId 重置。

```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "1",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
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
  }
}
```

```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "2",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
      "operationId": "op-check",
      "outputSeq": "2",
      "type": "message.delta",
      "payload": {
        "sourceType": "domain-agent-content",
        "delta": "差额 1,200 元。"
      }
    }
  }
}
```

```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "3",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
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
    }
  }
}
```

```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "4",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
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
        "waitEventId": "wait-1"
      }
    }
  }
}
```

```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "5",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
      "operationId": "op-check",
      "outputSeq": "5",
      "type": "message.completed",
      "payload": {
        "status": "MESSAGE_COMPLETED",
        "sourceType": "domain-agent-end"
      }
    }
  }
}
```

```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "6",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
      "operationId": "op-post",
      "outputSeq": "6",
      "type": "message.delta",
      "payload": {
        "sourceType": "domain-agent-content",
        "delta": "已登记在途款 J17。"
      }
    }
  }
}
```

```json
{
  "type": "task-event",
  "topicId": "task:task_0123456789abcdef0123456789abcdef:step:s1",
  "offset": "7",
  "details": {
    "event": {
      "kind": "STEP_OUTPUT",
      "operationId": "op-post",
      "outputSeq": "7",
      "type": "message.completed",
      "payload": {
        "status": "MESSAGE_COMPLETED",
        "sourceType": "domain-agent-end"
      }
    }
  }
}
```
