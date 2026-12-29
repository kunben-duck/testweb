# ChatService 主流程钩子

钩子按 **Run** 关联，意图识别和技能调用可在同一个 Run 内触发多次，适合旁路统计或通知。它不是前端事件订阅，不依赖观测、Langfuse 或用户通知开关，也不会让处理器参与路由决策。本版只提供扩展机制，没有内置的第三方投递。

## 接入

在 Spring 扫描范围中提供一个 [ChatFlowHook](../src/main/java/com/huawei/it/ex/one/application/integration/hook/ChatFlowHook.java) Bean，只实现需要的方法。第三方适配器建议放在 `infrastructure.hook`。以下是纯本地计数示例，不写业务数据：

```java
package com.huawei.it.ex.one.infrastructure.hook;

import com.huawei.it.ex.one.application.integration.hook.ChatFlowHook;
import com.huawei.it.ex.one.application.integration.hook.RunFinishedHookEvent;
import com.huawei.it.ex.one.domain.chat.ChatRunStatus;

import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.LongAdder;

@Component
public class CompletedRunCounter implements ChatFlowHook {
    private final LongAdder completed = new LongAdder();

    @Override
    public void onRunFinished(RunFinishedHookEvent event) {
        if (event.status() == ChatRunStatus.COMPLETED) {
            completed.increment();
        }
    }

    public long count() {
        return completed.sum();
    }
}
```

配置默认值见 [application.yml](../src/main/resources/application.yml)。接入后设置 `FINANCEEX_CHAT_FLOW_HOOK_ENABLED=true` 并重启。开关关闭时直接使用 NOOP。开启但未发现处理器时，发布器保持空闲；两种情况都不提取事件快照，也不建立钩子线程池或诊断线程。

发布器先注入业务服务，普通单例创建完成后再按 Spring 顺序一次性解析处理器。此时才判断监听器列表是否为空，避免漏掉稍后才能识别类型的 `ProxyFactoryBean` 产品。工厂需要在这一阶段向 Spring 暴露 `ChatFlowHook` 兼容类型。处理器可以注入 `ChatRunApplicationService` 等使用发布器的服务。初始化完成前和关闭后不接收新事件。

回调始终经过原 Bean 或代理。注册时不主动解包延迟代理；使用作用域代理时，目标必须能在后台工作线程中解析，不可依赖原 HTTP 请求作用域。避免在回调里触发同类业务写操作，造成事件递归。

| 配置（前缀 `financeex.chat-flow-hook.`） | 环境变量 | 默认值 | 含义 |
|---|---|---|---|
| `enabled` | `FINANCEEX_CHAT_FLOW_HOOK_ENABLED` | `false` | 是否启用分发 |
| `queue-capacity` | `FINANCEEX_CHAT_FLOW_HOOK_QUEUE_CAPACITY` | `256` | 每个 Bean 可等待的事件数，取值 1～4096，不含正在处理的一条 |
| `queue-wait-timeout` | `FINANCEEX_CHAT_FLOW_HOOK_QUEUE_WAIT_TIMEOUT` | `5s` | 每条事件允许排队的时间，正时长，不是处理器执行超时 |

**启动时校验容量。** 开关关闭时不执行钩子容量校验。开启后，即使没有监听器，单队列容量也必须在上述范围内。Spring 解析监听器后，在创建第一个 Worker 前检查 `queue-capacity × 监听器数量 ≤ 16384`。按实际注册的 Bean 数计算，同一代理的多个回调仍只占一个队列。

例如，默认容量 256 可注册 64 个监听器，容量 4096 可注册 4 个。若配置 4096 且注册 5 个监听器，总计需要 20480 个等待位置，服务会报错并停止启动。请调低容量或减少监听器后重启；服务不会自动缩容或只启用部分监听器。

两个上限均为固定保护值。每个队列创建时只按配置容量预分配引用数组，16384 是总槽位上限，不是预分配量，也不限制事件对象和线程占用的总内存。

## 触发点和字段

所有事件都通过 `event.context()` 暴露不可变的 `tenantId`、`userId`、`sessionId`、`runId`、`occurredAt`（采集时刻，Instant）及可空的 `turnTraceId`。Run 事件只采用归属、会话和 Run 均匹配的已有观测快照。Intent 事件不带 Trace ID，通过 Run 关联。缺少的字段不从请求 metadata 推断，不补发 SQL；无 Run 的同步路由调用可能没有 Run ID。

| 方法及事件 | 何时采集、何时可投递 | 除 context 外的字段 |
|---|---|---|
| `onRunStarted(RunStartedHookEvent)` | 普通、新版本及交互续跑成功插入 Run 后登记，准入事务提交后投递。不是插入前回调，也不等待 `run.started` 推送。 | `runMode`、`userMessageId`、`startedAt`、`routeType`、`agentCode`。准入时可能尚未选定目标。 |
| `onBeforeIntent(BeforeIntentHookEvent)` | 实际调用逻辑 Intent 路由之前采集并尝试入队。直连、复用 Binding、用例库直接命中或关掉识别而未调用时不发。重新意图重新采集，客户端内部 HTTP 重试不重复采集。 | `routeTrigger`、`userMessageId`。处理器可能在识别完成后才运行，不能用于拦截或改写输入。 |
| `onIntentRecorded(IntentRecordedHookEvent)` | 现有异步记录任务成功保存普通或模糊记录后投递。有事务时等提交；记录关闭、排队失败、写入失败或回滚不发。 | `recordId`、`intentId`、`intentName`、`status`、`confidence`、`accepted`、`routeType`、`routeAgentCode`、`latencyMs`。沿用记录值，模糊结果不代选候选。 |
| `onBeforeSkillInvoke(BeforeSkillInvokeHookEvent)` | 每次普通问答或 Ask User 续跑通过并发限制后、订阅 Runtime 业务流之前采集并尝试入队，不等处理器执行。 | `targetType`、`invocationType`、`skillId`、`roleName`、`routeSource`、`userMessageId`、`interactionId`。 |
| `onRunAsyncWaiting(RunAsyncWaitingHookEvent)` | DomainAgent 异步受理，执行状态提交为 ASYNC_WAITING 后投递。Run 仍可由回调、Stop 或超时恢复结束。 | `assistantMessageId`、`agentCode`、`expiresAt` |
| `onRunFinished(RunFinishedHookEvent)` | 实际写入终态且事务提交成功后投递。包括 `COMPLETED`、`WAITING_USER`、`FAILED`、`CANCELLED`。竞争失败、回滚、纯回放都不产生一次新结束。 | `status`、`startedAt`、`finishedAt`、`durationMs`、`routeType`、`agentCode`、`runtimeProvider`、`userMessageId`、`assistantMessageId`。仅 WAITING_USER 可带本次新建的 `interactionId` 和 `interactionType`。 |

耗时按本次 Run 的开始、结束时间计算，包含同一 Run 在后台执行的时间，不跨 Run 累加。关联消息 ID 只表示该 Run 已关联的记录，不证明有完整正文或业务成功。事件不携带原始问答、候选列表、原始响应、附件、请求头、Cookie 或整个业务对象。处理器不应依赖请求线程上下文。

## 技能调用前

[AgentRuntimeExecutor](../src/main/java/com/huawei/it/ex/one/application/service/runtime/AgentRuntimeExecutor.java) 在业务订阅边界采集。直连、Intent 命中、复用 Binding、候选切换、重新生成或拒答换技能只要发起新调用，就各采集一次。仅选路、附件校验拒绝、未订阅、并发许可不足、等待用户、Stop、历史 Resume、异步回调不产生这类事件。Runtime 内部的网络重试不重复采集。

| `targetType` | `skillId` | `roleName` |
|---|---|---|
| `DOMAIN_AGENT` | 最终领域技能 ID，问卷使用服务端恢复的原技能 | null |
| `RELAY_EXPERT` | null | 实际专家角色名，如 `national-cfo`。有绑定档案时优先使用档案，不使用候选前缀或消息展示 ID。 |
| `RELAY_DELEGATE` | null | null，不用 `NO_MATCH` 代替 |

`invocationType=QUERY` 表示普通业务问答，`interactionId` 为空。`QUESTIONNAIRE_RESPONSE` 表示 Ask User 回答或忽略，携带 ChatService 的 `interactionId`，不是下游审批号。两者均可通过 `routeSource` 和 `userMessageId` 关联路由来源及原用户消息。仅当执行器已有的观测上下文匹配租户、用户、会话和本次 Run 时才附带 `context.turnTraceId`，不补查或生成 ID。问卷答案、客户端 metadata 和下游会话均不进入事件。

例如领域技能 A 发出问卷，用户回答后 A 拒答，系统在同一续跑 Run 内改调 Relay 专家：

| Run | `invocationType` | `targetType` | `skillId` | `roleName` | `interactionId` |
|---|---|---|---|---|---|
| run_1 | QUERY | DOMAIN_AGENT | skill-a | null | null |
| run_2 | QUESTIONNAIRE_RESPONSE | DOMAIN_AGENT | skill-a | null | interaction_1 |
| run_2 | QUERY | RELAY_EXPERT | null | national-cfo | null |

三次调用关联同一个用户消息。**这是调用尝试，不是下游发送或成功回执。** 采集后仍可能连接失败或被取消。处理器异步执行，不能作为前置审批，也不能用 Run ID 或 Trace ID 合并这些调用。

## 生命周期示例

| 场景 | 按业务发生顺序列出 Run 事件 |
|---|---|
| 直连领域 Agent 回答 | A started → A finished(COMPLETED) |
| 意图澄清，再 Ask User，再回答 | A started → A finished(WAITING_USER, 澄清) → B started → B finished(WAITING_USER, 问卷) → C started → C finished(COMPLETED) |
| 等待用户时直接 Stop | A finished(WAITING_USER) 后只关闭等待项，不再发 A finished(CANCELLED)。若已有活动续跑 B，按 B 实际终态处理。 |
| 后台任务 | A started → A asyncWaiting → A finished(COMPLETED、FAILED 或 CANCELLED 之一)。异步受理不是结束。 |

一次整轮 Trace 可以跨越 A、B、C；不能按 Trace ID 对 Run 事件去重。本版没有 `onRunWaiting` 或整轮结束钩子。若只关注成功回答，按上例筛选 `COMPLETED`，不要把等待用户统计为回答成功。

## 投递边界

- [发布器](../src/main/java/com/huawei/it/ex/one/application/service/hook/DefaultChatFlowHookPublisher.java)同步提取白名单字段。业务事实在实际 Spring 事务中登记 `afterCommit`；无事务时在成功返回后直接尝试入队。存在实际事务却无法注册同步时丢弃，不提前投递。意图前置事件是调用尝试，不代表之后一定入库。
- 每个处理器独立单线程 FIFO、独立有界队列，仅保证本实例该处理器的入队顺序。意图记录本身异步，`onIntentRecorded` 可能晚于 `onRunFinished`。不同处理器和不同实例之间没有顺序保证。
- 队列满时丢弃新任务，出队时超时则跳过。不会回到业务线程同步执行，不补偿、不重试。慢处理器仍会阻塞自己的队列，访问外部服务需自行设置连接和请求期限。
- 进程退出或队列过载可能丢事件，不适合作为计费、强一致审计或可靠通知的唯一依据。外部接收方应自行幂等，例如结束事件用租户和 Run ID，记录事件用租户和记录 ID。不要仅按 Run ID 合并同一 Run 的多次意图识别。

## 故障与诊断

**连续 3 次加载失败后暂停 60 秒。** `LinkageError`（如 SDK 版本冲突）和 `ServiceConfigurationError`（如 `ServiceLoader` 找不到已声明的提供者）合并计算连续失败次数。其他处理器不受影响。

| 处理器 | 分发与熔断范围 |
|---|---|
| 普通 Bean 或能识别目标实现的代理 | 只分发已实现的回调；同一处理器共用熔断状态，触发后暂停该处理器全部回调。 |
| 无法识别具体实现的代理，例如只暴露 `ChatFlowHook` 接口的延迟代理 | 六种事件均可入队，包括目标未覆盖的默认空方法。每类回调独立熔断，仍共用该代理的单线程和有界队列。 |

- 熔断范围内的积压和冷却期事件丢弃，不补发。到期后只用该范围内下一条未过期的新事件探测；再遇加载失败立即重新暂停 60 秒。没有新事件时不主动探测。
- 同一熔断范围内，成功或普通 `RuntimeException` 会中断连续加载失败计数。普通异常仍计入 `handler_failed`。队列拒绝和过期不改变熔断状态。
- 例如，只有接口类型可见的代理连续三次执行 `onRunFinished` 加载失败，即使期间穿插了成功的 `onRunStarted`，仍会暂停结束回调。开始回调继续执行，不能替结束回调探测恢复。熔断不处理永久阻塞的调用，不吞掉 JVM 致命错误。

**所有处理器共享一个独立诊断线程。** 启用且有 N 个处理器时，每个实例最多有 N 个正常工作线程和 1 个 `chat-flow-hook-diagnostics` 线程。不使用聊天、观测或 Watchdog 的执行器。工作线程与诊断线程显式使用应用类加载器，不继承请求线程的 `InheritableThreadLocal`。

丢弃时只按固定原因递增计数，`afterCommit` 和意图识别前的提交线程不写钩子告警，也不逐次排队写日志。诊断线程每 60 秒按发布器和处理器分别汇总新增数量，无新增不输出。例如：

```text
WARN Chat flow hook dropped: component=com.example.IntentHook#1, queue_rejected=128, linkage_error=3, circuit_open=56
```

计数还包括 `capture_failed`、`no_synchronization`、`submit_failed`、`queue_expired`、`handler_failed`、`service_configuration_error` 和 `worker_uncaught`。诊断汇总不重置熔断状态。单个组件写告警时抛出 `RuntimeException`、`LinkageError` 或 `ServiceConfigurationError`，不影响同轮其他组件和后续周期。日志慢会推迟下一次汇总；写失败不重试，已清零的计数可能丢失，不保证停机前最后一批计数可见。

## 可执行 JAR 复验

JDK 21 下执行 `mvn package` 后，在项目根目录运行以下测试入口。它只启动钩子配置，通过 Boot 的嵌套 JAR 加载器验证应用类、资源、Jakarta Validation provider 和请求上下文隔离，不启动业务服务。

```sh
java -Dloader.path=target/test-classes \
  -Dloader.main=com.huawei.it.ex.one.application.service.hook.HookExecutableJarProbe \
  -cp target/FinanceEXChatService-1.0.0-RELEASE.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher
```
