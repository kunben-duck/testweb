# 智能工作台任务

本目录是一套目标契约，不是部署说明或数据库实测报告。月结账差 1,200 元从无步骤规划开始，经过双步并行、周复核办理在途款、登记 J17 和主责交接，最后由 Agent 显式完成整单。终点是 **V8/F10，s1 S7、s2 S0**；CHAT 来源建单和 START Run 是独立分支，不加到这笔账上。

**本分支的启用条件**：默认 `financeex.workbench.enabled=false`。先由 DBA 核对并部署[工作台首次安装脚本](../../../src/main/resources/db/incremental-20261128-workbench.sql)，不要把它用于自动升级旧版 15 表。确保机器入口仅网关可达；网关剥离外来租户头并注入可信值。用户入口复用对话实际选用的 `AuthContextProvider` Bean，无须工作台专用身份接口，不信浏览器租户头。固定 `1111` 无法区分真实用户；生产必须选用解析真实登录身份的 Provider。配置租户内 Agent 到 Skill 的映射及跨实例一致的签名密钥，再按接入方灰度开启。CHAT 建单另需接入 [WorkbenchAuthorizationPort.creationApp](../../../src/main/java/com/huawei/it/ex/one/application/integration/identity/WorkbenchAuthorizationPort.java)，仅用于授权为原 Run 签发绑定应用的建单凭据，不是机器入口鉴权。密钥不下发给浏览器；终止和删除需要对精确动作签发短期确认凭据。业务网关和产品侧仍负责实际办理权限。

| 要做的事 | 入口 |
|---|---|
| 看职责、状态机、物理表与 67 项映射 | [详细设计与逐笔账本](workbench-task-redesign.md) · [原始字段说明（原文）](workbench-task-fields.md) · [生命周期](task-lifecycle.md) |
| 产品建单、Agent 汇报变化与原始帧 | [两个机机接口：字段字典、枚举和逐场景请求/回执](domain-agent-machine-api.md) · [产品与 Agent 手册](workbench-agent-integration.md) · [Agent Swagger](../../openapi/workbench-agent-v1.json) |
| 前端查任务、展开步骤、开私聊或请求控制 | [前端手册](workbench-frontend-integration.md) · [前端 Swagger](../../openapi/workbench-frontend-v1.json) · [总 Swagger](../../openapi/workbench-tasks-v1.json) |
| 核对写入与用户可见结果 | [逐笔导读](monthly-close-walkthrough.md) · [物理字段字典](monthly-close-fields.md) · [机器样本](monthly-close-example.json) |
| 对照完整请求、回执和订阅 | [Markdown 数据流](agent-task-dataflow.md) · [离线 HTML](agent-task-dataflow.html) |
| 对照普通聊天 | [前端集成](../../frontend-integration.md) · [Agent 转发](../../agent-runtime-forwarding.md) |

主表 39 列、步骤表 22 列，工作台之外的聊天及产品流水不计入。服务间写入口只有创建和同步。机器身份只取网关注入的单个 `X-Tenant-Id`，值须匹配 `^[A-Za-z0-9_.-]{1,128}$`；非法返回 `400 INVALID_TENANT_HEADER`。不需要 MachineGrant 或调用方的应用、用户、Agent 委托名单。租户隔离先于旧 ACK 查询，跨租户任务与不存在均为 404。业务指派、版本和 CHAT 原 Run 凭据仍须核验。用户动作走真实任务会话的 Runs；产品办理提交给产品，任务变化只认已提交的 Agent 同步。

任务 topic 的 offset 是 feedSeq，步骤 topic 的 offset 是本步骤 outputSeq。后端按当前用户过滤帧和 Parts，前端按数值游标处理卡片增删并匹配本轮 waitEventId。无内容刷新保留原 offset；重建时清除旧入口，读取同一快照的授权过程后再续订。

已部署旧工作台的环境，先由 DBA 在维护窗口执行[步骤执行明细增量 DDL](../../../src/main/resources/db/incremental-20261203-workbench-step-execution-details.sql)，再部署服务。新建环境直接用最新建表脚本。等所有实例支持后，Agent 再启用 executionDetails。

已有工作台的环境先执行[人工确认卡增量 DDL 与回填](../../../src/main/resources/db/incremental-20261207-workbench-human-cards.sql)，再发布服务。滚动升级结束后重跑该脚本，补齐旧实例在切换期间收到的卡片。全部实例支持新协议后再启用 Agent 逐卡回执和前端人工确认卡列表。旧卡可从卡面和等待事件还原；已结束的卡缺少业务回执时显示“办理结果未确认”。

已有环境发布步骤结果链接前，先执行[结果链接增量 DDL](../../../src/main/resources/db/incremental-20261207-workbench-step-result-url.sql) 添加可空列 `fin_ex_wb_task_step_t.result_url`。脚本可重复执行。历史步骤保持空值，无需回填。待所有实例升级后，再启用 Agent 回调中的 `resultUrl`。

## 修改与验证

先改[设计基线](workbench-task-redesign.md)里的请求、回执、事件和前后行镜像；HTTP 类型和参数定义见[契约源](../../openapi/workbench-contract.mjs)。不分别手抄同一报文。主线 00–15、CHAT 分支 16–17、互斥备选请求分开核对。

```sh
node docs/openapi/export-workbench.mjs
node docs/openapi/export-workbench.mjs --check
python3 docs/openapi/validate-workbench.py
mvn -Dtest=WorkbenchDocumentationTest test
```

使用 JDK 21 有两层业务回归：`mvn clean package` 运行默认测试；本机已有 Docker 和 `postgres:16` 镜像时，`mvn -Dworkbench.monthly.postgres=true -Dtest=WorkbenchMonthlyCloseAcceptanceTest test` 可单独重跑月结闭环。后者创建并销毁独立的临时数据库，仅适配 PostgreSQL 与 openGauss 的 DDL/UPSERT 语法差异，不读取部署环境的业务库。真实 openGauss 锁语义、企业身份绑定、Agent 交接及断线续订仍需在目标环境验证。

前两条导出/比对文档、行镜像和各端 Swagger。Python 校验需在独立环境安装 `openapi-spec-validator>=0.7,<0.8`，验证三份规范、命名示例、WS 事件和破坏性操作的反例。Java 单测再从账本重算水位并核对普通原始帧。它们不替代数据库迁移验证、网关授权、双实例竞争、真实 Agent 投递或 WS/SSE 联调。上线条件见[验收清单](workbench-task-redesign.md#acceptance)。
