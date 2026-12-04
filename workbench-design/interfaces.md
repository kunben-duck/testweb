# 工作台 HTTP 与独立 WebSocket 契约（拟议 v1）

以下是拟议接口。EX-Workbench 作为一个服务部署，每个实例包含 Manager 和 Runner 两个组件。Manager 提供 HTTP 和工作台 WebSocket，Runner 在服务内领取根任务 Run，只调用该根任务选定的 SuperAgent。SuperAgent 可以是 EX Supervisor，也可以是获准的领域 Agent，两者使用同一工作台契约，通过本轮响应流回报计划、步骤进展、待办和最终结果。用户可以查看 SuperAgent 上报的步骤，步骤执行与内部 Agent 调用由 SuperAgent 安排。

## HTTP 请求及响应

前缀 **/v1/workbench**。人用登录身份；产品、Agent、定时器用企业服务身份。租户、可代表的应用/用户及可选作 SuperAgent 的 Agent 来自可信授权。网关若不能提供这些断言则默认拒绝；不接收自报 tenantId、万能服务 Token 或伪造的调用方头。列表按 owner 或有效协作成员求并集去重，不对全员开放。

| 方法与相对路径 | 调用方 / 输入 | 返回及边界 |
| --- | --- | --- |
| POST /tasks | Web/Mobile、服务、Supervisor 对话共用；requestId、appId/appName、title、locale、ownerId、responsibleAgent、executors（可空数组）、agentExecutionStatus、creationChannel。responsibleAgent 指定根任务的 SuperAgent，kind 为 SUPERVISOR 或 DOMAIN。可选业务字段、来源上下文凭据 | 201 新建 / 200 同内容重发：taskId、status=PENDING、version、treeSeq。不同内容用同一键 409。归属不合法不读旧回执。 |
| GET /tasks | 当前用户；可选 relation=OWNED/PARTICIPATING、appId、status、已登记扩展筛选、cursor、limit | 200 {items,nextCursor}；默认仅列未删除根任务。稳定按 creationDate、taskId 倒序；游标绑定主体与筛选。 |
| GET /tasks/{id} | 有权成员；根或子 taskId | 200 节点字段、直接分组和子节点概况、可见待办引用、allowedActions、节点 version 与一致的根 treeSeq。根详情给出可见活动 Run。步骤详情返回 rootTaskId 和 SuperAgent 上报的 stepKey；Manager 为同一根任务的稳定 stepKey 分配稳定的展示节点 taskId。大计划按同一树版本分页，版本变化时重新取基线。 |
| POST /tasks/{id}/actions | 根任务所有者/获准的服务；id 取根 taskId，action=START/PAUSE/RESUME/TERMINATE/RETRY，expectedVersion、idempotencyKey；终止需明确确认 | 202 {commandId,taskId,status,runId?} 表示已登记，未必已执行。RUNNING 时重复 START 用新键应冲突；同键返回原回执。授权启动和恢复均指向根任务绑定的 SuperAgent。展示节点的 allowedActions 不包含执行控制，向该节点提交上述动作返回 409。 |
| GET /tasks/{id}/interactions/{qid} | 有根任务权限且在待办受理范围的成员，待办带 stepKey 时同时校验步骤访问权限，id 取根 taskId | 200 {interactionId,status,sourceRunId,stepKey?,question,options/formRef,expiresAt?}。可选 stepKey 定位发起待办的展示步骤。关闭或过期后不再返回可操作表单。 |
| POST /tasks/{id}/interactions/{qid}/answers | 授权复核人；idempotencyKey、answer（及已授权文件引用）；路径绑定根任务与待办，Manager 核验来源 Run、等待轮次、根任务与受理权限；待办带 stepKey 时同时校验步骤访问权限 | 202 {interactionId,status:"ANSWERED",runId}。保存答案并登记根任务的恢复 Run，Runner 把答案返回同一 SuperAgent。键冲突/已由他人处理 409，过期 410。 |
| GET /tasks/{id}/runs | 当前任务可见成员；cursor、limit | 200 {items:[{runId,previousRunId,status,agentId,summary}],nextCursor}。根任务列出历轮 SuperAgent 调用。步骤节点没有工作台 Run，返回空列表；查看该步骤所属执行时使用根任务的历史。 |
| GET /runs/{runId}/process | 核验所属任务及内容权限；cursor、limit | 200 {runId,parts,nextCursor,archivedOutputSeq}。有步骤归属的 Part 返回 stepKey，前端可定位到对应步骤。按固定归档水位分页，之后通过工作台 WS 看余下的热流。长期摘要与附件受控引用来自持久化，不用热流拼整个历史。 |
| GET /tasks/{rootId}/events | 成员；afterTreeSeq、limit | 200 {events,nextTreeSeq,hasMore}；严格递增、按人投影。游标过期 410 并给快照入口。 |
| POST /tasks/{id}/sessions | 已获准对话者；requestId；服务端检索该用户默认关联会话 | 201 新建 / 200 已有 {sessionId,taskId}；不同成员取得不同私聊；普通追问可以用聊天 Runs，但聊天 WS 只消费私聊。 |
| DELETE /tasks/{id} | 根任务 owner；If-Match 携节点版本，明确确认，Idempotency-Key | 已完成/已终止才可逻辑删除，204 无正文；不隐式停止整树。 |
| GET /tasks/{id}/logs | 有审计读取权的成员；cursor、limit | 200 {items,nextCursor}，含 actor、time、object、action、decision；按权限脱敏。 |

### 月结复核调用示例

以下均为拟议请求正文或响应正文。第三方或定时器创建时，principal 可以是服务，ownerId 仍是经授权的业务责任人。CHAT 创建另带仅本次有效的 taskCreationContext，验签绑定原会话、用户、Run 和技能，不向其他场景发放。

```json
{"requestId":"req-close-11","creationChannel":"EXTERNAL","appId":"finance","appName":"财务工作台","locale":"zh-CN","ownerId":"u-zhou","title":"11 月月结账差复核","responsibleAgent":{"id":"close-lead","name":"月结主责","kind":"DOMAIN"},"executors":[],"agentExecutionStatus":"IDLE","members":["u-lin"]}
```

```json
{"taskId":"T100","status":"PENDING","version":1,"treeSeq":1}
```

复核人启动 T100 时调用 `POST /tasks/T100/actions`。

```json
{"action":"START","expectedVersion":1,"idempotencyKey":"start-close-11"}
```

```json
{"commandId":"cmd-start-11","taskId":"T100","status":"PENDING","runId":"R_A1"}
```

SuperAgent 在 R_A1 报告核差步骤（stepKey 为 recon）需要人工答复，Manager 将根任务 T100 置为 WAITING_HUMAN。复核人调用 `POST /tasks/T100/interactions/Q1/answers`。

```json
{"taskId":"T100","interactionId":"Q1","idempotencyKey":"answer-Q1-01","answer":{"decision":"ACCEPT"}}
```

```json
{"interactionId":"Q1","status":"ANSWERED","runId":"R_A2"}
```

R_A2 仍属于 T100，Runner 使用 R_A1 已登记的恢复点，把 Q1 的答案发给原 SuperAgent。SuperAgent 决定后续步骤并显式上报整单结果。

正文重复路径 ID 时必须相等；客户端不能覆写技能、下游会话或恢复点。错误统一返回 `{code,message,requestId,details?}`。400 格式/字段错误；401 未认证；403 超出已知权限（不可见对象统一 404）；409 幂等冲突、轮次或版本不符；410 过期；413 太大；429 限流；503 缺映射/依赖不可用。重试复用原键，409 状态竞争先读最新版本，禁止为未知投递结果换键重做。

## 实时连接与报文

前端单独建立 **wss://{host}/v1/workbench/ws**。普通聊天已有连接时，工作台另发起一次 HTTP Upgrade。网关、origin 白名单、会话鉴权、工作台连接数/带宽预算、订阅授权和关闭生命周期独立；可以复用网络基础设施或库，不跨协议路由消息。工作台页面关闭只释放工作台订阅与发送缓冲。

| 订阅键 | 含义与游标 | 不发送的内容 |
| --- | --- | --- |
| task:T100 | 根任务的业务变化，包括 SuperAgent 上报的计划、步骤状态、摘要、待办引用、可见的根任务 Run；用 afterTreeSeq | 不广播用户答案、附件 URL、文本增量或私聊 |
| run:R_A1 | 根任务某轮 SuperAgent 执行的展示输出；用 afterOutputSeq。通过 T100 的 Runs 选择 R_A1 或 R_A2，带 stepKey 的输出可在对应步骤下展示，步骤状态从树主题接收 | 不复用聊天 topic、聊天 afterSeq，也不把结束帧当作任务完成 |

以下为同一连接的独立 JSON 消息（JSONL，一行一帧）；在查询响应水位基础上订阅，ACK 不代表输出已全部收到：

```jsonl
{"type":"subscribe","requestId":"sub-tree","topic":"task:T100","afterTreeSeq":20}
{"type":"subscribed","requestId":"sub-tree","topic":"task:T100","afterTreeSeq":20}
{"type":"task.change","topic":"task:T100","treeSeq":21,"taskId":"T100","change":{"type":"human.input_required","status":"WAITING_HUMAN","interactionId":"Q1","stepKey":"recon"}}
{"type":"subscribe","requestId":"sub-run","topic":"run:R_A1","afterOutputSeq":40}
{"type":"subscribed","requestId":"sub-run","topic":"run:R_A1","afterOutputSeq":40}
{"type":"run.output","topic":"run:R_A1","runId":"R_A1","outputSeq":41,"stepKey":"recon","event":{"type":"text.delta","payload":{"delta":"已核对凭证 J17。"}}}
{"type":"unsubscribe","requestId":"end-run","topic":"run:R_A1"}
{"type":"unsubscribed","requestId":"end-run","topic":"run:R_A1"}
```

这组树/输出水位用于说明重连，非最小月结样例的来源帧号。只推送展示协议定义的正文、可展示过程摘要、工具/卡片及结束。受限卡片从服务端逐人投影；无权看某条内容但可看该流时只返回 `cursor.advance`（该 topic/游标，无数据）。彻底撤权发 `subscription.revoked` 并停止；所有历史读取也复核权限。新 Run 有自己的输出游标，从 0 起，恢复后订阅 run:R_A2 时使用该 Run 自己的游标。

### 客户端从工作台实例 A 切换到实例 B

1. 实例 B 的 Manager 重新认证客户端和 topic；`lastSeen` 来自该设备**实际连续显示**的最后序号。新设备没有游标则先 HTTP 取归档快照及归档水位，不假定它看过另一台电脑的内容。
2. 如果 lastSeen 小于数据库连续归档水位 D，先从 openGauss 补 `(lastSeen,D]`。D=40 且用户已看到 40 时直接跳过这步。从 41 按序读取 Redis **已有**记录到 80，批量分页；期间新增 81+ 仍在同一流。若热数据已转存，先重新读归档水位，拼接同一区间。
3. 随后用**最后已消费的 Redis 条目位置**阻塞读后续数据（逻辑 outputSeq 与 Redis ID 有明确映射），不是从“现在/$”开始。每个实例的 Manager 可以按权限共享本机每个 topic 的读取器，向本机多个连接分发。不同实例要各自看见事件；归档器可竞争消费，前端广播端不能用一个竞争消费者组分摊事件。
4. 任何重复按 (topic,seq) 去重。发现跳号先向热流/归档补齐；实在无法补齐则发 `refresh.required`，含原因和可信水位。永久丢失未归档输出要明确提示“不完整”，不能把 80 伪装成连续 40。树流类似：业务事实先落库，Redis 只发提交后的增量，Outbox 可补发；**不逐 token 轮询数据库**。
5. 无活动读者可释放本机读取器，不影响后台工作。慢客户端队列设字节数/消息数上限，溢出时提示续订并断开；处理心跳、空闲退出、重连退避。若 WS 不可用，建议可选 GET /v1/workbench/stream（text/event-stream，一次一个授权 topic，使用同类专属游标），仍不回退到聊天 WS。
