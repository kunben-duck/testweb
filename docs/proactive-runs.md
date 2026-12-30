# 主动首问：第三方服务接入

**只用于启动一次全新的领域技能提问。** 业务标识就是首次 `runId`。没有 taskId、请求幂等、结果回查或代用户作答能力。普通网页继续用 `POST /v1/chat/runs`。详见 [OpenAPI](openapi/financeex-chatservice-v1.yaml)。

## 部署和身份

1. 已有库先由 DBA 在业务 schema 执行[增量脚本](../src/main/resources/db/incremental-20261231-proactive-session-visibility.sql)。仅改 `fin_ex_chat_session_t.visible_flag NVARCHAR2(1)`，先加可空列，再设置新行默认值 1。旧行 NULL 仍可见，不回填，不新增索引。初始化脚本已同步。先在目标环境验证 DDL 锁等待和兼容性。
2. 全部实例升级后再放开入口。旧实例不识别隐藏标记，混跑期间不得发起主动首问。回滚到旧读逻辑前先关闭入口，确认没有未公开的会话。
3. **网关必须校验调用服务以及代指定租户、用户、应用、技能执行的权限，且阻断绕过网关的直连和浏览器访问。** 本接口直接使用受信任的目标身份，不从当前登录用户或演示账号推断，不在应用内另设口令。普通会话访问仍校验登录人归属。确认企业配置服务和领域 Agent 支持该调用方式，不能把服务账号的 Cookie 当成目标用户凭据。
4. 消息提醒和运营报告默认均为空实现。未配置真实 Bean 时，仍有正常会话、未读水位和用户 WS 提示，但**不会实际发送应用号消息或运营数据**。

## 服务调用

`POST /v1/internal/chat/proactive-runs`，`Content-Type: application/json`。Servlet 限制整包 256 KiB；WebFlux 沿用部署解码上限。仅接受单个 JSON 对象，不允许重名字段、尾随对象或未知顶层字段。

最小主站请求：

```json
{"tenantId":"10001","globalUserId":"12345678","skillId":"expense-agent","query":"查询本月费用执行情况"}
```

指定应用和业务扩展：

```json
{
  "tenantId":"10001","globalUserId":"12345678","skillId":"expense-agent",
  "query":"查询本月费用执行情况","channel":"web","appId":"finance","appName":"财务工作台",
  "metadata":{"sceneParam":{"departmentId":"D001"}}
}
```

| 字段 | 规则 |
|---|---|
| tenantId、globalUserId | 必填。租户最多 64 字符。用户为十进制字符串，最多 64 位，值须在非负 Long 范围内。去掉前导零后的用户 ID 用于归属及准入。 |
| skillId、query | 必填。最终领域技能 ID 最多 128 字符，正文最多 20000 字符，均不可空白。按 NEXT + DOMAIN_AGENT 直连，不走首轮 Intent；拒答处理按原配置。 |
| appId、appName | 可选，128、256 字符，成对传入。均省略为主站，不用应用标识控制可见性。 |
| channel | 可选，最多 64 字符，默认 web。 |
| employeeName、employeeNumber、skillName | 可选，最多 128、64、256 字符；仅供运营统计，账号保留前导零。不查询员工或技能目录。 |
| entrance、subScreenId | 可选，最多 64、128 字符。副屏须传 ID；只传 ID 按副屏。缺失不按渠道推断。 |
| metadata | 业务对象，最多 50 个键，顶层值非 null。禁止以私有键、运行控制、身份、问卷、凭据等字段覆盖服务端输入。按现有直连规则展开，sceneParam.docList 仍由原出站 Mapper 校验，不视为标准附件。 |

不能提交 sessionId（含 null 或空串）、requestId、runMode、interactionId、approved、attachments 等。原有拒答触发的同 Run 自动改派仍属主动调用；不更新[最近技能](user-skill-usage.md)。下游使用既有[领域聊天协议](agent-runtime-forwarding.md)，Cookie/Referer 按原配置处理。下游 sessionId 为实际运行会话；不传内部来源快照。示例（记忆关闭）：

```json
{
  "runId":"run_A","messageId":"msg_Q1","sessionId":"domain_session_91",
  "skillId":"expense-agent","query":"查询本月费用执行情况","sceneParam":{"departmentId":"D001"}
}
```

收到持久化的 `run.started` 后返回 HTTP 202：

```json
{"sessionId":"session_01","runId":"run_A","status":"ACCEPTED"}
```

400 为入参错误，403 可由网关拒绝，413 为超限，429 为准入限流，503 为未确认启动。**每次合法请求都可能创建独立会话**。禁用客户端和网关自动重试。断连、超时、首事件为失败或未收到 202 均不能证明未执行；已落库的 Run 仍按实际终态处理。

## 准入与限流

主动首问和普通聊天独立计频，共用原租户总并发上限。以下配置均按**单个 ChatService 实例**生效，修改后重启。新增的两项配置必须是正整数；`financeex.run-admission.enabled=false` 会绕过所有 Run 准入限制，不是停用主动入口。

| financeex.run-admission 下的配置 | 环境变量 | 默认值 | 适用范围 |
|---|---|---:|---|
| `proactive-max-runs-per-user-per-minute` | `FINANCEEX_RUN_PROACTIVE_MAX_PER_USER_PER_MINUTE` | 10 | 主动首问，按租户和目标用户的一分钟滑动窗口计数，跨应用、技能合计 |
| `proactive-max-concurrent` | `FINANCEEX_RUN_PROACTIVE_MAX_CONCURRENT` | 8 | 本实例所有租户的主动执行流合计 |
| `max-runs-per-user-per-minute` | `FINANCEEX_RUN_MAX_PER_USER_PER_MINUTE` | 60 | 普通提问、用户接手待办后的交互等，独立于主动首问 |
| `max-concurrent-runs-per-tenant` | `FINANCEEX_RUN_MAX_CONCURRENT_PER_TENANT` | 200 | 同一租户的主动和普通执行流合计 |

主动请求先尝试获取实例主动名额和租户总名额，再检查并计入目标用户的主动频率。任一限制超出均立即返回 **HTTP 429 / RUN_LIMITED**，归还本次已取得的名额，不排队、不创建会话、消息或 Run，不发送提醒或统计。并发拒绝不消耗主动频率。通过准入的请求按尝试计数，后续执行失败不会撤销计数。

例如，同一用户在一分钟内依次完成 10 次主动调用，第 11 次主动调用受限，用户自己的 60 次额度仍未被消耗。普通请求仍需通过原租户总并发和下游资源检查。收到 202 不释放名额；本机执行流结束或取消时释放，转入异步等待并结束当前流后也释放。该上限不限制待回调积压，3 个实例默认最多同时准入 24 个主动执行流。

## 执行与公开

```mermaid
sequenceDiagram
    participant P as 调用方
    participant C as ChatService
    participant D as 数据库
    participant A as 领域 Agent
    participant U as 前端
    P->>C: 网关授权后的主动首问
    C->>D: 同事务插入隐藏 Session、首条 user 消息、首次 Run
    C->>D: 保存 run.started
    C-->>P: 202 sessionId + runId
    C->>A: 领域直连
    opt 异步受理
        A-->>C: run.async_running
        C->>D: ASYNC_WAITING，保持隐藏
        A->>C: 现有 async-tasks/callback
    end
    C->>D: 终态事务，保存结果、公开会话、推进未读水位
    C-->>U: 提交后发送用户通知，前端刷新列表
    opt WAITING_USER
        U->>C: 对话页按原 /v1/chat/runs 续跑
        Note over C,U: 新 Run 回到普通用户流程
    end
```

- 准入时写入 `fin_ex_chat_session_t.visible_flag='0'`、`fin_ex_chat_message_t` 和 `fin_ex_chat_run_t`。仅首次 Run 在已有 metadata_json 的 `_proactive` 保存来源及可选运营信息。普通请求不能指定该标记。隐藏期间不调自动标题；列表、搜索、分类、历史、分享、Run 访问和订阅均不得提前展示。
- 仅终态事务胜出方更新 `visible_flag='1'`，按终态事件序号单调推进 latest_message_seq，即使没有 assistant 正文也可未读。回滚不公开、不发送。未读与提醒独立；无可靠离线补发，离线用户通过列表恢复。
- [用户通知](user-notifications.md)沿用 subscribe-user-notifications。同步路径发 `session.proactive.visible`，异步终态只发 `session.async.finished`，data 含 sessionId、runId、status。前端按会话合并刷新。待办取 stream-status，续接按原协议，不从主动请求猜测答案。

| 首次 Run 结果 | 公开 | 应用号类型 | 运营 |
|---|---|---|---|
| RUNNING / ASYNC_WAITING / CANCELLING | 否 | 无 | 无 |
| WAITING_USER（问卷、澄清、候选或拒答确认） | 是 | ACTION_REQUIRED，附交互 ID | 一次 |
| COMPLETED | 是 | TASK_COMPLETED | 一次 |
| FAILED | 是 | TASK_FAILED | 一次 |
| CANCELLED | 是 | 无 | 一次 |
| 后续用户提交、等待中停止或超时 | 已公开 | 不再发主动提醒 | 不再报主动统计 |

## 扩展接入

分别提供一个 Spring Bean 实现 [AppMessageSender](../src/main/java/com/huawei/it/ex/one/application/integration/notification/AppMessageSender.java) 或 [ProactiveTaskReporter](../src/main/java/com/huawei/it/ex/one/application/integration/proactive/ProactiveTaskReporter.java) 即可替换对应空实现。每个端口至多一个有效实现，多渠道选择在适配器内部完成。两个端口在事务提交后分别使用独立单线程、64 个排队位置和 5 秒排队期限，满队列、过期或异常时丢弃并限频汇总，不重试。排队期限不是网络超时，真实适配器须自行限制发送时间。不得记录报文、员工信息、问题、回答或凭据。

提醒仅提供业务定位，由具体发送方生成跳转地址：

```json
{
  "tenantId":"10001","globalUserId":"12345678","businessId":"run_A",
  "messageType":"ACTION_REQUIRED","eventKey":"run_A:ACTION_REQUIRED:int_01",
  "title":"任务需要您处理","content":"请打开会话查看。",
  "target":{"sessionId":"session_01","appId":"finance","channel":"web","messageId":"msg_A1","interactionId":"int_01"}
}
```

运营端口 25 个字段，以首次 Run 因问卷等待为例：

```json
{
  "globalUserId":"12345678","employeeName":null,"employeeNumber":null,
  "entrance":null,"appId":"finance","triggerType":"系统事件","appName":"财务工作台",
  "sessionId":"session_01","queryMessageId":"msg_Q1","queryContent":"查询本月费用执行情况",
  "hasAttachment":"N","nodeOrder":1,"selectionMethod":"手工选择","isPassClear":"N",
  "lastAgentName":null,"lastAgentId":"expense-agent","lastMessageId":"msg_A1",
  "contentText":null,"errorCode":null,"errorMessage":null,
  "subScreenId":null,"sessionTitle":"查询本月费用执行情况",
  "selectedSkillId":"expense-agent","selectedSkillName":null,"selectedSkillIsReject":"N"
}
```

- 首问固定 nodeOrder=1、hasAttachment=N、triggerType=系统事件、selectionMethod=手工选择。保留最初指定的技能和当时的标题，不随后续重命名或改派修改。初始技能实际拒答标记 Y；仅本轮出现意图澄清或模糊候选才标 isPassClear=Y。
- 最后目标取实际发送的领域技能或专家角色；异步回调按已受理的领域技能识别。无法确认时留空，只有同类型同 ID 才复用初始名称。等待仅保留已保存的回答 ID，不读取后续追加正文；no-store 不上报原始回答。失败和取消仅用稳定错误码和安全摘要。
- 来源快照绑定首次 runId。用户问卷续跑即使复用原 assistant 消息也属于另一 Run，恢复普通最近技能记录。运营端口不补发。跨实例异步收尾按首问 ID 和归属读取不可变问题，不回读后续回答。
