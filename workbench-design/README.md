# EX 智能工作台设计：一个工作台服务对接一个任务主责 SuperAgent

每个根任务在建单时选定一个 SuperAgent，由它制定计划、决定下一步、协调需要的领域能力，并上报整单结果。EX-Workbench 作为 ChatService 内的一项服务能力部署，包含 **Workbench Manager** 和 **Workbench Runner** 两个组件。工作台保存用户可查询、可追溯的任务记录，并把每次启动或续跑交给该任务选定的 SuperAgent。本文为待评审的目标设计。

| 评审问题 | 阅读材料 |
| --- | --- |
| 服务边界、组件职责和一次完整调用是什么？ | [架构、月结流程与交互时序 PPT](ex-workbench-architecture.pptx) |
| 从建单到人工确认和整单完成，谁负责推进？ | [生命周期与月结示例](lifecycle.md) |
| SuperAgent 如何回传计划、步骤、待办和结果？ | [Runner 与 SuperAgent 的协议](agent-sse.md)、[月结两轮调用报文](monthly-close.json) |
| 前端、第三方和定时系统如何使用工作台？ | [HTTP、工作台专用 WebSocket 与恢复](interfaces.md) |
| 如何落库、去重、归档和恢复？ | [openGauss 逻辑表设计](storage.md) |
| 业务字段和执行角色怎样对应？ | [原始需求字段](workbench-task-fields.md)、[本期字段映射](field-mapping.md) |

## 部署与职责

EX-Workbench 随 ChatService 部署。每个服务实例都包含 Manager 和 Runner，共用一次发布和扩容。Manager 与 Runner 通过进程内接口交互。多实例用持久化的 Run 记录及租约认领工作，允许实例重启后由其他实例接手。

```mermaid
flowchart TB
    UI["工作台前端"]
    subgraph WB["EX-Workbench（ChatService 内，同一部署单元）"]
        M["Workbench Manager"]
        R["Workbench Runner"]
        M -->|"登记根任务 Run、唤醒"| R
        R -->|"提交计划、进度、待办和结果"| M
    end
    A["根任务选定的 SuperAgent（EX Supervisor 或领域 Agent）"]
    D["按需调用的领域 Agent 或工具"]
    UI <-->|"任务操作、查询和实时订阅"| M
    R <-->|"启动或续跑、接收事件"| A
    A -->|"规划步骤、选择及调用协作方"| D
```

| 角色 | 职责 | 月结账差复核示例 |
| --- | --- | --- |
| Workbench Manager（任务管理组件） | 处理建单、绑定 SuperAgent、鉴权、上下文授权、根任务启动与人工续跑。校验并保存 SuperAgent 上报的计划和步骤，管理待办、最终状态、历史查询及实时订阅。 | 为月结任务分配 T100，记录 recon、voucher 两个步骤；复核人回答 Q1 后只登记一次恢复执行。 |
| Workbench Runner（执行接入组件） | 认领根任务的一轮 Run，按根任务绑定选择适配方式，组装授权材料，调用 SuperAgent，解析并分发输出和控制事件。检测到断流时使用该 SuperAgent 的恢复或核实能力。 | 首次用 R_A1 交给月结 SuperAgent；人工回答后，用 R_A2 把答案和 R_A1 的恢复点交回原 SuperAgent。 |
| SuperAgent（整单业务主责） | 可选 EX 自有 Supervisor，或选择具备同等规划与推进能力的领域 Agent。两种身份均遵守同一工作台事件契约。它可以自己完成任务，也可以自行选择协作 Agent、安排先后或并行、汇总结果。 | 自行决定核差与凭证检查如何进行，按步骤报告进展；取得人工答案后完成核差、汇总并报告整单完成。 |
| EX-Web / EX-Mobile | 通过 HTTP 建单、查询和回答待办；通过工作台专用 WebSocket 查看已授权的任务变化和执行输出。 | 用户可查看同一任务下的两个步骤，只在具有办理权时看到 Q1 的问题与选项。 |

**工作台对接的对象由根任务决定。** 建单字段 `responsibleAgent` 保存所选 SuperAgent。Supervisor 适配器或领域 chat-SSE 适配器由 Runner 按该绑定选择。某个领域 Agent 既可以在一张单上被选为 SuperAgent，也可以在另一张单上受其 SuperAgent 内部委派。只有前者是该单的工作台对端。协作 Agent 的身份和结果可随步骤上报，用于展示；工作台只为根任务对选定 SuperAgent 的调用分配 Run。

## 一张单如何推进

1. **建单和启动。** 人工、已授权对话、SaaS、领域 Agent 或定时服务均经同一入口建单。Manager 登记根任务和 SuperAgent。获得启动授权后，Manager 在事务中登记一轮 Run 及待执行工作，提交后唤醒 Runner。Runner 按容量领取，用上下文快照访问本轮获准的材料。
2. **计划和步骤。** SuperAgent 通过 `plan.updated` 报告计划，通过 `step.updated` 报告进展。Manager 按根任务和稳定的 `stepKey` 更新展示节点。即使上报了多个并行步骤，工作台仍只有这一轮对 SuperAgent 的调用。是否委派、何时启动下一步以及如何汇合，由 SuperAgent 决定。
3. **人工介入。** SuperAgent 用 `human.input_required` 提交待办和恢复点，可用 `stepKey` 标记问题所属步骤。Manager 保存待办并将根任务置为待人工，本轮连接结束。用户回答后，Manager 校验权限和等待轮次，在同一事务里保存答案、登记一次新的根任务 Run；Runner 把原问题、答案和恢复点交给同一个 SuperAgent。
4. **整单完成。** SuperAgent 汇总结果并显式发送 `task.completed`。Manager 校验当前 Run、未结待办及已上报计划的完成条件，持久化整单结果并通知前端。步骤全部变绿只更新展示进度；断流则进入执行结果核实流程。

## 上下文、实时输出与恢复

- **对话与工作台。** 普通对话可以建单或关联已有任务。来源凭据绑定原用户、会话、应用和 Agent。关联的私聊保留原有访问权限；工作台使用独立的 `/v1/workbench/ws`、订阅和游标。用户关闭页面只释放前端订阅。
- **上下文与文件。** Manager 按任务权限和文件权限选取目标、业务字段、共享的会话片段、环境和输入引用。Runner 只向选定 SuperAgent 传递这些材料，续跑时复核授权。附件、大型结果存 S3 或 EDM，openGauss 保存受控引用。无人值守执行须有相应的委托或机机授权。
- **业务状态。** Manager 在一个 openGauss 事务中保存业务状态、树事件和 Outbox。提交后将变化发布到 Redis 状态流，前端按 `afterTreeSeq` 续读。步骤进展、人工待办和整单状态都走这条路径。
- **执行输出。** Runner 把 SuperAgent 返回的可展示正文、过程摘要和卡片写入按 `runId` 区分的 Redis 输出流；Manager 向获授权的连接分发，按批归档到 openGauss 并推进连续水位。前端按 `afterOutputSeq` 恢复对应 Run。多实例订阅能接续历史和热数据。
- **异常恢复。** 多实例的领取代次隔离过期写入。若下游可能已执行业务但连接中断，先向本任务的 SuperAgent 核实或按其协议恢复；只有确认可安全重放才复用执行请求。热流或持久化历史存在无法补齐的缺口时，前端显示缺口及可信水位。

## 验收场景

| 场景 | 可观察结果 |
| --- | --- |
| 分别选择 EX Supervisor 和领域 Agent 担任 SuperAgent | 每张单只调用所选对端；两种实现能以相同事件表达计划、进度、待办和结果。 |
| SuperAgent 上报核差、凭证两个步骤，内部自行委派或并行 | 工作台可展示两个稳定节点；对外调用记录只有根任务 R_A1。重复计划、步骤帧不会新增节点或触发执行。 |
| Q1 被多次提交 | 有效答案只触发 R_A2，沿用 T100 和原 SuperAgent。工作台接口能追溯两轮执行及同一待办。 |
| 最后一个步骤已完成、仅正文结束或下游意外断流 | 只有收到并接受当前根 Run 的显式完成事件才对外展示整单完成。 |
| 客户端切至另一实例，数据库归档到 40、热流已到 80 | 客户端按游标接续 41–80，再接 81；业务状态与展示输出各按自己的游标恢复。 |
| 运行实例重启或访问权限变更 | 新实例可接手可安全恢复的工作，迟到的旧实例写入被拒；查询、订阅和续跑均按有效权限访问。 |
