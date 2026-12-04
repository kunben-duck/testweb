# 月结账差复核的任务生命周期

根任务 `T100` 绑定一个 SuperAgent A。本例选用领域月结 Agent，也可以选择 EX Supervisor。A 对计划、内部步骤和最终结论负责。EX-Workbench 在同一服务内使用 Manager 持久化任务、处理用户动作，Runner 负责与 A 的执行连接。一个根任务最多有一个有效的外层 Run。

任务详情可以展示分组 G1、步骤 `recon`（核差）和 `voucher`（凭证检查）。这些记录是 A 报告给工作台的计划与进展。A 自行决定步骤的顺序、并行、委派及内部故障恢复，工作台按上报内容展示。

## 任务与执行轮次

| 根任务当前状态 | 触发 | 目标状态与条件 |
| --- | --- | --- |
| PENDING 待处理 | 获授权启动 | Manager 登记 QUEUED Run，Runner 领取并开始调用时任务为 RUNNING。建单可以没有步骤或会话。 |
| RUNNING 处理中 | 计划、步骤或输出更新 | Manager 记录计划与状态变化，Runner 将有序输出发布到当前 Run。步骤终态仅更新该步骤。 |
| RUNNING | 选定 SuperAgent 请求人工 | Manager 保存待办、受理范围和恢复点，根任务进入 WAITING_HUMAN，本轮结束。待办可归属某个展示步骤。 |
| WAITING_HUMAN | 有权人员提交有效且未过期的答案 | 在同一事务中关闭待办、保存答案并登记一个恢复 Run。根任务回到 RUNNING，可处于等待领取阶段。待办过期后保留现场，由有权人员按产品策略处置。 |
| RUNNING | SuperAgent 报告暂停、失败、完成或已确认终止 | Manager 按事件和前置条件写 PAUSED、FAILED、COMPLETED 或 TERMINATED。整单完成需要显式结果、无 OPEN 待办，公开计划中的必需步骤完成，可选步骤完成或已说明原因地跳过。 |
| PAUSED / FAILED | 有权主体恢复或显式重试可恢复故障 | 复核权限、技能、上下文和恢复依据，登记新的根 Run，保留 taskId 和首次启动时间。 |
| 活动、等待、暂停或失败 | 已授权终止 | Manager 登记意图，阻止新的执行并封禁过期写入。按控制策略完成本地收口，区分远端已确认和待核实。 |
| COMPLETED / TERMINATED | 重发、查历史、逻辑删除 | 重复终态事实按原回执返回。任务责任人可按约定逻辑删除，原关联私聊维持其本身的访问控制。 |

外层 Run 由 QUEUED 到 RUNNING，之后可为 SUCCEEDED、YIELDED_HUMAN、PAUSED、FAILED、CANCELLED 或 UNKNOWN。YIELDED_HUMAN 意味着执行轮次已结束，连接、执行权和线程可释放。人工续跑用 previousRunId 关联上轮。UNKNOWN 表示断流造成结果未知，应向原 SuperAgent 对账。

暂停和终止由 Manager 登记意图，Runner 按 SuperAgent 支持的控制方式交付，SuperAgent 处理内部执行。活动 SSE 为单向响应。若契约采用检查点后的控制调用，先封存旧轮次写权，再发送带 commandId 的请求。待启动或等待中的任务可按安全边界本地收口。下游不能确认停止时，对用户明确展示“远端停止未确认”。

## 从启动到完成

| 时点 | 谁做什么 | 工作台记录及前端可见结果 |
| --- | --- | --- |
| 1. 建单 | 人工、已授权对话或业务应用创建“11 月月结复核”，选择 SuperAgent A | Manager 创建 T100，状态 PENDING。来源会话可关联，步骤稍后由 A 提供。 |
| 2. 启动 | 用户或服务授权启动。Manager 登记 R_A1 和 CTX_A。Runner 调 A，传入本轮获准的台账与凭证引用 | R_A1 属于 T100，前端可订阅这一轮的进展。 |
| 3. 规划与执行 | A 上报 plan.updated(P1)，计划含 recon 和 voucher，自行安排并行检查。可以在内部调用 B、C | Manager 更新计划树。A 上报两步开始及 voucher 完成后，前端看到凭证结果摘要。 |
| 4. 等人工 | A 上报 human.input_required，针对 recon 询问是否接受 J17 的 320 元差异，并给出 Q1 和恢复点 K_A1 | Manager 原子保存 Q1、K_A1 与等待状态，T100 → WAITING_HUMAN，R_A1 → YIELDED_HUMAN，随后通知有权人员。 |
| 5. 答题与续跑 | 用户通过工作台 HTTP 回答 Q1。Manager 核实授权和轮次、保存答案并登记 R_A2。Runner 向同一 A 发起新请求，带原下游会话、R_A1、K_A1 及答案 | T100 保留原 taskId，R_A2 使用新的 runId 和 messageId。相同的回答请求只触发一次恢复。 |
| 6. 业务推进 | A 从自己的恢复点继续核差，上报 step.updated(recon, COMPLETED)，汇总凭证和核差结果 | 工作台展示两项已完成，T100 此时仍在处理中。 |
| 7. 整单完成 | A 显式返回 task.completed，附摘要和结果引用 RES_A | Manager 校验并提交 T100 → COMPLETED、R_A2 → SUCCEEDED，提交后发布最终状态，供前端查看。 |

| runId | taskId | previousRunId | 触发及出口 |
| --- | --- | --- | --- |
| R_A1 | T100 | 无 | 启动 A，A 报计划和步骤进度，在 Q1 等待点让出执行。 |
| R_A2 | T100 | R_A1 | 用户已答 Q1，同一 A 恢复、汇总并提交结果。 |

月结完整的两个请求、各轮控制帧和一次答题请求见 [monthly-close.json](monthly-close.json)。字段和线格式见 [SuperAgent 协议](agent-sse.md)。

## 并发与异常

- SuperAgent 内部步骤并行时，由它确定对外事件的先后，同一根 Run 按 seq 应用。进入 WAITING_HUMAN 时结束当前 SSE。如有内部进展，须由 SuperAgent 在合法恢复轮次中报告，页面显示最近一次确认的状态。
- 回答与终止或撤权并发时，Manager 在事务中复核权限与待办状态。终止已提交则拒绝回答。回答先提交则终止可撤销尚未执行的恢复 Run。外部已执行的业务动作由 SuperAgent 核实。
- 计划修订使用版本和稳定步骤键。对已开始或已留结果的步骤保留历史。迟到 Run 或过期版本的帧不能覆盖当前事实。
- 用户关闭工作台页面只释放订阅。暂停或终止须经过显式工作台控制。网络中断也不能代替整单完成信号。应优先用原 Run 向 SuperAgent 核实，避免重复执行财务操作。
