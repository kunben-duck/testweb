# 用户最近使用的技能

ChatService 只写 `fin_ex_user_skill_usage_t`，不提供列表查询、删除接口或 Redis 缓存。
同一租户和归属用户在主站、各应用、各端和各会话中共用同一份最近使用记录。
表中每个目标只保留一行，不是调用流水，不能用于精确计费或审计调用次数。

## 记录时机

例外：[主动调用](proactive-runs.md)的首次 Run 及该 Run 内的所有自动改派均不更新最近技能。
该规则按服务端首次 Run 的订阅和 ID 隔离，用户在会话页回答问卷或再次提问仍按下表记录。

| 场景 | 处理 |
|---|---|
| DomainAgent 普通提问、问卷续跑 | WebClient 组装请求后，在调用底层 HTTP exchange 时记录实际出站的 `skillId`。 |
| Relay 专家 NEW、RESUME、问卷续跑 | 握手通过且本地出站队列接受 `chat_expert` 或 `approval-response` 后记录实际 Profile 的 `roleName`。 |
| 手动选择、意图命中、绑定直连、候选切换、拒答改派 | 以上述实际业务发送为准。A 拒答后调用 B，A 和 B 都记录。问卷仅在再次发出答案时刷新时间。 |
| 已发起后失败、超时、拒答、等待问卷、Stop | 保留已发起的使用，不等下游确认收到或回答成功。 |
| 仅推荐或选定路由、附件拦截、未订阅、Relay 握手失败、Delegate、保活、Stop 请求、异步结果回调 | 不产生新的使用记录。 |

`FULL` 和 `no-store` 使用相同规则。不保存聊天正文、问卷答案、附件、Cookie、会话或 Run ID。
不从历史回答回填；最终回答不能准确反映同一 Run 中的多次改派。

## 数据契约

| 列 | 写入与更新 |
|---|---|
| `id` | 经服务端 ID 生成器创建，重复使用及恢复不替换原主键。 |
| `tenant_id`、`user_id` | 可信租户和 `UserContext.ownerUserId()`。后者优先用全局用户 ID 字符串，缺失时用原用户 ID。 |
| `target_type`、`skill_id` | `DOMAIN_AGENT` 配实际技能 ID；`DOMAIN_EXPERT` 配最终角色名，不使用带路由前缀的候选 ID。 |
| `skill_name` | 预留可空字段。ChatService 插入和更新均不写，其他服务负责展示名称。 |
| `created_by`、`last_updated_by` | 首次均写可信 `globalUserId`（INT8）；更新仅写后者。缺失时绑定 NULL，不强转字符串用户 ID。 |
| `creation_date`、`last_update_date` | 显式写入调用发起时采集的 UTC 时间（无时区 TIMESTAMP，微秒精度）。重复使用仅刷新后者，不使用异步任务执行时间。 |
| `delete_flag` | `0` 有效，`1` 已删除。删除之后的新调用恢复同一行。 |

业务唯一约束为 `(tenant_id, user_id, target_type, skill_id)`。例：意图候选 `RE_national-cfo` 和手动选择的同一专家都写为
`DOMAIN_EXPERT / national-cfo`，与 `DOMAIN_AGENT / national-cfo` 分开。标识缺失或超长时跳过，不截断合并。

查询服务需同时按授权租户、用户和 `delete_flag = '0'` 过滤，再按 `last_update_date DESC` 排序。
删除服务需在同一条更新中将 `delete_flag` 置为 `1` 并将 `last_update_date` 写成 UTC 删除时间；
各写入方需统一时钟和精度。只有严格晚于记录时间的调用才能同时更新使用时间、更新人及有效标记。
时间相同则不更新。有效行没有时间时允许补齐，已删除行没有删除时间时不自动恢复。

例如 10:00:00 的调用延迟至 10:00:02 写入，若该行 10:00:01 已被删除，仍保持删除。10:05 再次使用则恢复，
保留原始主键、创建信息和技能名称。不记录删除时间就无法区分旧调用和新调用。

## 异步写入超时

配置按实例启动时读取，可使用完整属性名或对应的环境变量。两个期限彼此独立，不使用观测写入器的配置。

| 配置项 | 环境变量 | 默认值 | 生效范围 |
|---|---|---|---|
| `financeex.skill-usage.queue-wait-timeout` | `FINANCEEX_SKILL_USAGE_QUEUE_WAIT_TIMEOUT` | `5s` | 出队时检查排队时长，达到期限直接丢弃，不生成 ID、不开事务、不获取连接。 |
| `financeex.skill-usage.transaction-timeout` | `FINANCEEX_SKILL_USAGE_TRANSACTION_TIMEOUT` | `2s` | 每条有效记录在后台单独开启 Spring 事务（`REQUIRES_NEW`），仅包住一次 UPSERT。 |

两个值都必须为正，建议显式带单位。排队期限按纳秒比较，事务期限向上取整到秒，例如 `1500ms` 按 2 秒执行。
排队期限超出长整型纳秒范围、事务期限超出整型秒范围或格式错误时，启动校验失败。

Mapper 不再固定 SQL 超时，MyBatis 按事务剩余时间设置 JDBC 语句超时。事务失败时由后台线程处理，不向聊天调用方传播。
排队、连接池获取连接及事务执行的等待分别控制。出队检查不会主动清空阻塞期间的队列，事务超时也不保证驱动立即取消或连接按时归还。
上线前需在目标 openGauss 环境验证行锁等待、取消和连接归还。

## 发布和故障处理

- 新环境使用[初始化脚本](../src/main/resources/db/init-20260718.sql)。现有环境尚无此表时，部署前由 DBA 在业务 schema 执行[增量建表脚本](../src/main/resources/db/incremental-20261212-user-skill-usage.sql)。
- 如已存在旧版表，`CREATE TABLE IF NOT EXISTS` 不会补列或改约束。先核实存量租户和目标类型，再单独升级表及索引，替换原 `(user_id, skill_id)` 唯一约束；不能与新唯一约束并存。部署前在目标 openGauss 上验证 UTC 时间和冲突更新。
- 每实例独立单线程、最多 256 个排队任务。每次异步写入一条 UPSERT，不先查询，不占用聊天线程等待数据库，但写入仍使用业务数据源。提交不等待写完，紧接着查询可能看到旧时间。
- 队列满、排队过期、ID 生成失败、数据库错误或进程关闭时可漏记，不重试、不回退到同步写。后台写线程在处理结束后每分钟最多汇总一次拒绝数（`rejected`）、排队过期数（`queueExpired`）和写入失败数（`writeFailures`），不输出问答或身份信息。下一次实际使用会重新尝试记录。
