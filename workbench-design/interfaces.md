# 工作台 HTTP 与独立 WebSocket 契约（拟议 v1）

接口均为新设计。Server 是唯一互联网/企业网接入点；Runner 内部认领、心跳和控制帧提交端口不对前端开放。Agent 的响应走其被调用时的 SSE，不要求另调 `/sync`。以下 ID 为可读示例，不要求生产使用顺序号。

## HTTP：谁调用、带什么、何时算成功

前缀 **/v1/workbench**。人用登录身份；产品、Agent、定时器用企业服务身份。租户、可代表的应用/用户及可指派 Agent 来自可信授权。网关若不能提供这些断言则默认拒绝；不接收自报 tenantId、万能服务 Token 或伪造的调用方头。列表按 owner 或有效协作成员求并集去重，不对全员开放。

| 方法与相对路径 | 调用方 / 输入 | 返回及边界 |
| --- | --- | --- |
| POST /tasks | Web/Mobile、服务、Supervisor 对话共用；requestId、appId/appName、title、locale、ownerId、responsibleAgent、executors（可空数组）、agentExecutionStatus、creationChannel。可选业务字段、来源上下文凭据 | 201 新建 / 200 同内容重发：taskId、status=PENDING、version、treeSeq、assignmentVersion。不同内容用同一键 409。归属不合法不读旧回执。 |
| GET /tasks | 当前用户；可选 relation=OWNED/PARTICIPATING、appId、status、已登记扩展筛选、cursor、limit | 200 {items,nextCursor}；默认仅列未删除根任务。稳定按 creationDate、taskId 倒序；游标绑定主体与筛选。 |
| GET /tasks/{id} | 有权成员；根或子 taskId | 200 节点字段、直接分组和子节点概况、可见活动 Runs、可见待办引用、allowedActions、节点 version 与一致的根 treeSeq。不加载所有正文。大计划按同一树版本分页，版本已变则重新取基线。 |
| POST /tasks/{id}/actions | 所有者/获准的服务；action=START/PAUSE/RESUME/TERMINATE/RETRY，expectedVersion、idempotencyKey；终止需明确确认 | 202 {commandId,taskId,status,runId?} 表示已登记，未必已执行。RUNNING 时重复 START 用新键应冲突；同键返回原回执。Agent 想启动根也必须获此授权，子项用结构化启动帧。 |
| GET /tasks/{id}/interactions/{qid} | 当前节点成员且在待办受理范围 | 200 {interactionId,status,sourceRunId,question,options/formRef,expiresAt?}；关闭/过期不再给可操作表单。 |
| POST /tasks/{id}/interactions/{qid}/answers | 授权复核人；idempotencyKey、answer（及已授权文件引用）；路径绑定任务与等待轮次 | 202 {interactionId,status:"ANSWERED",runId}；键冲突/已由他人处理 409，过期 410。不以 202 代替任务完成。 |
| GET /tasks/{id}/runs | 当前任务可见成员；cursor、limit | 200 {items:[{runId,previousRunId,status,agentId,summary}],nextCursor}；按节点列多次尝试。 |
| GET /runs/{runId}/process | 核验所属任务及内容权限；cursor、limit | 200 {runId,parts,nextCursor,archivedOutputSeq}；按固定归档水位分页，之后通过工作台 WS 看余下的热流。长期摘要与附件受控引用来自持久化，不用热流拼整个历史。 |
| GET /tasks/{rootId}/events | 成员；afterTreeSeq、limit | 200 {events,nextTreeSeq,hasMore}；严格递增、按人投影。游标过期 410 并给快照入口。 |
| POST /tasks/{id}/sessions | 已获准对话者；requestId；服务端检索该用户默认关联会话 | 201 新建 / 200 已有 {sessionId,taskId}；不同成员取得不同私聊；普通追问可以用聊天 Runs，但聊天 WS 只消费私聊。 |
| DELETE /tasks/{id} | 根任务 owner；If-Match 携节点版本，明确确认，Idempotency-Key | 已完成/已终止才可逻辑删除，204 无正文；不隐式停止整树。 |
| GET /tasks/{id}/logs | 有审计读取权的成员；cursor、limit | 200 {items,nextCursor}，含 actor、time、object、action、decision；按权限脱敏。 |

### 实际调用示例

以下均为拟议请求正文或响应正文。第三方或定时器创建时，principal 可以是服务，ownerId 仍是经授权的业务责任人。CHAT 创建另带仅本次有效的 taskCreationContext，验签绑定原会话、用户、Run 和技能，不向其他场景发放。

```json
{"requestId":"req-close-11","creationChannel":"EXTERNAL","appId":"finance","appName":"财务工作台","locale":"zh-CN","ownerId":"u-zhou","title":"11 月月结账差复核","responsibleAgent":{"id":"close-lead","name":"月结主责","kind":"DOMAIN"},"executors":[],"agentExecutionStatus":"IDLE","members":["u-lin"]}
```

```json
{"taskId":"T100","status":"PENDING","version":1,"treeSeq":1,"assignmentVersion":1}
```

POST /tasks/T100/actions：

```json
{"action":"START","expectedVersion":1,"idempotencyKey":"start-close-11"}
```

```json
{"commandId":"cmd-start-11","taskId":"T100","status":"PENDING","runId":"R_A1"}
```

POST /tasks/T101/interactions/Q1/answers 与响应：

```json
{"taskId":"T101","interactionId":"Q1","idempotencyKey":"answer-Q1-01","answer":{"decision":"ACCEPT"}}
```

```json
{"interactionId":"Q1","status":"ANSWERED","runId":"R_B2"}
```

正文重复路径 ID 时必须相等；客户端不能覆写技能、下游会话或恢复点。错误统一返回 `{code,message,requestId,details?}`。400 格式/字段错误；401 未认证；403 超出已知权限（不可见对象统一 404）；409 幂等冲突、轮次或版本不符；410 过期；413 太大；429 限流；503 缺映射/依赖不可用。重试复用原键，409 状态竞争先读最新版本，禁止为未知投递结果换键重做。

## 实时连接与报文

前端单独建立 **wss://{host}/v1/workbench/ws**。Runs 的聊天连接即使已打开，仍需另一次 HTTP Upgrade。网关、origin 白名单、会话鉴权、工作台连接数/带宽预算、订阅授权和关闭生命周期独立；可以复用网络基础设施或库，不跨协议路由消息。工作台页面关闭只释放工作台订阅与发送缓冲。

| 订阅键 | 含义与游标 | 不发送的内容 |
| --- | --- | --- |
| task:T100 | 根树业务变化，包括根/分组/子孙状态、摘要、待办引用、允许发现的 Run；用 afterTreeSeq | 不广播用户答案、附件 URL、文本增量或私聊 |
| run:R_B1 | **工作台连接内**某次执行的展示输出；用 afterOutputSeq。点击 T101 时先列该节点的 Runs，再选 R_B1/R_B2；无步骤时可订主任务 Run | 不复用聊天 topic、聊天 afterSeq，也不把结束帧当作任务完成 |

以下为同一连接的独立 JSON 消息（JSONL，一行一帧）；在查询响应水位基础上订阅，ACK 不代表输出已全部收到：

```jsonl
{"type":"subscribe","requestId":"sub-tree","topic":"task:T100","afterTreeSeq":20}
{"type":"subscribed","requestId":"sub-tree","topic":"task:T100","afterTreeSeq":20}
{"type":"task.change","topic":"task:T100","treeSeq":21,"taskId":"T101","change":{"type":"human.input_required","status":"WAITING_HUMAN","interactionId":"Q1"}}
{"type":"subscribe","requestId":"sub-b","topic":"run:R_B1","afterOutputSeq":40}
{"type":"subscribed","requestId":"sub-b","topic":"run:R_B1","afterOutputSeq":40}
{"type":"run.output","topic":"run:R_B1","runId":"R_B1","outputSeq":41,"event":{"type":"text.delta","payload":{"delta":"已核对凭证 J17。"}}}
{"type":"unsubscribe","requestId":"end-b","topic":"run:R_B1"}
{"type":"unsubscribed","requestId":"end-b","topic":"run:R_B1"}
```

这组树/输出水位用于说明重连，非最小月结样例的来源帧号。只推送展示协议定义的正文、可展示过程摘要、工具/卡片及结束。受限卡片从服务端逐人投影；无权看某条内容但可看该流时只返回 `cursor.advance`（该 topic/游标，无数据）。彻底撤权发 `subscription.revoked` 并停止；所有历史读取也复核权限。新 Run 有自己的输出游标，从 0 起，不能将 R_B1 的 41 用在 R_B2。

### Server A 切到 B：数据库 40，热流 80

1. Server B 重新认证客户端和 topic；`lastSeen` 来自该设备**实际连续显示**的最后序号。新设备没有游标则先 HTTP 取归档快照及归档水位，不假定它看过另一台电脑的内容。
2. 如果 lastSeen 小于数据库连续归档水位 D，先从 openGauss 补 `(lastSeen,D]`。D=40 且用户已看到 40 时直接跳过这步。从 41 按序读取 Redis **已有**记录到 80，批量分页；期间新增 81+ 仍在同一流。若热数据已转存，先重新读归档水位，拼接同一区间。
3. 随后用**最后已消费的 Redis 条目位置**阻塞读后续数据（逻辑 outputSeq 与 Redis ID 有明确映射），不是从“现在/$”开始。Server 可以按权限共享本机每个 topic 的读取器，向本机多连接扇出。不同 Server 要各自看见事件；归档器可竞争消费，前端广播端不能用一个竞争消费者组分摊事件。
4. 任何重复按 (topic,seq) 去重。发现跳号先向热流/归档补齐；实在无法补齐则发 `refresh.required`，含原因和可信水位。永久丢失未归档输出要明确提示“不完整”，不能把 80 伪装成连续 40。树流类似：业务事实先落库，Redis 只发提交后的增量，Outbox 可补发；**不逐 token 轮询数据库**。
5. 无活动读者可释放本机读取器，不影响后台工作。慢客户端队列设字节数/消息数上限，溢出时提示续订并断开；处理心跳、空闲退出、重连退避。若 WS 不可用，建议可选 GET /v1/workbench/stream（text/event-stream，一次一个授权 topic，使用同类专属游标），仍不回退到聊天 WS。
