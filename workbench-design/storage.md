# openGauss 持久化设计

本页是拟议的 openGauss 表设计。EX-Workbench 单服务内包含 Manager 和 Runner。Manager 维护业务记录，Runner 领取已登记的根 Run，并调用根任务选定的 SuperAgent（EX Supervisor 或指定领域 Agent）。每次启动或恢复 SuperAgent 记一行 Run。计划、步骤进展及结果由 SuperAgent 上报，Manager 按根任务展开为可查询的树；SuperAgent 内部调用协作 Agent 的次数和顺序由它自己管理。

**字段记法**：ID、业务键默认 `NVARCHAR2(128)`，枚举 `NVARCHAR2(32)`，序号/版本 `BIGINT`，计数 `INTEGER`，布尔 `BOOLEAN`，时间 `TIMESTAMPTZ`，摘要指纹 `CHAR(64)`；`*_json` 是应用按版本验证的 UTF-8 结构化 JSON，以 TEXT 保存。下文 `?` 表示可空。可变实体均含 `creation_date,last_update_date`；追加账本仅含 `creation_date`。名字/标题最长 300 字，描述/进展简述最多 1000 字。不可变业务 ID 服务端生成。所有业务读取从可信 tenant 开始；子表从所属 task/run 验证租户。涉及 app、user 或外部 ID 的唯一键不能默认跨租户。

## 一、当前任务与关系

| 物理表 | 列（除上述审计时间） | 主键、约束与索引 | 写入与读取 |
| --- | --- | --- | --- |
| `fin_ex_wb_task_t` | `task_id,tenant_id,root_task_id,parent_task_id?,group_id?,step_key?,sort_order,app_id,app_name,locale,business_code?,title,description?,labels_json,owner_id,responsible_agent_id?,responsible_agent_name?,agent_kind?,collaborators_json,executors_json,skills_json,agent_execution_status,context_ref?,extension_json,schema_version?,creator_kind,creator_id,creator_name,status,status_note?,progress_note?,result_summary?,result_ref?,version,tree_seq?,plan_version?,plan_ref?,active_run_id?,plan_start_at?,plan_end_at?,started_at?,finished_at?,removed_at?,deleted_at?` | PK task_id；步骤 UQ(root_task_id,step_key)，历史已移除键保留；索引(tenant_id,owner_id,creation_date,task_id)、(tenant_id,app_id,creation_date,task_id)、(root_task_id,parent_task_id,sort_order,task_id) | 根行的 root_task_id 等于自身，建单时绑定唯一 SuperAgent 的类型和业务 ID。只有根行维护 tree_seq、plan_version、plan_ref 和 active_run_id。计划中的每个步骤也有稳定 task_id，Manager 按 step_key 写入或更新展示节点。步骤的执行方和结果按上报内容展示。removed_at 标记移出计划，deleted_at 标记逻辑删除。 |
| `fin_ex_wb_task_group_t` | `group_id,parent_task_id,group_key,name,sort_order,removed_at?` | PK group_id；UQ(parent_task_id,group_key)；索引(parent_task_id,sort_order) | Manager 投影 SuperAgent 上报的计划分组。步骤所属分组须与步骤同父；删除非空组须在同次计划更新中移出或移除成员。 |
| `fin_ex_wb_task_member_t` | `task_id,user_id,permissions_json,revoked_at?` | PK(task_id,user_id)；索引(user_id,task_id) | 负责人以主表为准；成员变更维护授权，列表按当前用户匹配。子任务可收窄授权，不能绕过根的入场权限。撤权后同一连接重新授权或断订。 |
| `fin_ex_wb_task_session_t` | `task_id,session_id,tenant_id,user_id,relation_kind,detached_at?` | PK(task_id,session_id)；索引(tenant_id,user_id,task_id)；每会话最多一个有效任务关联，每人每任务最多一个默认有效入口（条件唯一或同事务等价约束） | 对话建单或首次打开任务私聊时插入；并发打开取同一默认入口。SOURCE/PERSONAL 都是私聊，不授予其他成员读取权；解绑不停止任务。 |
| `fin_ex_wb_task_schema_t` | `tenant_id,app_id,schema_version,dictionary_json,published_at` | PK(tenant_id,app_id,schema_version) | 接入时发布具名字段、类型、过滤能力、可见范围和业务语义；旧任务保留版本。 |
| `fin_ex_wb_task_ext_value_t` | `task_id,field_key,ordinal,value_kind,text_value?,number_value?,time_value?,bool_value?` | PK(task_id,field_key,ordinal)；仅为开放筛选/排序的类型建 (field_key,typed_value,task_id) 索引 | task.extension_json 保存原结构，按已发布字典在同事务重建**变更字段**查询投影。数值用 NUMERIC；每行恰有一种类型的值，避免按字符排金额。 |

根任务可无步骤。所有步骤的 parent_task_id、group_id 都必须属于同一棵树，树内禁止环。步骤在同父范围内可移组；次序相同时按稳定 ID 排序。例如初次接受 `plan.updated` 时，(T100, recon) 和 (T100, voucher) 可以分别得到展示 ID T101、T102。此后的计划修订、人工恢复和重连都复用这两个映射。SuperAgent 以根任务 T100 和步骤键上报 `step.updated`，Manager 在同一根范围内找到对应行。根行的 active_run_id 只能指向本根的 Run，Manager 在锁内按旧值条件占用或释放。步骤行的 active_run_id 必须为空。

task 的补充列 `optional BOOLEAN NOT NULL DEFAULT FALSE` 表示步骤可否显式跳过，`skip_reason?` 保存 SuperAgent 上报的原因，根恒为非可选。修订计划保留已执行步骤的历史，仍有有效待办的步骤须先处理待办再移除。时间只保存时点，API 以北京时间到分钟收发计划值。

## 二、根 Run、上下文与人工待办

| 物理表 | 列 | 主键、约束与索引 | 写入与读取 |
| --- | --- | --- | --- |
| `fin_ex_wb_task_run_t` | `run_id,task_id,previous_run_id?,trigger_kind,trigger_key,agent_id,skill_id?,downstream_session_id,message_id,context_id,status,runner_id?,fence,lease_until?,last_control_seq,archived_output_seq,last_output_seq_at_close?,resume_ref?,ended_reason?,started_at?,ended_at?` | PK run_id；UQ(task_id,trigger_key)；索引(task_id,creation_date,run_id)、(status,lease_until)。task_id 必须指向根，每根最多一条活动 Run | Manager 登记启动或获准的恢复/重试轮次。Runner 组件认领并续租，调用根绑定的 SuperAgent。agent_id 与根绑定相符，skill_id 记录适配器使用的技能（如有）。同一任务续跑沿用该 SuperAgent 和下游会话；previous_run_id 指向同一根的上轮。 |
| `fin_ex_wb_task_context_t` | `context_id,task_id,subject_scope_json,objective,input_refs_json,conversation_refs_json,environment_json,policy_version,expires_at?` | PK context_id；索引(task_id,creation_date)；限根任务 | Manager 按根任务和本轮 SuperAgent 的授权生成上下文快照，恢复时复核有效性及当前文件访问权。凭据运行时换取，库中只存受控引用。步骤结果引用随步骤投影保存；内部依赖与委派材料由 SuperAgent 管理。 |
| `fin_ex_wb_task_wait_t` | `task_id,interaction_id,source_run_id,step_key?,resume_ref,prompt_json,audience_json,status,answer_json?,answered_by?,answered_at?,resume_run_id?,expires_at?` | PK(task_id,interaction_id)；UQ(resume_run_id)；索引(task_id,status)。task_id 为根，同根 V1 最多一个 OPEN 待办，两个 Run 均须属于本根 | human.input_required 与挂起根任务、结束本轮同事务。step_key 可关联该根下的问题步骤，(task_id, step_key) 须能在本根的步骤映射中解析。回答时验证问题受理范围及关联步骤权限，条件 OPEN→ANSWERED，并登记一次返回原 SuperAgent 的新 Run。问卷和答案私有，公开事件只发待办引用。过期或终止使待办失效。 |

同一部署单元的多个 EX-Workbench 实例各自运行 Manager 和 Runner。Run 的 `runner_id, fence, lease_until` 用来隔离实例故障切换时的旧持有者。受理结果未知时先向原 SuperAgent 核实，租约到期不会触发重复的非幂等业务请求。`resume_ref` 绑定根任务、原 SuperAgent、下游会话和来源 Run，恢复时另行校验调用权。

## 三、事件、根 Run 执行与历史输出

| 物理表 | 列 | 主键、约束与索引 | 写入与读取 |
| --- | --- | --- | --- |
| `fin_ex_wb_task_request_t` | `tenant_id,principal_scope,app_id,operation,request_key,request_hash,task_id,response_code,response_json` | PK(tenant_id,principal_scope,app_id,operation,request_key) | 幂等回执与实际写同事务。建单 principal_scope 固定为该授权应用，故唯一业务范围是 tenant+app+requestId；操作使用鉴权主体且键中含 taskId。先鉴权，再允许读旧回执。 |
| `fin_ex_wb_task_inbox_t` | `run_id,seq,event_id,frame_type,payload_hash,result_json` | PK(run_id,seq)；UQ(run_id,event_id) | 已处理的**控制帧**同事务记结果（含拒绝的业务冲突）；按指纹去重。展示帧靠热流与归档批次的来源帧映射去重，不逐条插入本表。 |
| `fin_ex_wb_task_event_t` | `root_task_id,tree_seq,task_id,node_version,run_id?,change_type,public_delta_json,actor_kind,actor_id` | PK(root_task_id,tree_seq)；索引(task_id,tree_seq) | 建单、计划、成员、节点状态等在同事务生成树版本，用于跨实例增量订阅。批计划一行含多项变化；无权限的增量只发游标占位，绝不存答案/文件 URL 到公开 delta。 |
| `fin_ex_wb_task_outbox_t` | `outbox_id,dedupe_key,kind,task_id,run_id?,tree_seq?,payload_ref,status,attempts,next_at,lease_until?,published_at?` | PK outbox_id；UQ dedupe_key；索引(status,next_at) | 同事务登记根 Run 的执行意图或待发布的树事件。提交后本服务实例可唤醒内部 Runner 或发布状态流；唤醒失败可重新扫描，按 runId 或 (root,treeSeq) 去重。 |
| `fin_ex_wb_task_output_t` | `run_id,first_output_seq,last_output_seq,source_map_json,events_json,visibility_ref?,expires_at?` | PK(run_id,first_output_seq)；约束区间无重叠、首尾有序；索引(run_id,last_output_seq) | 连续热流异步归档成批。source_map 保留来源 seq、hash 及一对多展示范围，events 是归一化可回放输出。仅在正文/Parts 与水位已提交后才允许回收过期回放。 |
| `fin_ex_wb_task_part_t` | `run_id,part_order,step_key?,kind,source_type,content_text?,payload_json?,visibility_ref?,first_output_seq,last_output_seq` | PK(run_id,part_order)；索引(run_id,step_key,part_order) | 归档器写入有序正文、过程摘要、工具和卡片，只归并同一展示范围的相邻增量。带 step_key 的内容归属对应步骤，可从根 Run 按键过滤；未标记内容归属根。步骤摘要单独保存在步骤行的 result_summary。 |
| `fin_ex_wb_task_audit_t` | `audit_id,tenant_id,task_id?,run_id?,actor_kind,actor_id,action,object_type,object_id,decision,reason_code?,request_ref?` | PK audit_id；索引(tenant_id,task_id,creation_date,audit_id) | 记录谁对什么做了什么；和公开树事件、执行输出分开。拒绝无需虚造业务版本；不存令牌、原始问答正文。 |

## 事务、并发和保留

1. 控制写按根任务 → 相关步骤（稳定 taskId 顺序）→ 根 Run → wait 的顺序加锁；在锁内复核根绑定的 SuperAgent、Run 租约、事件归属、版本和终态。仅状态/计划变动争用树游标，逐 token 输出不锁根任务。
2. 建单 = request + task + 必需成员/来源会话 + event + audit + outbox；允许无 Run。接收控制帧 = inbox + 根或步骤投影 + 必要的 event/outbox/audit；重复输入不再增加版本。有业务冲突不能提交一半计划或一半结果。
3. Q1 答案事务认领 T100 的待办（可标记 recon），保存受限答案，并以待办唯一恢复键登记 R_A2 及 outbox、event、audit。R_A2 关联 R_A1 和其恢复点 K_A1。步骤完成只更新投影；只有绑定的 SuperAgent 显式上报 task.completed，Manager 才校验本轮和待办、计划的一致性并提交整单结果。所有通知在事务提交后发送。
4. 输出 = Runner 向 Redis 原子地检查 fence、来源键和指纹，追加展示事件并分配该 Run 的 outputSeq。归档器只接受连续区间；事务写 output、更新/追加 part 和 run.archived_output_seq，提交后再确认消费。多实例重复消费按区间和摘要幂等，归档不重放业务控制。
5. 撤权或终止使相关写权限失效，Manager 对历史和实时读取都按当前授权过滤，含步骤标记的数据还要核验步骤可见范围；热平面失去租约镜像或无法确证时停止追加。保护不可依赖仅在订阅时鉴权。Redis 与 openGauss 不构成分布式原子事务。
6. 配置保留须分开：热输出、DB 回放、长期 Parts、控制去重/审计、文件各有期限。保留期内不得裁剪唯一未归档副本；积压逼近预算时背压、暂停准入或显式告警。输出回收不得导致旧控制重发；过期 Run 拒绝写入，不以清掉 inbox 恢复资格。

**检查点归属**：run 另存 `archive_checkpoint_json?`，与连续归档水位、Parts 同次更新。热平面每次追加都同时登记已处理的来源 seq/hash、展示序号区间及解析器状态（零展示也记输入进度），以免重连后重复拼接拆开的正文/过程标签。重建时从最近持久化检查点接回未归档尾部；若唯一的原始尾部已经丢失且 Agent 不可补发，记录缺口，不声称可从正文还原解析状态。控制请求用 request/audit 登记 commandId、目标、pending/acknowledged/local-only 及原回执（request 补充 `command_id?,control_state?,last_update_date`）；根任务的命令受理结果与最终业务状态可分别查询。
