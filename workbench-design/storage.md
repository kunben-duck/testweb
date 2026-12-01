# openGauss 持久化设计

新逻辑模型，不是现网表盘点或可执行 DDL。**父任务、子任务、孙任务都是任务主表的一行**。分组只影响展示，不是执行主体；一次 Agent 调用才写一行 Run。可先在同一库中以事务提供一致性，不为每个百分比或文本增量复制整份任务。

**字段记法**：ID、业务键默认 `NVARCHAR2(128)`，枚举 `NVARCHAR2(32)`，序号/版本 `BIGINT`，计数 `INTEGER`，布尔 `BOOLEAN`，时间 `TIMESTAMPTZ`，摘要指纹 `CHAR(64)`；`*_json` 是应用按版本验证的 UTF-8 结构化 JSON，以 TEXT 保存。下文 `?` 表示可空。可变实体均含 `creation_date,last_update_date`；追加账本仅含 `creation_date`。名字/标题最长 300 字，描述/进展简述最多 1000 字。不可变业务 ID 服务端生成。所有业务读取从可信 tenant 开始；子表从所属 task/run 验证租户。涉及 app、user 或外部 ID 的唯一键不能默认跨租户。

## 一、当前任务与关系

| 物理表 | 列（除上述审计时间） | 主键、约束与索引 | 写入与读取 |
| --- | --- | --- | --- |
| `fin_ex_wb_task_t` | `task_id,tenant_id,root_task_id,parent_task_id?,group_id?,child_key?,sort_order,app_id,app_name,locale,business_code?,title,description?,labels_json,owner_id,responsible_agent_id,responsible_agent_name,agent_kind,collaborators_json,executors_json,skills_json,agent_execution_status,context_ref?,extension_json,schema_version?,creator_kind,creator_id,creator_name,status,status_note?,progress_note?,result_summary?,result_ref?,version,tree_seq,assignment_version,plan_version,plan_ref?,active_run_id?,plan_start_at?,plan_end_at?,started_at?,finished_at?,removed_at?,deleted_at?` | PK task_id；UQ(parent_task_id,child_key)；同一父任务内禁止复用已移除键。索引(tenant_id,owner_id,creation_date,task_id)、(tenant_id,app_id,creation_date,task_id)、(root_task_id,parent_task_id,sort_order,task_id) | 建单/规划子项插入；业务同步更新对应节点。根的 root_task_id 是自身；只有根的 tree_seq 用作树事件游标；version 是节点版本。active_run_id 的占用/释放须在锁内 CAS。removed_at 是移出计划，deleted_at 是用户逻辑删除。历史输出保留。 |
| `fin_ex_wb_task_group_t` | `group_id,parent_task_id,group_key,name,sort_order,removed_at?` | PK group_id；UQ(parent_task_id,group_key)；索引(parent_task_id,sort_order) | 父计划增删改分组；子节点只能挂在同一父的分组下；删除非空组须在同批移组或移除全部成员。 |
| `fin_ex_wb_task_member_t` | `task_id,user_id,permissions_json,revoked_at?` | PK(task_id,user_id)；索引(user_id,task_id) | 负责人以主表为准；成员变更维护授权，列表按当前用户匹配。子任务可收窄授权，不能绕过根的入场权限。撤权后同一连接重新授权或断订。 |
| `fin_ex_wb_task_session_t` | `task_id,session_id,tenant_id,user_id,relation_kind,detached_at?` | PK(task_id,session_id)；索引(tenant_id,user_id,task_id)；每会话最多一个有效任务关联，每人每任务最多一个默认有效入口（条件唯一或同事务等价约束） | 对话建单或首次打开任务私聊时插入；并发打开取同一默认入口。SOURCE/PERSONAL 都是私聊，不授予其他成员读取权；解绑不停止任务。 |
| `fin_ex_wb_task_schema_t` | `tenant_id,app_id,schema_version,dictionary_json,published_at` | PK(tenant_id,app_id,schema_version) | 接入时发布具名字段、类型、过滤能力、可见范围和业务语义；旧任务保留版本。 |
| `fin_ex_wb_task_ext_value_t` | `task_id,field_key,ordinal,value_kind,text_value?,number_value?,time_value?,bool_value?` | PK(task_id,field_key,ordinal)；仅为开放筛选/排序的类型建 (field_key,typed_value,task_id) 索引 | task.extension_json 保存原结构，按已发布字典在同事务重建**变更字段**查询投影。数值用 NUMERIC；每行恰有一种类型的值，避免按字符排金额。 |

任务、分组顺序可相同，以稳定 ID 做次排序。父外键、根归属、group 的同父条件和 active_run 的同任务条件均需约束；移动只允许同父移组，禁止将节点移到祖先/兄弟分支或形成环。时间只保存时点，API 以北京时间到分钟收发计划值。

补充列：task 的 `optional BOOLEAN NOT NULL DEFAULT FALSE` 表示当前计划项可否显式跳过；`skip_reason?` 保存核准原因。根恒为非可选。删除或跳过依赖中的节点须先解决父的等待条件，不能让 join 永久等待一个已移走的节点。

## 二、Run、依赖、上下文与人工

| 物理表 | 列 | 主键、约束与索引 | 写入与读取 |
| --- | --- | --- | --- |
| `fin_ex_wb_task_run_t` | `run_id,task_id,previous_run_id?,trigger_kind,trigger_key,agent_id,skill_id,assignment_version,downstream_session_id,message_id,context_id,status,runner_id?,fence,lease_until?,last_control_seq,archived_output_seq,last_output_seq_at_close?,resume_ref?,ended_reason?,started_at?,ended_at?` | PK run_id；UQ(task_id,trigger_key)；索引(task_id,creation_date,run_id)、(status,lease_until)。每节点最多一个活动执行 | START、人工恢复或子项汇合先登记 QUEUED；Runner 认领/续租，Server 核验当前 fence 后变更控制状态。Run 与业务状态分开。归档器只推进连续水位；成功/等待出口记录最后输出边界。 |
| `fin_ex_wb_task_context_t` | `context_id,task_id,assignment_version,subject_scope_json,objective,input_refs_json,conversation_refs_json,environment_json,child_result_refs_json,policy_version,expires_at?` | PK context_id；索引(task_id,creation_date) | 派发前生成不可变授权上下文；人工恢复可沿用仍有效的快照。凭据运行时换取，不存 Cookie；同一文件授权可撤销，持有旧快照不等于仍可读取。 |
| `fin_ex_wb_task_join_t` | `parent_run_id,child_task_id,ordinal,mode,dispatch_state,child_result_ref?,satisfied_at?` | PK(parent_run_id,child_task_id)；索引(child_task_id,dispatch_state)。父 Run 对应一批等待条件 | 启动申请被接受时固化本批依赖；子项显式成功后逐项满足。左边为发出计划的 R_A1，不是下一轮 R_A2。恢复父的 trigger_key 固定为 join:R_A1。 |
| `fin_ex_wb_task_wait_t` | `task_id,interaction_id,source_run_id,agent_id,assignment_version,resume_ref,prompt_json,audience_json,status,answer_json?,answered_by?,answered_at?,resume_run_id?,expires_at?` | PK(task_id,interaction_id)；UQ(resume_run_id)；索引(task_id,status)。同一节点 V1 仅一个 OPEN 待办 | 收到 human.input_required 与停本轮同事务插入；回答时条件 OPEN→ANSWERED 并创建恢复 Run。问卷/授权/原始答案为私有数据，公开事件只发待办引用。过期、终止、换人均可使旧待办失效。 |

`assignment_version` 隔离责任 Agent 交接，`fence` 隔离同一 Run 多个 Runner 的租约，两者不可互换。发 HTTP 后受理结果未知不能仅因租约到期就发第二次非幂等业务请求。上下文与结果分开：上轮已返回的 `resume_ref` 绑定本技能、下游会话、任务和来源 Run；它不是授权凭证。

## 三、事件、可靠派发和历史输出

| 物理表 | 列 | 主键、约束与索引 | 写入与读取 |
| --- | --- | --- | --- |
| `fin_ex_wb_task_request_t` | `tenant_id,principal_scope,app_id,operation,request_key,request_hash,task_id,response_code,response_json` | PK(tenant_id,principal_scope,app_id,operation,request_key) | 幂等回执与实际写同事务。建单 principal_scope 固定为该授权应用，故唯一业务范围是 tenant+app+requestId；操作使用鉴权主体且键中含 taskId。先鉴权，再允许读旧回执。 |
| `fin_ex_wb_task_inbox_t` | `run_id,seq,event_id,frame_type,payload_hash,result_json` | PK(run_id,seq)；UQ(run_id,event_id) | 已处理的**控制帧**同事务记结果（含拒绝的业务冲突）；按指纹去重。展示帧靠热流与归档批次的来源帧映射去重，不逐条插入本表。 |
| `fin_ex_wb_task_event_t` | `root_task_id,tree_seq,task_id,node_version,run_id?,change_type,public_delta_json,actor_kind,actor_id` | PK(root_task_id,tree_seq)；索引(task_id,tree_seq) | 建单、计划、成员、节点状态等在同事务生成树版本，用于跨实例增量订阅。批计划一行含多项变化；无权限的增量只发游标占位，绝不存答案/文件 URL 到公开 delta。 |
| `fin_ex_wb_task_outbox_t` | `outbox_id,dedupe_key,kind,task_id,run_id?,tree_seq?,payload_ref,status,attempts,next_at,lease_until?,published_at?` | PK outbox_id；UQ dedupe_key；索引(status,next_at) | 同事务写派发/状态发布意图。提交后扫待发送或租约到期项；可能重复投递，接收者据 runId 或 (root,treeSeq) 去重；唤醒失败可再扫描。 |
| `fin_ex_wb_task_output_t` | `run_id,first_output_seq,last_output_seq,source_map_json,events_json,visibility_ref?,expires_at?` | PK(run_id,first_output_seq)；约束区间无重叠、首尾有序；索引(run_id,last_output_seq) | 连续热流异步归档成批。source_map 保留来源 seq、hash 及一对多展示范围，events 是归一化可回放输出。仅在正文/Parts 与水位已提交后才允许回收过期回放。 |
| `fin_ex_wb_task_part_t` | `run_id,part_order,kind,source_type,content_text?,payload_json?,visibility_ref?,first_output_seq,last_output_seq` | PK(run_id,part_order) | 归档器同事务更新有序正文、可展示过程摘要、工具和卡片，合并相邻增量。长期详情按页重组；末条正文不是整步摘要，步骤摘要在 task.result_summary。 |
| `fin_ex_wb_task_audit_t` | `audit_id,tenant_id,task_id?,run_id?,actor_kind,actor_id,action,object_type,object_id,decision,reason_code?,request_ref?` | PK audit_id；索引(tenant_id,task_id,creation_date,audit_id) | 记录谁对什么做了什么；和公开树事件、执行输出分开。拒绝无需虚造业务版本；不存令牌、原始问答正文。 |

## 事务、并发和保留

1. 控制写统一锁顺序：根任务 → 相关节点（稳定 taskId 顺序）→ Run → join/wait；在锁内复核归属、版本、当前 Agent、活动 Run、租约 fence 和终态。仅状态/计划变动争用树游标，逐 token 输出不锁根任务。
2. 建单 = request + task + 必需成员/来源会话 + event + audit + outbox；允许无 Run。接收控制帧 = inbox + 业务行 + 必要的 event/outbox/audit；重复输入不再增加版本。有业务冲突不能提交一半计划或一半结果。
3. 答案 = 条件认领 wait + 保存受限答案 + 一条恢复 Run + outbox + event/audit；B/C 汇合 = 锁 join 和父，满足整批后以唯一 trigger_key 建一条父 Run。退回事务不会发 WS 或 HTTP。
4. 输出 = Runner 向 Redis 原子地检查 fence、来源键和指纹，追加展示事件并分配该 Run 的 outputSeq。归档器只接受连续区间；事务写 output、更新/追加 part 和 run.archived_output_seq，提交后再确认消费。多实例重复消费按区间和摘要幂等，归档不重放业务控制。
5. 变更权限/终止先封禁旧代次，Server 对外读始终按当前授权及活动代次过滤；热平面失去租约镜像或无法确证时停止追加。保护不可依赖仅在订阅时鉴权。Redis 与 openGauss 不构成分布式原子事务。
6. 配置保留须分开：热输出、DB 回放、长期 Parts、控制去重/审计、文件各有期限。保留期内不得裁剪唯一未归档副本；积压逼近预算时背压、暂停准入或显式告警。输出回收不得导致旧控制重发；过期 Run 拒绝写入，不以清掉 inbox 恢复资格。

**检查点归属**：run 另存 `archive_checkpoint_json?`，与连续归档水位、Parts 同次更新。热平面每次追加都同时登记已处理的来源 seq/hash、展示序号区间及解析器状态（零展示也记输入进度），以免重连后重复拼接拆开的正文/过程标签。重建时从最近持久化检查点接回未归档尾部；若唯一的原始尾部已经丢失且 Agent 不可补发，记录缺口，不声称可从正文还原解析状态。控制请求用 request/audit 登记 commandId、目标、pending/acknowledged/local-only 及原回执（request 补充 `command_id?,control_state?,last_update_date`）；受理命令和最终 Node 状态分开查。
