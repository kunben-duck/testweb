# 工作台任务生命周期

> 目标契约示例，不是运行记录。示例源：[详细设计与逐笔账本](workbench-task-redesign.md)。

## 1. 谁负责什么

以财务产品的月结账差 1,200 元为例：主责 A 建单时已给出计划起止时间，但还没有规划步骤；先输出规划说明，再建“复核”组，把核差、备款两步并行启动。周复核展开核差的执行过程，在业务卡片中登记在途款。Agent 同步处理回执、恢复步骤，另一次操作给出凭证号。A 交接给 B，B 接手备款、提交步骤摘要，最后显式上报全单完成。整个过程无须保持聊天会话或在线连接。

| 边界 | 负责 | 不负责 |
|---|---|---|
| 领域 | WorkbenchTask 裁决归属、主责指派、状态和完成条件；WorkbenchPlan 管分组/移组/移除；WorkbenchStep 管步骤状态、执行授权和摘要；WorkbenchTaskOperation 管单次操作的输出（含卡片）、输入顺序和结束 | 不认识 Controller、Jackson 节点、Mapper、网络连接或 Spring 事务 |
| 应用 | 建单、应用变化批、追加输出、读取一致快照、绑定个人会话、授权用户控制；在短事务里调用领域对象和仓储端口，提交后唤醒订阅者 | 不自行规划、不从聊天正文推断任务变化、不用一个巨型服务转发 Mapper |
| 适配器 | HTTP 提供身份和 DTO；存储实现锁、唯一性、条件写；领域聊天帧沿用 Runs 的展示归一化/Parts 规则；WS/SSE 使用同一已提交事件读取器 | 不把 Run、临时内存或 Redis 提示当任务真相；无任务专用 Agent 命令 URL |

**应用、Agent、用户和技能不是同一种身份。** appId 标识租户内的所属应用；agentId 标识上报的业务 Agent，不是调用服务身份；owner/participants 是用户；skillId 是聊天投递目标。一个应用可以有多个建单方或 Agent。工作台记录任务归属和上报的业务主体，不记录转发前的物理调用服务；如需追查该服务，查企业转发审计日志。任务对话时解析当前主责并在出站前复核指派，缺映射明确失败，不猜技能；非 CHAT 建单不要求 Skill 映射，后续同步按任务和步骤的业务指派校验。月结案例的映射为 close-lead → skill-close-001、recon-agent → skill-recon-017。

### 1.1 状态裁决（目标设计）

表格给出**允许的目标**，未列出的迁移返回 409；同状态更新其他字段不是一次状态迁移。仅真实提交的迁移采样时间。所有步骤收口不自动改变整单；一个步骤待人工不自动暂停其他步骤。状态变化是 Agent 报告的事实，不是用户按钮的乐观写入。

| 整单原状态 | 可进入 | 条件（只允许当前责任 Agent 上报） |
|---|---|---|
| 建单 | PENDING | 初始指派为 1，无步骤也可建单；创建渠道不等于 START |
| PENDING | RUNNING、TERMINATED | 首次运行记录 started_at；允许未启动即终止 |
| RUNNING | WAITING_HUMAN、PAUSED、FAILED、COMPLETED、TERMINATED | WAIT 表示任务层需人，不要求所有并行步骤都等待；完成检查见下 |
| WAITING_HUMAN、PAUSED | RUNNING、FAILED、TERMINATED | 提交答案或点击恢复均不自动迁移；从等待/暂停恢复不重置开始时间 |
| FAILED | RUNNING、TERMINATED | 业务方明确重试才能恢复；再执行新建 operationId |
| COMPLETED、TERMINATED | 无 | 不接收新输出、规划、指派；只允许获准的逻辑删除和幂等回执 |

| 步骤原状态 | 可进入 | 条件 |
|---|---|---|
| 新增 | PENDING、RUNNING | 主责建计划，同批可指派并启动多个步骤 |
| PENDING | RUNNING、SKIPPED、TERMINATED | 跳过需显式报告；终止可由整单强制终止触发 |
| RUNNING | WAITING_HUMAN、PAUSED、FAILED、COMPLETED、TERMINATED | 主责或本次指派的该步执行 Agent；完成须无未结束操作，带独立摘要 |
| WAITING_HUMAN、PAUSED | RUNNING、FAILED、TERMINATED | 先由业务处理再同步；不因前端关闭页签而迁移 |
| FAILED | RUNNING、SKIPPED、TERMINATED | 显式重试、放弃或终止，不覆盖已有操作 |
| COMPLETED、SKIPPED、TERMINATED | 无 | 不能通过重发 upsert 复活；需要新步骤时用新 ID |

整单 COMPLETED：在同一事务的最终计划上检查所有未移除步骤均 COMPLETED/SKIPPED，且任务和步骤均无开放操作；不满足返回 409 和阻塞 ID。零步骤时仍检查任务级操作。单步上报 FAILED 或 TERMINATED 只封存该步的开放操作，不自动结束整单。整单进入 FAILED 或 TERMINATED 则封存任务级及所有步骤的开放操作为 INTERRUPTED；TERMINATED 还冻结剩余非终态步骤。保留已写内容，不补造 message.completed，不向已封存操作追加；失败重试须用新 operationId。FAILED 表示异常可恢复，不等同于终止。移除非终态步骤仅允许未执行且无历史的 PENDING，已结束步骤可以移出计划但保留历史和归属；移除分组前须在同批移走或移除有效子步骤。交接前收口或显式中断旧操作，不把旧授权带到新主责。暂停/待人工时允许已经开始的操作收尾，不新开执行操作，恢复后继续。

## 同一笔账里的三种结束

06 的 message.completed 只结束 op-check，s1 仍 RUNNING。12 的 step.updated 才结束 s1。14 已有两个 COMPLETED 步骤，整单仍 RUNNING；15 的 task.updated 才结束整单。终止必须经过责任人确认的 Run，Agent 回报后封存开放操作，不能伪造正常尾帧。

| 事务 | 发生了什么 | 已提交任务水位 | s1 水位 | 写行数 |
|---|---|---|---:|---:|
| [00](workbench-task-redesign.md#tx00) | 产品接入：登记语义字典 | 尚无任务 | 0 | 1 |
| [01](workbench-task-redesign.md#tx01) | A 建单：已给计划起止时间，尚无步骤或会话 | V1 / F1 | 0 | 5 |
| [02](workbench-task-redesign.md#tx02) | 无步骤：A 先说明规划，不隐式启动整单 | V1 / F3 | 0 | 4 |
| [03](workbench-task-redesign.md#tx03) | A 建立一个分组、同时启动核差与备款 | V2 / F4 | 0 | 6 |
| [04](workbench-task-redesign.md#tx04) | 核差首批：心跳加可展示过程，仅推一个步骤事件 | V2 / F4 | 1 | 4 |
| [05](workbench-task-redesign.md#tx05) | 核差续批：正文、SaaS 与人工卡同属 s1 输出 | V2 / F4 | 4 | 5 |
| [06](workbench-task-redesign.md#tx06) | 核差尾批：操作完成，步骤仍 RUNNING | V2 / F4 | 5 | 4 |
| [07](workbench-task-redesign.md#tx07) | A 要求周复核处理：只改变 s1；s2 和整单继续运行 | V3 / F5 | 5 | 4 |
| [08](workbench-task-redesign.md#tx08) | 周复核打开自己的讨论会话 | V3 / F5 | 5 | 2 |
| [09](workbench-task-redesign.md#tx09) | 周复核在产品卡片提交，业务系统核实在途款 | V3 / F5 | 5 | 0 |
| [10](workbench-task-redesign.md#tx10) | A 同步恢复 RUNNING，本轮人工入口随之失效 | V4 / F6 | 5 | 4 |
| [11](workbench-task-redesign.md#tx11) | s1 第二次操作：同一步、新 operationId；步骤输出序号不归零 | V4 / F6 | 7 | 4 |
| [12](workbench-task-redesign.md#tx12) | A 显式结束 s1，交接整单给 B | V5 / F7 | 7 | 4 |
| [13](workbench-task-redesign.md#tx13) | B 显式接手 s2，更新执行方而非回写历史操作 | V6 / F8 | 7 | 4 |
| [14](workbench-task-redesign.md#tx14) | B 报告 s2 完成；全部步骤已完成但整单仍 RUNNING | V7 / F9 | 7 | 4 |
| [15](workbench-task-redesign.md#tx15) | B 单独上报整单完成 | V8 / F10 | 7 | 3 |

事务 16、17 是另一份 CHAT 来源任务。绑定真实原会话、投递 START Run 均不改主线的 V8/F10、s1 S7。个人追问、产品回执、退订或停止聊天也不构成任务状态迁移。

[逐行账本](workbench-task-redesign.md#ledger) · [失败恢复](workbench-task-redesign.md#acceptance)
