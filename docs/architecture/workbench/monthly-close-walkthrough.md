# 月结逐笔核对

> 目标契约示例，不是运行记录。示例源：[详细设计与逐笔账本](workbench-task-redesign.md)。

林会计负责十一月月结，周复核参与。网关注入 X-Tenant-Id: demo；产品指定 close-lead 为初始主责，先规划，再并行核差 s1 和备款 s2。周只在本轮等待中办理在途款；财务产品给出 J17，Agent 才回报工作台。交接给 recon-agent 后由 B 收口。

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

## 如何对账

先从建单 ACK 找 taskId。01 的 V1/F1 是不可变回执；即使整单已完成，同租户同应用同键同内容重发也不读最新状态伪造回执。02 的 TASK 输出占 F2、F3；03 四个变化只占 V2/F4。04–06 虽然有 6 个输入帧（含心跳），仅产出 S1 至 S5，不占用任务 feed。

07 的状态批进入 wait-1。未收到匹配卡的成员只见待人工。08 仅开周自己的会话；09 由产品办理，工作台写零行。10 报告恢复后禁用本轮入口。11 换 operationId 从输入帧 1 开始，仍接着同一步输出 S6、S7。

12 交接后指派代数从 1 到 2。14 完成两步并不完成整单；15 显式上报才是 V8/F10、s1 S7、s2 S0。

事务 16、17 是另一份 CHAT 来源任务。绑定真实原会话、投递 START Run 均不改主线的 V8/F10、s1 S7。个人追问、产品回执、退订或停止聊天也不构成任务状态迁移。

[全量数据流](agent-task-dataflow.md) · [字段字典](monthly-close-fields.md) · [逐行机器样本](monthly-close-example.json)
