# DomainAgent 技能配置与 Assistant 留存控制设计

## 1. 适用范围

本文描述 FinanceEXChatService 对DomainAgent技能配置的统一查询、缓存、附件数量和类型校验，以及assistant历史与
业务Event留存控制。留存能力不是`NO_STORE`，也不构成端到端零留存承诺。

以下数据保持原有保存行为：

- 用户消息和附件引用；
- ChatRun、RuntimeBinding、Interaction 和 RouteMemory；
- run 生命周期、Intent、路由、拒答、澄清、确认和终态 ChatEvent；
- Redis Pub/Sub 实时消息；
- DomainAgent、模型、工具及其他下游系统自行保存的数据。

## 2. 配置语义

内部不可变配置快照包含：

```text
skillId
skillName
saveSession
attachmentType
allowedUploadCount
```

留存策略来自可信DomainAgent `skillId`对应配置中的`isSaveSession`：

| 外部值 | 内部配置值 | 生效策略 |
|---|---:|---|
| `N` 或 `n` | `saveSession=false` | `ASSISTANT_PLACEHOLDER` |
| `Y` 或 `y` | `saveSession=true` | `FULL` |
| `null`、空白、无目标记录 | `saveSession=null` | `FULL` |
| 其他非空值或冲突记录 | 协议错误 | fail closed，不调用 DomainAgent |

留存控制默认关闭。此时无附件的调用不读取配置；DomainAgent附件超过服务端上限时不查配置，直接返回结构化拒绝。
其他携带附件的调用读取同一快照完成`allowedUploadCount`和`attachmentType`校验，包括附件均无扩展名的场景。
Relay和系统响应始终不读取DomainAgent技能配置。

## 3. 防腐层

应用层只依赖以下中立接口：

```java
public interface DomainAgentSkillConfigurationProvider {
    Mono<DomainAgentSkillConfiguration> findBySkillId(
            DomainAgentSkillConfigurationQuery query);
}
```

默认实现 `DefaultDomainAgentSkillConfigurationProvider` 使用非阻塞 HTTP 调用。请求只包含一个可信
`skillId`，并按当前 run 在入口捕获到的 Cookie 透传：

```http
POST {baseUrl}{queryPath}
Content-Type: application/json
Accept: application/json
Cookie: <当前请求Cookie，可选>
```

```json
["e6d6367bf48e4af4bcb0bea5c517d849"]
```

默认 Provider 只读取响应中的 `status`、`data[].skillId`、`data[].skillName`、
`data[].isSaveSession`、`data[].attachmentType`和`data[].allowedUploadCount`。Cookie 只存在于
`RuntimeForwardHeaders` 内存快照和出站 HTTP Header，不进入请求体、Redis、metadata、事件、数据库或
日志；当前请求没有 Cookie 时仍调用接口，但不发送 Cookie Header。该调用不使用 SGOV、Authorization
或其他入口 Header，也不增加重试。

Chat 编排和策略服务不依赖 HTTP 地址、Cookie或外部响应 DTO。未来改为微服务、RPC、本地配置或其他
鉴权方式时，提供新的 `DomainAgentSkillConfigurationProvider` Bean即可替换默认实现，缓存和主编排无需
修改。

## 4. 调用顺序

```mermaid
flowchart TD
    A["确定可信 Runtime 目标"] --> B{"目标是 DomainAgent?"}
    B -- "否" --> C["保持当前策略，Relay 不查询配置"]
    B -- "是" --> N{"超过服务端附件上限?"}
    N -- "是" --> L["准备未落库Binding草稿并输出结构化业务完成事件"]
    N -- "否" --> D{"留存开启或存在附件?"}
    D -- "否" --> J["沿用原链路调用 DomainAgent"]
    D -- "是" --> E["按 tenant + skillId 读取完整配置缓存"]
    E --> K{"缓存命中?"}
    K -- "是" --> F["得到不可变配置快照"]
    K -- "否" --> G["通过 Provider 查询技能配置"]
    G --> F
    F --> M["启用留存时在同一 run 内只允许收紧策略"]
    M --> O{"超过技能附件上限?"}
    O -- "是" --> L
    O -- "否" --> H{"附件扩展名均受支持?"}
    H -- "否" --> L
    H -- "是" --> I["owner/fencing 保护下写入最终路由和 run metadata"]
    I --> J
```

栅栏覆盖以下 DomainAgent 入口：

- 前端显式直连；
- Intent 首次路由和 force reroute；
- active DomainAgent Binding 续接；
- Intent 澄清或 AMBIGUOUS_ROUTE 最终选中；
- DomainAgent 拒答后重路由；
- 路由切换确认。

路由切换确认只使用本次`approved=true`请求显式提交并重新鉴权的附件，不自动继承原run附件，也不修改原user消息附件关系。

配置解析发生在Runtime订阅之前。留存控制开启时，无有效缓存且Provider超时、服务异常或协议错误继续
fail closed，本轮不调用DomainAgent并沿用现有失败收口和Binding补偿。仅附件校验需要配置时，Provider失败
记录告警并fail open，避免新增配置依赖阻断原有调用。

每个新 run 独立解析。单个 run 内发生重路由时只允许：

```text
FULL -> ASSISTANT_PLACEHOLDER
ASSISTANT_PLACEHOLDER -> ASSISTANT_PLACEHOLDER
```

因此同一 run 后续切到 Relay 或可保存 Agent 也不会放宽已经生效的占位策略。不同 run 不继承该限制。

## 5. Redis 缓存

版本化缓存 key：

```text
fin_ex:{env}:domain_agent_skill_config:v1:{tenantId}:{skillId}
```

缓存value为完整`DomainAgentSkillConfiguration` JSON，不再只缓存留存枚举。`cache-enabled`默认开启，
TTL为10分钟；Redis读取失败时回源Provider，Provider成功但Redis写入失败时当前调用继续使用已解析快照。

`cache-enabled=false` 时完全跳过 Redis `GET/SET`，每次新的策略解析都直接查询 Provider，`cache-ttl`
不参与该模式。关闭缓存不会删除已有key。Interaction continuation仍继承
source run 已固化的策略，不因等待期间配置变化重新查询或放宽 no-store 策略。

缓存按租户隔离，同一`skillId`不会跨租户共享配置。升级后不再读取旧的
`agent_data_persistence`枚举key，旧key按原TTL自然过期，无需迁移。Redis同步操作继续运行在
`agentDataPersistenceIoScheduler`有界调度器中；默认
Provider的HTTP交换使用WebClient非阻塞执行，并由配置的总超时约束。

### 管理侧主动失效

ex-admin 新增、更新或删除技能配置后，待新值可从企业配置查询端读到，在原租户的可信上下文中异步调用：

```http
POST /v1/internal/domain-agent/skills/cache/invalidate
Content-Type: application/json

{"skillIds":["skill-sales-001","skill-ledger-002"]}
```

单技能也传数组，不传 `tenantId` 或 Redis key。旧的带技能 ID 的路径不再提供。
一次请求只接受一个完整 JSON 对象，对象后可以有 JSON 空白。Servlet 在反序列化前限制整包为 256 KiB（262144 字节，含空白及未知字段），即使没有 `Content-Length` 也按实际读取字节数检查。WebFlux 沿用部署的解码上限，默认同为 256 KiB。限额内拼接两个批次或附加其他内容，整包返回 400，第一批也不会执行。
企业网关负责对此 POST 路径授权给 ex-admin，并限制绕过网关的直接访问。
切换时先为新路径配置授权；调用方与 ChatService 配套切换。滚动发布可暂缓通知并保留待发送批次，待所有目标实例支持新路径后再发送，随后撤销旧路径授权。
ChatService 不接收或校验调用方服务名；与其他接口一样，通过 `AuthContextProvider.resolve()` 取得
`ApplicationAuthContextProvider` 提供的用户上下文，只使用其中的 `tenantId` 定位缓存。
每批按原数组长度计数，上限 100 项，超过请在管理侧拆批。批内跳过非字符串、去首尾空白后为空、含冒号或超过 128 个 Unicode 码点的技能 ID。超长 ID 不截断。
有效 ID 按去首尾空白后的值去重，按首次出现的顺序删除。只按字面 ID 删除，不支持模式删除。

| 响应 | 调用方处理 |
| --- | --- |
| 204，无响应体 | 所有有效技能的键均已删除或原本不存在，包括已缓存“未配置”的情况。未预热配置。 |
| 400 | JSON 不合法、缺少数组、数组类型错误、原数组超过 100 项，或没有任何有效 ID；不操作 Redis。空数组或全是非法项时提示“至少需要一个有效 skillId”。 |
| 401 / 403 | ChatService 未取得有效租户上下文，或租户标识含缓存键分隔符冒号；均不操作 Redis。网关也可能先行拒绝。 |
| 413 | 整包超过请求体字节上限；未进入删除队列，不操作 Redis。请缩小请求或拆批，不要原样重试。 |
| 503 或未收到回执 | 管理队列已满时返回 503，被拒批次未执行任何删除；若在执行中删除结果未确认，则停止后续删除，已删除的键不回滚。两种情况或响应丢失时，均按原租户、原批列表退避重试。 |

每个有效技能只执行单键 `DEL`，不访问数据库或企业配置接口。下一次未命中才回源，不会更新已固化的 Run 策略。
每个实例的管理删除调度器同时执行 1 批，最多另有 4 批等候。它与聊天配置缓存读写使用不同线程，但仍共享 Redis 资源。
通知失败或有在途查询在删除后重新写回旧值时，仍由原 TTL 兜底：从该缓存值写入时起算，过期后**下次请求**才重新查询。
多实例需使用同一 Redis 和缓存命名空间。ChatService 不新增定时任务，也不代 ex-admin 投递或重试。

## 6. 附件数量与类型校验

数量只统计本次已解析的可信附件列表，不累计历史附件，不计入客户端metadata中的docList。
顺序为服务端上限（默认10）→配置快照及留存策略→技能数量→类型；API最大20保持不变。

| `allowedUploadCount` | 语义 |
|---|---|
| 非负JSON整数 | 技能数量上限，0禁止携带附件；无附件不拒绝 |
| 缺失/null | 不增加技能级限制，仍受服务端和类型校验约束 |
| 负数、小数、非整数类型、超出Integer范围 | 告警并只忽略数量字段，不丢弃留存/类型配置 |

技能数量限制不能放宽服务端上限。数量超限优先于类型拒绝，不重复生成卡片；Mapper仍保留服务端数量防御。
数量拒绝复用下面的事件/Binding流程，`code=DOMAIN_AGENT_ATTACHMENT_COUNT_EXCEEDED`，
携带`actualAttachmentCount/maxAttachmentCount/limitSource=SERVICE或SKILL/message`，
完成原因是`ATTACHMENT_COUNT_EXCEEDED`。类型拒绝的既有payload保持不变，数量卡片不伪造支持类型空数组。
服务端数量超限由原运行失败调整为业务完成，确认切换也随完成事务消费Interaction，不恢复为可重试WAITING。
旧缓存缺失数量字段等同null，缓存key和默认10分钟TTL不变；刷新前不新增技能级限制。

- 文件事实只使用当前主流程已经解析的`UploadedDocument.originalName`，不增加附件SQL；
- `.xlsx.xls;.rar;.zip`解析为`.xlsx/.xls/.rar/.zip`，按小写扩展名比较；
- 文件扩展名取最后一个非首位`.`之后的内容；合法非空配置下无扩展名文件直接允许；
- `attachmentType`缺失或空白表示技能不支持上传任何附件，未匹配到技能配置时使用相同语义；
- 非空但无法解析合法扩展名时记录告警并放行；任一附件不支持时拒绝整个DomainAgent调用，不生成`message.delta`。

两种拒绝事件顺序均为`runtime.progress -> runtime.card -> message.completed -> run.completed`。类型拒绝公共payload使用
`sourceType=domain-agent-attachment-validation`和`code=DOMAIN_AGENT_ATTACHMENT_TYPE_UNSUPPORTED`，并携带
技能、支持格式及不支持附件清单。该结果是业务完成而非系统失败；FULL保存结构化Parts，
ASSISTANT_PLACEHOLDER保存占位正文和必要控制Parts，Event Resume可恢复。校验拒绝时只在run内存中准备最终
DomainAgent Binding草稿，不提前取消旧Binding、写数据库或更新Redis；只有`run.completed`终态事务成功时，
才与Event、assistant、run和execution一起原子取消旧Binding并激活最终Binding。下一轮随后继续直连该技能；
本轮不订阅Runtime，是否实际调用由`skillInvocationStarted=false`明确区分。终态事务失败、stop、owner失效或
watchdog收口均不会激活草稿，附件校验前的Binding状态保持不变；可信拒答已经取消的旧Binding不恢复。
路由切换确认的附件拒绝不会提前持久化`route-switch-applied`；该事件与`run.completed`批量写入同一终态事务，
并在Binding缓存同步后按sequence发布。stop、失权或终态回滚只保留确认响应和已经提交的校验过程事件，
不会留下可被Resume误解为切换成功的事件。

## 7. Assistant 投影

`FULL` 完全沿用原有行为。

`ASSISTANT_PLACEHOLDER` 下：

- `message.delta/snapshot/completed` 和普通下游 `runtime.*` 业务 Event 只实时发布，不写入事件表；
- run 生命周期、Intent、路由、拒答、澄清、确认、Relay 问卷和终态 Event 仍落库并实时发布；
- 控制事件只按可信 `source`、精确 `sourceType` 和必要协议字段识别，名字相似的未知下游事件默认 live-only；
- live-only Event 仍从数据库全局 sequence 获取有序编号，但不推进 `run.lastSeq`；
- assistant `content` 保存配置的占位文案；
- 不保存 `ANSWER`、`MESSAGE_SNAPSHOT`、`THINKING`、`TOOL`、`REFERENCE`、普通 `CARD` 等业务 Parts；
- 保留 Intent 澄清、AMBIGUOUS_ROUTE、路由切换确认、附件校验结果和 Relay 问卷所需控制 Parts；
- completed、waiting、用户 stop 的 partial assistant 和 Interaction 更新使用同一投影规则；
- 原本不会创建 assistant 的失败路径不会因为该策略新增消息。

分享和反馈仍可引用这条 assistant，但只能读取占位正文和保留的控制 Parts。短期记忆会排除带占位标记的
assistant；长期记忆返回值中等于当前占位文案的条目也会在上下文装配时排除。

Runtime 调用前会在私有 run metadata 中以 owner/fencing 保护记录 `runtimeDispatchStarted=true`。因此用户
主动 stop 时，即使业务 Event 没有落库，仍能确认 Runtime 已经开始并保存占位 assistant；标记写入前 stop
不会额外创建 assistant。`runtime.metadata(session-ready)` 虽属于 live-only Event，仍会更新 run 和
RuntimeBinding 的真实 `runtimeSessionId`。Agent澄清、审批或Relay问卷创建run-B时，从归属正确的source
run继承策略和占位文案，但将`runtimeDispatchStarted`重置为`false`；只有run-B实际调用Runtime前才重新写入。
live-only事件携带的`runtimeSessionId`与当前Binding相同时不查询run表，只有首次建立或真实变化时写回。

## 8. 配置项

```yaml
financeex:
  domain-agent-skill-config:
    base-url: ${FINANCEEX_DOMAIN_AGENT_SKILL_CONFIG_BASE_URL:}
    query-path: ${FINANCEEX_DOMAIN_AGENT_SKILL_CONFIG_QUERY_PATH:}
    timeout: ${FINANCEEX_DOMAIN_AGENT_SKILL_CONFIG_TIMEOUT:2s}
    cache-enabled: ${FINANCEEX_DOMAIN_AGENT_SKILL_CONFIG_CACHE_ENABLED:${FINANCEEX_AGENT_DATA_PERSISTENCE_CACHE_ENABLED:true}}
    cache-ttl: ${FINANCEEX_DOMAIN_AGENT_SKILL_CONFIG_CACHE_TTL:${FINANCEEX_AGENT_DATA_PERSISTENCE_CACHE_TTL:10m}}
    cache-key-prefix: ${FINANCEEX_DOMAIN_AGENT_SKILL_CONFIG_CACHE_KEY_PREFIX:fin_ex:domain_agent_skill_config:v1}

  agent-data-persistence:
    enabled: ${FINANCEEX_AGENT_DATA_PERSISTENCE_ENABLED:false}
    placeholder-content: ${FINANCEEX_AGENT_DATA_PERSISTENCE_PLACEHOLDER:根据数据留存策略，本次回答不在消息历史中展示。}
```

使用默认Provider且功能开启时，`base-url`和`query-path`必须显式配置，缺失或非法会阻止应用启动。
`timeout`默认2秒，可由部署环境覆盖，零值、负数或非法格式会阻止启动。企业自定义
`DomainAgentSkillConfigurationProvider`覆盖默认Bean后，不要求配置默认HTTP接口。

## 9. 运行限制

- 该能力不是全量事件零留存：控制与终态事实仍保存在 ChatEvent 表；下游系统也可能自行留存业务数据。
- live-only 业务 Event 不支持 Event Resume。页面初次订阅前、断线期间或 Redis 发布失败时遗漏的内容不可恢复。
- `stream-status.latestSeq` 是最新持久化 Event 位置，不代表最新实时业务 sequence。
- 该能力不向 DomainAgent 或 Relay 发送留存参数，不控制下游存储。
- 缓存开启时可通过管理接口主动失效，未送达时依靠现有 TTL；需要每次查询时可关闭缓存并重启服务。
- `financeex.agent-runtime.forward-cookie.enabled=false` 时配置查询仍会执行，但不会携带 Cookie。
- run metadata 和 assistant metadata 只保存内部策略标记及占位文案，不保存外部配置响应。
