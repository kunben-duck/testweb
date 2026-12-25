# 智能工作台任务

本目录包含工作台接口契约、部署说明和月结示例。月结账差 1,200 元从无步骤规划开始，经过双步并行、周复核办理在途款、登记 J17 和主责交接，最后由 Agent 显式完成整单。终点是 **V8/F10，s1 S7、s2 S0**；CHAT 来源建单和 START Run 是独立分支，不加到这笔账上。

**本分支的启用条件**：默认 `financeex.workbench.enabled=false`。启用前先由 DBA 按下文完成数据库安装或升级。用户入口复用对话实际选用的 `AuthContextProvider` Bean，无须工作台专用身份接口，不信浏览器租户头。固定 `1111` 无法区分真实用户；生产必须选用解析真实登录身份的 Provider。登记企业 SDK 使用的租户下的 Agent 到 Skill 映射，设置跨实例一致的签名密钥，再按接入方灰度开启。使用短期建单凭据的旧 CHAT 调用依赖 [WorkbenchAuthorizationPort.creationApp](../../../src/main/java/com/huawei/it/ex/one/application/integration/identity/WorkbenchAuthorizationPort.java)。按平台会话 ID 建单可直接使用来源会话。密钥不下发给浏览器；终止和删除需要对精确动作签发短期确认凭据。办理卡片时由业务产品核验实际权限。

工作台联调部署可将 `financeex.workbench.relaxed-workflow-validation`（环境变量 `FINANCEEX_WORKBENCH_RELAXED_WORKFLOW_VALIDATION`）设为 `true` 并重启所有实例。默认 `false`。开关覆盖整套部署：普通进度可跳级上报；两种人工卡上报方式都容忍缺失或无效的接收人，无有效接收人时无人可见。人工卡 `data` 和办理回执 `resultData` 在两种模式下都支持自定义业务 JSON 对象及多行 Markdown。发卡授权和指派仍生效。具体适用范围见[领域 Agent 工作台对接指南第 3 节](领域Agent工作台对接指南.md)。

| 要做的事 | 入口 |
|---|---|
| 联调日历 POC | [部署前置](#日历部署前置) · [独立 OpenAPI：1 个机机操作、3 个前端操作](../../openapi/workbench-calendar-v1.json) · [共享日历、提醒与关联任务](calendar-activity-task-design.md) · [日程与任务字段](calendar-activity-fields.md) · [前端查询提醒及打开任务](前端日历对接指南.md) · [领域 Agent 登记日程与到点建单](领域Agent日历日程与任务对接指南.md) |
| 看职责、状态机、物理表与 67 项映射 | [详细设计与逐笔账本](workbench-task-redesign.md) · [原始字段说明（原文）](workbench-task-fields.md) · [生命周期](task-lifecycle.md) |
| 产品建单、Agent 汇报变化与原始帧 | [两个机机接口：字段字典、枚举和逐场景请求/回执](domain-agent-machine-api.md) · [产品与 Agent 手册](workbench-agent-integration.md) · [Agent Swagger](../../openapi/workbench-agent-v1.json) |
| 前端查任务、展开步骤、开私聊或请求控制 | [前端手册](workbench-frontend-integration.md) · [前端 Swagger](../../openapi/workbench-frontend-v1.json) · [总 Swagger](../../openapi/workbench-tasks-v1.json) |
| 核对写入与用户可见结果 | [逐笔导读](monthly-close-walkthrough.md) · [物理字段字典](monthly-close-fields.md) · [机器样本](monthly-close-example.json) |
| 对照完整请求、回执和订阅 | [Markdown 数据流](agent-task-dataflow.md) · [离线 HTML](agent-task-dataflow.html) |
| 对照普通聊天 | [前端集成](../../frontend-integration.md) · [Agent 转发](../../agent-runtime-forwarding.md) |

主表 39 列、步骤表 22 列，工作台之外的聊天及产品流水不计入。服务间写入口只有创建和同步。企业网关负责调用方鉴权。`CHAT` 建单将 Agent 入参的 `chatSessionId` 填入建单请求的 `sessionId`，使用来源会话的租户，独立建单直接传与企业 SDK 一致的 `tenantId`，普通任务不需要为应用预置字典或租户映射。已有唯一字典登记的旧建单请求仍可省略 tenantId。建单和 `task.updated` 默认要求非空 `extensions` 有对应字典。联调模式下，任务未绑定字典且该租户的应用尚未发布字典时，扩展数据原样保存，详情可读，不建扩展索引。有字典时仍校验字段和类型并写入索引。同步按建单回执的 `taskId` 读取原任务归属，再校验新批次的业务指派和版本。已有任务沿用其入库值，升级不会修正历史归属。用户动作走真实任务会话的 Runs；产品办理提交给产品，任务变化只认已提交的 Agent 同步。

任务 topic 的 offset 是 feedSeq，步骤 topic 的 offset 是本步骤 outputSeq。后端按当前用户过滤帧和 Parts，前端按数值游标处理卡片增删并匹配本轮 waitEventId。无内容刷新保留原 offset；重建时清除旧入口，读取同一快照的授权过程后再续订。

## 会话待办卡渲染地址

配置中心设置 `financeex.workbench.chat-card-url=https://finance.example.invalid/cards/workbench.js`，或设置环境变量 `FINANCEEX_WORKBENCH_CHAT_CARD_URL`。示例地址需替换成实际的可信 HTTPS 渲染地址，各实例使用相同配置并重启生效。

工作台绑定会话中的待办、已办、已撤回、未确认关闭及分组摘要卡片使用 `parts[].payload.cardUrl`，未配置或校验失败则省略。该地址不取自 Agent；人工卡的 `diyCardScene.cardUrl` 只保留步骤详情中的可选业务地址。

人工卡直接切换为完整步骤单项：待办读取 `diyCardScene.data`，历史只读展示 `diyCardScene.resultData ?? diyCardScene.displayData`。前端与后端需配套发布，已关联旧消息也使用新结构，无需回填或批量补推。分组摘要卡不变。

## 任务负责人姓名查询

任务列表和详情在读取任务后，用当前登录人的身份查询负责人姓名。仅更新响应中的 `owner.name`，不改写任务表、创建人和参与人。

| 配置 | 说明 |
|---|---|
| `financeex.workbench.owner-name-url` | 环境变量 `FINANCEEX_WORKBENCH_OWNER_NAME_URL`，填写可信人员服务的完整 POST 地址。留空时使用任务保存的原名。 |
| `financeex.workbench.owner-name-timeout-ms` | 环境变量 `FINANCEEX_WORKBENCH_OWNER_NAME_TIMEOUT_MS`，单次 HTTP 查询超时，默认 2000 毫秒。 |
| `financeex.workbench.owner-name-cache-ttl` | 环境变量 `FINANCEEX_WORKBENCH_OWNER_NAME_CACHE_TTL`，Redis 姓名缓存有效期，默认 `3d`（72 小时）。读取不续期，过期后下次查询刷新姓名。 |
| `financeex.integration-auth.enabled` | 设为 `true` 后复用 `intent-service` 的鉴权提供方，直接发送其生成的 `Authorization`。已有意图鉴权配置可复用，不需要额外配置令牌。 |

列表和详情共用 Redis 缓存，按环境、租户和负责人 ID 隔离。每页对 `owner.id` 去重后批量读取。全部命中时直接使用缓存，无需获取人员服务令牌。其余情况只对未命中的 ID 发起一次请求，例如 `{"lang":"zh_CN","pageSize":"200","globalUserId":"101,102"}`。

当响应的 `code` 为 `200` 时，按 `data[].global_user_id` 匹配负责人。仅缓存唯一匹配且信息完整的展示名，由 `full_name`、两个空格和 `employee_number` 组成，保留工号前导零。Redis 读取失败时直接查询人员服务，写入失败仍使用本次查到的姓名。鉴权失败、查询超时或人员信息缺失时，保留已命中的姓名，其他任务使用各自的原名，原名不写入缓存。

<a id="日历部署前置"></a>

## 日历部署前置

1. **数据库先行。** 新装先准备 ChatService 与工作台；存量环境由 DBA 核对迁移记录。必须具备日历、日程和批次回执结构，再开放入口、调度和建单对账。不可仅凭原有工作台表已存在就开启日历。
2. **双开关。** 仅当 `financeex.workbench.enabled` 和 `financeex.workbench.calendar.enabled` 均为 `true` 时，才启用日历接口、定时扫描、聊天准入和任务对账。`application.yml` 中工作台总开关默认关闭，日历子开关默认开启。建表后设置 `FINANCEEX_WORKBENCH_ENABLED=true` 并重启服务即可启用日历。已开启工作台但尚未建好日历表的环境，请在升级前设置 `FINANCEEX_WORKBENCH_CALENDAR_ENABLED=false`。
3. **前端登录与内部登记。** 三个前端日历接口与任务接口共用 `WorkbenchIdentityTrust.captureUser()`，不按身份提供者的实现类额外拦截。[创建日历](前端日历对接指南.md)时前端提交 `calendarname` 和 `appId`，租户和建卡人取自统一用户上下文。日程登记接口仅向受控网关内的服务开放。EX 登记时不读取登录上下文，也不校验调用方权限，按路径中的 `calendarId` 读取日历所属租户和应用。未指定批次安排人时，EX 使用每条日程的 `activityowner` 作为该条日程的安排人和预期任务负责人。见[领域 Agent 登记参数](领域Agent日历日程与任务对接指南.md)。
4. **按技能直连。** 日程到点时，EX 为安排人启动一轮普通领域对话，按 `skillId` 调用现有问答接口。无需单独的授权交换服务。调度器不携带浏览器 Cookie，下游仍按现有接入规则鉴权，并须按触发号去重。若下游只接受浏览器 Cookie，定时请求会被拒绝。

| 配置 | 部署时核对 |
|---|---|
| `financeex.workbench.signing-key` | 各实例使用一致、至少 32 字符的密钥。 |
| `financeex.workbench.agent-skill-mappings` | 按租户和业务 `agentId` 查出 `skillId`。无映射时仅可回退到已确认的来源对话技能，两者均无则记录 `FAILED / MISSING_DISPATCH_SKILL`。 |
| `financeex.domain-agent.enabled=true`、`base-url`、`chat-path` | 沿用现有领域 Agent 服务地址，`base-url` 必须非空，`chat-path` 默认 `/api/chat`。日历不单独指定调用地址。 |
| `financeex.memory.short-term.storage.database-required=true` | 允许持久化私聊历史。关闭时记录 `FAILED / HISTORY_REQUIRED`。本地对话权限检查拒绝安排人时记录 `FAILED / CHAT_ACCESS_DENIED`。两种情况均不请求 Agent。 |
| `financeex.workbench.calendar.*` 调度参数 | `batch-size=32`、`scan-interval=5s`、`lease-duration=1m`、`first-send-grace=15m`、`max-claim-attempts=3`、`result-timeout=5m` 为代码缺省值。次数限制是认领上限，不是已经准入的 HTTP 请求重发次数。 |
| `financeex.workbench.calendar.reconcile-interval` | 建单后的周期补写间隔默认 30000 毫秒；同时监听已提交的建单事件。对账不重新调用 Agent。 |

**最简登记请求的技能配置。** 只提交 `requestId` 和 `activities` 时，没有来源会话可供查询。请为目标业务 Agent 配置映射。以下片段将租户 `demo` 的 `agent_tax` 映射到 `skill_tax_017`。方括号用于保留键名中的下划线。前端建卡时传入的 `appId=finance` 随日历保存，不参与查找技能。

```yaml
financeex:
  workbench:
    agent-skill-mappings:
      demo:
        "[agent_tax]": "skill_tax_017"
```

**升级提示。** 旧版已进入 `AUTH_REQUIRED` 的日程不会自动重派。先核对原触发号是否已建单，避免重复创建任务。

日历联调用[独立 OpenAPI](../../openapi/workbench-calendar-v1.json)，不改下方原工作台任务契约的导出流程。只验证日历文档可运行 `python3 docs/openapi/validate-calendar.py`（与工作台校验使用相同的 OpenAPI 验证依赖）。

## 数据库安装与升级

**首次安装。** 空库先执行 [ChatService 初始化脚本](../../../src/main/resources/db/init-20260718.sql)，再在同一 schema 执行[工作台全量初始化脚本](../../../src/main/resources/db/workbench/init-workbench.sql)。已有 ChatService、首次接入工作台的环境只需执行工作台全量脚本。当前全量脚本已包含日历、日程和登记回执，无需再叠加日历增量。

**已有工作台。** 先核对已部署的结构与迁移记录。采用 11 月 30 日重构后模型的环境，在发布服务前按日期执行尚未应用的增量。

| 日期 | 脚本 | 发布与数据处理 |
|---|---|---|
| 2026-12-03 | [步骤执行明细](../../../src/main/resources/db/workbench/incremental-20261203-workbench-step-execution-details.sql) | 仅执行一次，增加步骤完成明细。等全部实例升级后启用 `executionDetails`。 |
| 2026-12-07 | [人工确认卡与回填](../../../src/main/resources/db/workbench/incremental-20261207-workbench-human-cards.sql) | 从已有卡面恢复历史记录。滚动升级结束后重跑该脚本，补齐切换期间旧实例写入的卡片，再启用逐卡回执和前端列表。缺少回执的旧卡显示“办理结果未确认”。 |
| 2026-12-07 | [步骤结果链接](../../../src/main/resources/db/workbench/incremental-20261207-workbench-step-result-url.sql) | 添加可空列 `fin_ex_wb_task_step_t.result_url`。脚本可重复执行，历史步骤保持 NULL。全部实例升级后再启用 `resultUrl`。 |
| 2026-12-07 | [可选扩展字典](../../../src/main/resources/db/workbench/incremental-20261207-workbench-optional-schema.sql) | 升级服务前，允许任务主表 `schema_version` 为空。历史已绑定的版本继续有效。全部实例升级后，普通建单方可直接提交租户，无需为每个应用执行登记 SQL。 |
| 2026-12-08 | [人工确认卡渲染地址](../../../src/main/resources/db/workbench/incremental-20261208-workbench-human-card-url.sql) | 发布服务前执行，增加可空列 `fin_ex_wb_task_human_card_t.card_url`。已有卡片沿用默认渲染。全部实例升级后可启用 `cardUrl`。 |
| 2026-12-09 | [已办卡结构化结果](../../../src/main/resources/db/workbench/incremental-20261209-workbench-card-result-data.sql) | 先加可空列，再发布服务。旧记录不回填；全部实例升级后，Agent 可在办理回执中使用 `resultData`。 |
| 2026-12-14 | [日历 POC](../../../src/main/resources/db/workbench/incremental-20261214-workbench-calendar.sql) | 已有工作台先迁移，再部署并按上述前置启用。新增 `fin_ex_wb_calendar_t`、`fin_ex_wb_activity_t`、`fin_ex_wb_calendar_reg_t` 及索引和约束；不据历史任务猜测日程关联。 |
| 2026-12-22 | [待办与私聊回答关联](../../../src/main/resources/db/workbench/incremental-20261222-workbench-card-message.sql) | 先执行人工卡相关增量，再建关联表并发布服务。没有历史回填。全部实例升级后，前端按 `session.card.updated` 刷新会话历史。 |
| 2026-12-25 | [分组整体摘要](../../../src/main/resources/db/workbench/incremental-20261225-workbench-group-summary.sql) | 发布服务前增加可空列 `fin_ex_wb_task_group_t.summary`，旧分组不回填。全部实例升级后再在 `group.upsert` 中传 `summary`。 |
| 2026-12-25 | [分组摘要与私聊回答关联](../../../src/main/resources/db/workbench/incremental-20261225-workbench-group-message.sql) | 先完成分组摘要和待办消息升级，发布前建立 `fin_ex_wb_task_group_msg_t`。全部实例升级后再启用摘要投递；前端按 `session.card.updated` 更新只读 `GROUP_SUMMARY` 卡片。不自动回填。 |

[11 月 28 日的 15 表脚本](../../../src/main/resources/db/workbench/legacy/incremental-20261128-workbench.sql)归档早期模型。[11 月 30 日的 12 表基线](../../../src/main/resources/db/workbench/incremental-20261130-workbench-domain.sql)用于追溯重构版本及验证后续增量。两份历史基线保留各自提交时的原始 SQL。仍使用 15 表模型的环境需要单独制定数据迁移方案。

后续每项工作台结构变更都须同步更新 `db/workbench/init-workbench.sql`，并在同目录新增带日期的 `incremental-YYYYMMDD-workbench-*.sql`，分别供新装和存量升级使用。

## 修改与验证

先改[设计基线](workbench-task-redesign.md)里的请求、回执、事件和前后行镜像；HTTP 类型和参数定义见[契约源](../../openapi/workbench-contract.mjs)。不分别手抄同一报文。主线 00–15、CHAT 分支 16–17、互斥备选请求分开核对。

```sh
node docs/openapi/export-workbench.mjs
node docs/openapi/export-workbench.mjs --check
python3 docs/openapi/validate-workbench.py
mvn -Dtest=WorkbenchDocumentationTest test
```

使用 JDK 21 有两层业务回归：`mvn clean package` 运行默认测试；本机已有 Docker 和 `postgres:16` 镜像时，`mvn -Dworkbench.monthly.postgres=true -Dtest=WorkbenchMonthlyCloseAcceptanceTest test` 可单独重跑月结闭环。后者创建并销毁独立的临时数据库，仅适配 PostgreSQL 与 openGauss 的 DDL/UPSERT 语法差异，不读取部署环境的业务库。真实 openGauss 锁语义、企业身份绑定、Agent 交接及断线续订仍需在目标环境验证。

前两条导出/比对文档、行镜像和各端 Swagger。Python 校验需在独立环境安装 `openapi-spec-validator>=0.7,<0.8`，验证三份规范、命名示例、WS 事件和破坏性操作的反例。Java 单测再从账本重算水位并核对普通原始帧。它们不替代数据库迁移验证、用户授权、双实例竞争、真实 Agent 投递或 WS/SSE 联调。上线条件见[验收清单](workbench-task-redesign.md#acceptance)。
