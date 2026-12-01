# Workbench Runner 与责任 Agent：chat-SSE v1（拟议）

只有一跳：**Runner 发一次 HTTP POST；Agent 在这个请求的 SSE 响应里持续发帧**。领域 Agent 不需要开放命令投递或主动回调 EX 的专用接口。EX Supervisor 作为责任 Agent 时由内部适配器提供相同语义。普通聊天输出可复用展示解析器；没有实现本协议的聊天端点只能问答，不能从其正文推断出任务控制帧。

## 1. 一轮请求是什么

目标 URL 取技能登记的受信聊天端点，不接受任务输入指定 URL。请求 `Content-Type: application/json`，`Accept: text/event-stream`。认证取经批准的本次用户或服务委托上下文，不发前端 WS 票据、不将 Cookie 入库。HTTP 2xx 表示取得响应流，不表示 Agent 已完成任何任务。

| 字段 | 发送规则 |
| --- | --- |
| skillId / sessionId | Runner 按 tenant + 业务 agentId 映射真实技能。sessionId 是该任务、责任 Agent 和指派代次下的下游会话；同一 B 续跑可复用，换 Agent 不能沿用。 |
| runId / messageId / query | 一次逻辑执行的稳定 ID、该次请求消息 ID 和非空指令。网络对账/重传使用同一组 ID，人工续跑是新一组 ID。 |
| workbench.taskId / parentTaskId | 当前被授权任务。子项必带父 ID；根不带。父或兄弟 ID 不是写权限。 |
| contextRef / inputRefs | 本轮授权的目标、环境、可见历史和文件/片段清单；上下文引用需双方能按身份解析，不能把对象存储路径当作下载授权。 |
| previousRunId / resumeRef | 续跑指向**本任务**上一轮和它已提交的等待点；不是父 Run ID。新 Agent 须重新授权/交接，不能消费旧技能私有 token。 |
| interaction / childResults | 人工恢复时带原待办 ID 和结构化答案；汇合恢复带授权子结果。首次执行不传两者；不重放整条 SSE 或私聊历史。 |

例如 B 恢复（五轮逐字样例见 [monthly-close.json](monthly-close.json)）：

```json
{"skillId":"skill-recon-017","sessionId":"s-recon-101","runId":"R_B2","messageId":"M_B2","query":"根据复核人的确认继续核差。","workbench":{"taskId":"T101","parentTaskId":"T100","contextRef":"CTX_B","inputRefs":["ledger11/J17"],"previousRunId":"R_B1","resumeRef":"K_B1","interaction":{"id":"Q1","answer":{"decision":"ACCEPT"}}}}
```

## 2. 线格式与顺序

每个 SSE 消息以空行结束；UTF-8，`data:` 是**一个完整 JSON 对象**。HTTP chunk 可以拆开或合并多条消息；不要按换行切 JSON 或假定一个网络包就是一个帧。注释心跳如 `: keepalive` 不分配 seq。v1 通过接入注册协商，不将新增字段强塞给普通问答请求。

```text
data: {"eventId":"R_B1-1","runId":"R_B1","taskId":"T101","seq":1,"type":"human.input_required","data":{"interactionId":"Q1","question":"是否接受 J17 的 320 元差异？","options":[{"value":"ACCEPT","label":"接受"},{"value":"REJECT","label":"退回"}],"resumeRef":"K_B1"}}

```

所有非心跳帧均需 eventId（本 Run 内不可复用）、runId、taskId、从 1 连续递增的整数 seq、type 和对象 data。Runner 将信封与本次请求绑定；控制服务从已认证 Runner 租约取得身份与 fence，而不是相信帧里的 taskId。相同键、相同规范化内容是重发；同键异内容或复用 seq 是协议冲突。单 Run 串行接收和判定，同树不同节点可并行。丢序时停在缺口；不能执行后面的“完成”来掩盖缺帧。

| type | data：必填与限制 | 被接受后发生什么 |
| --- | --- | --- |
| `output.frame` | `frame`：双方约定的普通领域展示 JSON，一帧可以解析为零到多条展示事件 | 分段保存可公开过程摘要、工具、正文、业务卡片。SaaS 卡 URL 校验来源和权限；非控制帧不得更改状态，不请求或记录模型隐藏推理。 |
| `task.metadata.updated` | `baseVersion`、`set` 对象和/或 `unset` 键数组，至少一个非空 | 对当前节点白名单字段做原子局部更新；见下节。 |
| `plan.proposed` | 父给新 `planRef`，初次给 groups、children（稳定局部 key）；修订时加 `previousPlanRef`，发送完整目标计划 | Server 验证后分配/复用 groupId、taskId，并提交一个树事件。只规划，不执行。 |
| `children.start_requested` | `planRef,childKeys,mode,afterDispatch,resumeRef`；mode 为 PARALLEL 或 SERIAL；V1 afterDispatch=WAIT_CHILDREN | Server 只接受当前计划中属于发起者的可启动直接子项。按批建 join，一次性派发；父 Run 保存等待点、释放 SSE。 |
| `human.input_required` | `interactionId,question,resumeRef`；选项或登记过的 `formRef`，可附有界权限提示、截止时间 | Server 核验后原子存待办、挂起该节点并结束本轮；状态流只发引用。下一轮必须携合法答案才能继续。 |
| `task.assigned` | `baseVersion,newAgentId,reason,handoffRef`；新 Agent 必须在登记的可委派范围 | 请求交接当前层级。Server 核验后递增 assignmentVersion、封旧 Run；新技能用净化的交接摘要重新准入，不沿用旧恢复点。 |
| `task.paused` / `task.terminated` | 对应已登记控制 `commandId`、原因；暂停还需可恢复 `resumeRef` | 校验控制意图和权限后停止该 Run；暂停可开新 Run，终止不可续跑。 |
| `task.failed` | `code,summary,retryable`，可选受控诊断引用 | 记本层失败，阻断依赖；retryable 不是自动重做授权。 |
| `task.completed` | `summary,resultRef`（无附件时可引用持久化摘要） | 显式提交本层结果；有必需子项/待办未结则拒绝。子项完成只参与汇合，不替父报完成。 |

### 计划是怎样变成两个并行调用的

下面两条是同一 SSE 响应里的两个独立 `data` 对象（JSONL，每行一条）。第一条里的 `recon`、`voucher` 是父 Agent 的局部键；数据库提交时 Server 才分别赋予 T101、T102。第二条引用计划和键，不传或预测下游 skillId。Runner **不**看到第一条就抢先调用 B/C。

```jsonl
{"eventId":"R_A1-1","runId":"R_A1","taskId":"T100","seq":1,"type":"plan.proposed","data":{"planRef":"P1","groups":[{"key":"G1","name":"月结复核"}],"children":[{"key":"recon","groupKey":"G1","responsibleAgentId":"recon-agent","title":"核对 J17 账差"},{"key":"voucher","groupKey":"G1","responsibleAgentId":"voucher-agent","title":"检查凭证完整性"}]}}
{"eventId":"R_A1-2","runId":"R_A1","taskId":"T100","seq":2,"type":"children.start_requested","data":{"planRef":"P1","childKeys":["recon","voucher"],"mode":"PARALLEL","afterDispatch":"WAIT_CHILDREN","resumeRef":"K_A1"}}
```

组和子项可带 `sortOrder`（缺失以数组顺序初始化）；子项可带 `optional`（默认 false）、描述、计划时间。仅未启动的 optional 子项可在新计划中显式给 `disposition:"SKIP"` 和原因，由 Server 核准后置 SKIPPED；不能通过删除必需子项避开完成检查。Agent 不直接发起子 SSE，只有 EX Server 能准入 Run。

### 展示数据示例与控制帧分离

```json
{"eventId":"display-1","taskId":"T101","runId":"R_B1","seq":1,"type":"output.frame","data":{"frame":{"content":"凭证 J17 与账面相差 320 元。"}}}
```

这是另一个含输出的序列：若之后才提出 Q1，则 Q1 的来源 seq 是 2，而不是最小案例里的 1。流式正文可跨批归并；按 Run 保存解析检查点（含不完整标记/当前分段），心跳不生成正文。受限 SaaS 卡的展示适配器需输出稳定 cardId、upsert/retract、受控入口引用及可见范围；链接从服务端鉴权后解析。展示卡既不是写任务状态的授权，也不能充当有效待办；允许何种原生卡片字段、域名及办理回执列为联调项。

## 3. 元数据与任务状态不能混写

例如，此帧是独立于 PPT 最小序列的示例；若与其他帧组合，seq 需按实际顺序分配：

```json
{"eventId":"meta-7","runId":"R_B1","taskId":"T101","seq":7,"type":"task.metadata.updated","data":{"baseVersion":3,"set":{"progressNote":"已比对 11 张凭证，等待核实 J17。","planEndAt":"2026-12-03T17:30+08:00","extensions":{"period":"2026-11"}},"unset":["statusNote"]}}
```

允许 set：title、description、labels、statusNote、progressNote、planStartAt、planEndAt、executors、recommendedSkills、agentExecutionStatus 和登记的 extensions。缺失表示不变；unset 只删除可选字段，不以 null 或空串代替。集合整体替换；extensions 按已登记字段合并，移除某项使用 `extensions.<key>`；同一字段不能同时 set/unset。校验长度、范围、业务时区、计划起止；任一错误整帧不写。owner、appId、parentTaskId、权限、responsibleAgent、status、result、版本和水位禁止透过 metadata 修改。安全字段由授权管理用例、交接帧或专门状态转换处理。

baseVersion 是节点版本，不是根树游标。启动上下文可提供节点版本；若对话期间其他人改动，Server 不盲合并过期写。SSE 是**单向**响应：Server 无法通过同一响应流向 Agent 返回新 taskId 或冲突 ACK。Runner 可以按顺序处理已收到的帧；拒绝依赖性控制后停止该轮推进，记录原因，在后续对账/新 Run 中携最新版本、已接受计划及 key→taskId 映射。首次计划和随后的启动用同一 planRef + childKeys，不要求 A 在开流中途知道 T101/T102。

## 4. 规划、人工、结束与异常

- 修订计划支持增分组、改名/重排、同父移组、新增/移除未执行子项。已开跑、被依赖或有结果的项不能被“从数组消失”悄悄删除；先解决依赖/终止，历史保留。重复 key、跨父、非法 Agent、依赖环或超配额整批拒绝。SERIAL 按 childKeys 顺序逐项派发，上项成功才轮到下项；PARALLEL 可同时持有多个子 SSE。
- 明确等待帧后结束本轮，先存 Q1/K_B1 再通知；最后一个展示帧的水位随结束边界记录。只有打开有权的待办才获取选项，答案须符合保存的表单和选项。上传只传已授权文件引用。外部 SaaS 自行核实办理结果并给受信回执；点击链接或关闭卡片不能视为已答。
- Runner 把普通下游结束标记解释为“输出结束”，不转写 task.completed。失去 SSE 且无合法等待/终态时，置 Run 为结果未知并对账；能按 runId + 原 seq 恢复才重连。Agent 不支持恢复/幂等时，**不自动重发业务 POST**，显式失败或由获授权人决定新尝试。超时、无心跳、截断 JSON、未知控制版本均有诊断。
- 超过单帧/批次/单 Run 字节、空闲/总时限或并发预算时停止无界缓冲，不静默丢弃中间控制帧。具体限额由压测和网关/Agent 联调确定；不得从业务正文中识别控制伪指令。原始输出、URL/token 和答案不写普通日志。
