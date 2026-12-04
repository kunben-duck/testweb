# EX-Workbench 与 SuperAgent 的执行协议（拟议 v1）

每个根任务选定一个 SuperAgent，可以是 EX Supervisor，也可以是具备本协议能力的领域 Agent。EX-Workbench 的 Manager 和 Runner 同服务部署。Manager 管理任务记录、授权、人工待办及整单状态。Runner 把启动、续跑和已登记的控制请求送给选定的 SuperAgent，接收它的事件。SuperAgent 制定计划、推进步骤、决定是否调用其他 Agent 或工具，并汇总结果。工作台只消费它对外报告的进展。

## 一轮调用

对领域 SuperAgent，Runner 向登记的受信端点发送 HTTP POST，使用 `Content-Type: application/json` 和 `Accept: text/event-stream`。EX Supervisor 可通过内部适配器实现相同的请求与事件语义。HTTP 2xx 表示已取得响应流。一个外层 Run 对应一次执行轮次，SuperAgent 内部的并行调用由它自行标识和恢复。

| 字段 | 契约 |
| --- | --- |
| skillId / sessionId | Runner 按租户和根任务绑定的 SuperAgent 解析目标。sessionId 标识该任务与所选 SuperAgent 的下游会话，人工续跑沿用同一会话。 |
| runId / messageId / query | 本轮稳定的 Run ID、消息 ID 和非空指令。对账或协议支持的重传使用原 ID，人工恢复使用新的 runId、messageId。 |
| workbench.taskId | 根任务 ID。所有请求和响应信封均绑定该根任务，步骤用 data.stepKey 等字段标识。 |
| workbench.contextRef / inputRefs | 本轮获准的目标、环境、可见历史和文件引用，按当前身份取用。请求使用获准的委托凭据，凭据与前端 WS 票据不进入任务记录。 |
| workbench.previousRunId / resumeRef | 续跑关联该任务的上一轮，并携 SuperAgent 在已提交等待事件中给出的恢复点。恢复点绑定 SuperAgent、会话、任务和来源 Run。 |
| workbench.interaction | 人工恢复携原待办 id 与结构化 answer。Manager 按已保存的待办关联步骤和受理轮次，Runner 将回答送回同一 SuperAgent。 |

下面是人工确认后的第二轮请求，完整序列见 [monthly-close.json](monthly-close.json)。

```json
{"skillId":"skill-close-001","sessionId":"s-close-100","runId":"R_A2","messageId":"M_A2","query":"根据复核人的确认继续月结复核并汇总结果。","workbench":{"taskId":"T100","contextRef":"CTX_A","inputRefs":["ledger11","vouchers11"],"previousRunId":"R_A1","resumeRef":"K_A1","interaction":{"id":"Q1","answer":{"decision":"ACCEPT"}}}}
```

## SSE 信封与事件

每个 SSE 消息以空行结束，每条 `data:` 携一个完整 UTF-8 JSON 对象。按 SSE 消息边界解码，允许 HTTP chunk 拆开或合并消息。注释心跳（如 `: keepalive`）不占序号。

```text
data: {"eventId":"R_A1-5","runId":"R_A1","taskId":"T100","seq":5,"type":"human.input_required","data":{"interactionId":"Q1","stepKey":"recon","question":"是否接受 J17 的 320 元差异？","options":[{"value":"ACCEPT","label":"接受"},{"value":"REJECT","label":"退回"}],"resumeRef":"K_A1"}}

```

非心跳帧包含 eventId、runId、taskId、seq、type 和对象 data。seq 在每个 Run 内从 1 连续递增，同一 Run 内 eventId 唯一。Runner 绑定请求与响应，Manager 根据已登记的根任务、绑定的 SuperAgent、当前有效 Run 和租约 fence复核写入。相同标识与内容可重放，同键异内容计协议冲突。发现跳号时先补齐缺口，再应用后续事件。独立 Run 的前端输出也各有自己的游标。

| type | data | 工作台收到后的处理 |
| --- | --- | --- |
| `plan.updated` | 新 planRef、完整的 groups 和 steps。修订附 previousPlanRef。每个分组有 groupKey、name，可带 parentStepKey、sortOrder。每个步骤有稳定的 stepKey、title，可带 groupKey、parentStepKey、sortOrder、optional、description、planStartAt、planEndAt。 | Manager 验证计划版本、归属和引用后更新展示树。SuperAgent 自行决定并发、依赖、执行者和下一步。 |
| `step.updated` | planRef、stepKey、status。可带 statusNote、summary、受控 resultRef 和用于展示的执行方 executors；SKIPPED 须提供 skipReason。 | Manager 更新已登记步骤的进展和结果引用并发布给授权用户。所有步骤完成后仍等待 SuperAgent 的整单结果。 |
| `output.frame` | frame，可带 stepKey 供界面归类。 | Runner 写入当前 Run 的展示流。一个源帧可以产生多条正文、可公开的过程摘要、工具或卡片事件。按受众过滤，归档后供回放。 |
| `human.input_required` | interactionId、question、resumeRef。提供 options 或已登记 formRef。步骤问题可附 stepKey，也可附受理范围和截止时间。 | Manager 原子保存待办、恢复点和等待状态，根任务为 WAITING_HUMAN，本轮让出。提交后发布待办引用。用户通过工作台 HTTP 答题。 |
| `task.metadata.updated` | baseVersion、set 对象和/或 unset 字段列表，至少一项非空。 | Manager 按根任务版本和字段白名单原子更新，规则见下文。 |
| `task.paused` / `task.terminated` | 已登记的 commandId、原因。暂停还需可恢复的 resumeRef。 | Manager 校验操作、权限和当前 Run 后记录暂停/终止。SuperAgent 负责将已受理的控制传到内部步骤。 |
| `task.failed` | code、summary、retryable，可附受控诊断引用。 | Manager 记录根任务失败与诊断。retryable 表示可由有权主体决定重试。单步异常由 SuperAgent 处置或通过 step.updated 报告。 |
| `task.completed` | summary、resultRef（可引用已持久化的摘要）。 | SuperAgent 显式提交整单结果，Manager 复核当前 Run、公开计划中必需步骤的终态及未结待办，成功后提交完成状态。无公开计划时按当前 Run、待办和结果校验。 |

### 月结计划与步骤进展

以下是同一 Run 中的两条独立 JSON 消息。A 在内部安排核差和凭证检查，可以自行执行也可以委派 B、C。Manager 只需识别 A 上报的稳定步骤键。技术上每个步骤属于一个根任务，步骤的更新不会触发新的工作台 Run。

```jsonl
{"eventId":"R_A1-1","runId":"R_A1","taskId":"T100","seq":1,"type":"plan.updated","data":{"planRef":"P1","groups":[{"groupKey":"G1","name":"月结复核"}],"steps":[{"stepKey":"recon","groupKey":"G1","title":"核对 J17 账差"},{"stepKey":"voucher","groupKey":"G1","title":"检查凭证完整性"}]}}
{"eventId":"R_A1-2","runId":"R_A1","taskId":"T100","seq":2,"type":"step.updated","data":{"planRef":"P1","stepKey":"recon","status":"RUNNING"}}
```

planRef 在该任务内标识计划版本。stepKey 在同一根任务内稳定且唯一，后续版本沿用同一键标识同一业务步骤。父步骤和分组引用须存在且无环。修订可重排、更名、增补或撤回未执行项。进行中、有结果或有未结待办的步骤保留历史，禁止通过修订删除必需项来绕开完结校验。可选项可显式报告 SKIPPED 并说明原因。SuperAgent 报告合法的当前步骤状态时可直接给完成与结果，以支持粗粒度上报。

### 展示与元数据

普通聊天正文、工具卡或 SSE 结束标记都按展示协议处理。受控卡片使用稳定 cardId、可见范围与服务端鉴权后的入口引用。问题的选项和回答只向允许办理的人展示。协议控制取自已协商的结构化事件。原始输出、私聊内容、凭据和人工答案不写普通日志。

元数据沿用根任务的乐观锁。可修改标题、描述、标签、进展说明、计划起止、执行人展示、推荐技能、Agent 执行状态和已登记扩展字段。集合整体替换，扩展字段按键增量更新，unset 仅适用于可清除字段。set 与 unset 冲突则整帧拒绝。根任务固定绑定所选 SuperAgent。归属、授权、业务状态和结果分别由专门的操作或事件处理。version 标识节点版本，treeSeq 标识树事件位置。SSE 单向传输，Manager 拒绝版本冲突时记录原因。后续对账或新 Run 读取最新版本和已提交计划。

## 等待、断流与恢复

- 等待事件结束当前执行轮次。持久化 Q1 与 K_A1 后才通知，Manager 接受有效答案时在同一事务中保存答案并登记一次恢复 Run。SuperAgent 恢复自己的执行状态，决定后续内部步骤。等待期间的内部工作由它自行协调，后续可见变化仍经它的有效执行轮次上报。
- 根任务绑定的 SuperAgent 在启动、答题续跑和故障核实中保持一致。Manager 复核当前绑定与授权，Runner 按该绑定解析实际调用目标。步骤事件只能更新当前任务的展示记录。
- 连接结束时已有明确等待、暂停或终态事件，按已提交事件结束本轮。否则将 Run 记为 UNKNOWN，优先向原 SuperAgent 按 runId 和已收序号恢复或核实。下游缺少幂等/恢复能力时，保留现场，由有权主体决定后续处置。
- 单帧、批次、单轮字节数、时限与并发设上界。超限和不可恢复的序号缺口以可诊断错误结束流，避免静默丢失控制事件。阈值需与接入方联调、压测后确定。
