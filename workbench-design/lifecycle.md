# 月结账差复核：从待启动到整单完成

业务任务回答“哪一份工作”；Run 回答“这次由谁执行，从哪里继续”。等待子任务是**调度原因**，根仍对用户显示处理中。一个层级只有一个主责 Agent 和最多一个当前 Run；不同子项可以同时执行。分组 G1 只组织展示，没有 Run、执行权限或独立状态机。

## 两套状态

| 任务当前状态 | 接受的动作/事实 | 目标状态与条件 |
| --- | --- | --- |
| PENDING 待处理 | 授权启动/父启动请求 | 准入登记 QUEUED；Runner 领取并开始尝试时为 RUNNING。可选且未运行的子项可经授权跳过为 SKIPPED；根不支持跳过。 |
| RUNNING 处理中 | 元数据、计划、子项派发 | 通常仍是 RUNNING。派发后允许释放父 SSE 等子项，不把并行兄弟也置为等待。 |
| RUNNING | 合法人工帧、暂停确认、明确错误或完成 | 转 WAITING_HUMAN / PAUSED / FAILED / COMPLETED。完成需当前有效 Run、必需子项都成功、没有 OPEN 待办；可选项已完成或经授权跳过；失败/终止的依赖不能伪作成功。 |
| WAITING_HUMAN | 有权、有效、未过期答案 | 事务内将待办置 ANSWERED 并登记一次新 Run；任务回到 RUNNING（可能尚在排队）。过期不替用户选择答案；可按产品策略失败或重新发起人工处理。 |
| PAUSED | 责任人恢复 | 重新验证上下文、技能与恢复点，登记新 Run；保留 taskId 和首次启动时间。 |
| FAILED | 获授权的显式重试/终止 | 仅允许可恢复的错误；新 Run 引用失败 Run。若子项失败，父不自动完成，展示阻塞原因，由主责重规划或人工处置。 |
| 活动/等待/暂停/失败 | 终止 | 责任人明确确认；Server 冻结派发，撤销相应待办/租约，按已受理的控制策略收口为 TERMINATED。用户端区分“请求中”“工作台已终止”“下游已确认停止”。 |
| COMPLETED / TERMINATED / SKIPPED | 重发、查历史、逻辑删除 | 不再启动。重复终态事实按幂等回执返回。仅根的责任人可逻辑删除已完成/已终止树；关联私聊不随之转移归属。 |

Run 状态：QUEUED → RUNNING → SUCCEEDED / YIELDED_CHILDREN / YIELDED_HUMAN / PAUSED / FAILED / CANCELLED / UNKNOWN。YIELDED 表示**这轮已经结束**，不占 SSE、线程或租约。UNKNOWN 用于可能已执行但回执丢失；同一 runId 只能走下游支持的恢复/对账，不能作为新尝试绕过准入。新一轮靠 previousRunId 追溯；不同业务节点绝不共用一个活动 Run。

**暂停/终止的实现约束**：SSE 只有下行，不能假定在原 SSE 里给 Agent 回一条停止指令。Server 先持久化控制意图并阻止新派发；待启动/等待态可在本地安全边界直接收口。活动 Run 可等到已协商的检查点，结束原连接后经同一 chat 入口发送带 commandId 的控制轮次（原 Run 写权先封禁），由 Agent 回报确认。下游不支持远端中止时，暂停只在安全边界生效；终止可本地封禁并标明“远端停止未确认”。禁止两个可写 Run 同时操作同一层。根级暂停/终止冻结其子树派发；暂停要等活动分支各自到达安全点，不能在 C 仍执行时谎报整树已暂停；终止拒绝所有晚到成功。

## 逐跳对账（字段、帧及请求体见同目录协议）

| 时点 | 交互 | 持久化、状态与前端可见结果 |
| --- | --- | --- |
| 1 建单 | 第三方财务产品用 req-close-11 建“11 月月结复核”，owner 为复核负责人、主责 A。亦可由 EX 对话/人工/定时发起 | openGauss 创建 T100，无父、无步骤、无 Run。响应 taskId。用户离线仍然存在；重复建单返回原任务。 |
| 2 启动 | 获授权的启动请求；Server 选取 CTX_A、ledger11、vouchers11。Runner 认领 R_A1 并调用 A 的 skill-close-001 | R_A1.task_id=T100；只把本轮可用的文件/环境交给 A。前端收到启动后的状态更新，通过 Run 专题看执行过程。 |
| 3 主任务规划 | A 在 R_A1 返回 plan.proposed(P1)：G1；recon 给 B、voucher 给 C。随后 children.start_requested(P1,PARALLEL,K_A1) | 前一事务生成两个子 taskId，T101/T102.parent=T100；后一事务固化 join 并登记 R_B1、R_C1。两次事实分别可去重，计划不自动开跑。A 本轮 YIELDED_CHILDREN。 |
| 4 并行派发 | Runner 经两条独立 chat-SSE 调 B（CTX_B、ledger11/J17）与 C（CTX_C、vouchers11） | 两个 Run 可落在不同 Runner 实例。B/C 都只写各自 taskId；前端按各 runId 的 outputSeq 展示，不做跨 Run 的“全局文本顺序”。 |
| 5 等人工 | B 问“是否接受 J17 的 320 元差异？”，帧含 Q1 和 K_B1 | 同事务存待办、T101→WAITING_HUMAN、R_B1→YIELDED_HUMAN。提交后推状态/待办引用；只有受权人能取问题或办理。 |
| 6 另一支先完成 | C 在 R_C1 返回 task.completed(RES_C) | T102→COMPLETED，满足 join 的 C 项；T100 仍 RUNNING，T101 仍等人。 |
| 7 用户回答 | Web 或 Mobile 用 HTTPS 对 Q1 提交 ACCEPT；不是往旧 SSE 写入答案 | 校验身份、轮次和待办，原子存答案并登记 R_B2。双击、换设备、重复调度都不能产生第二次恢复。 |
| 8 子任务续跑 | Runner 取同一 B 的下游 session、CTX_B、R_B1、K_B1 与答案，打开 **新的** SSE | R_B2.task_id 仍是 T101。B 显式返回 task.completed(RES_B) 后 T101 才完成；不是用户一点同意即完成。 |
| 9 父任务续跑 | 最后一项依赖满足；Server 按 join:R_A1 只派发一条 R_A2。Runner 调 A，带 K_A1、RES_B、RES_C | R_A2.task_id=T100。A 只收到许可的两个摘要引用，而不是 B 的私有人工表单或 C 的内部过程。 |
| 10 整单结束 | A 返回 task.completed(RES_A) | Server 在事务中再校验无未结依赖/待办、保存整单结论与完成时间，提交后发布 T100.COMPLETED。无显式完成帧则仍未完成。 |

最终关联：

| runId | taskId | previousRunId | 触发、出口 |
| --- | --- | --- | --- |
| R_A1 | T100 | 无 | 主任务启动，派发后让出 |
| R_B1 | T101 | 无 | 父计划派发，Q1 挂起 |
| R_C1 | T102 | 无 | 父计划派发，RES_C |
| R_B2 | T101 | R_B1 | Q1 已答，RES_B |
| R_A2 | T100 | R_A1 | 两个子结果就绪，RES_A |

### 竞争与失败的裁决

- 同一父计划下并行完成 B、C：锁定依赖和父节点后检查整批，用唯一恢复键区分“最后满足条件”和“重复通知”。父任务也可继续递归拆分，按相同边界执行，不准越层写入。
- 人工回答与终止/撤权并发：锁内复核当前授权及待办状态。终止先提交则回答失败；答案先提交则终止撤销尚未执行的新 Run。不撤回已在外部系统发生的业务副作用。
- 计划修改与子任务启动相撞：校验 planRef、节点状态、成员归属及写入代次，失败整体不派发。换 Agent 后旧 Run 的元数据、完成或输出不能覆盖新指派。
- 聊天 Stop/关页面只影响当轮对话或订阅；暂停/终止整树必须显式走任务控制。用户自然语言表达动作也须经过同一权限、确认和幂等入口。
