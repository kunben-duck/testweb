-- 在已安装工作台任务域的业务 schema 中执行。
BEGIN;

CREATE TABLE IF NOT EXISTS fin_ex_wb_calendar_t (
    calendar_id NVARCHAR2(64) NOT NULL,
    tenant_id NVARCHAR2(128) NOT NULL,
    app_id NVARCHAR2(128) NOT NULL,
    calendar_name NVARCHAR2(300) NOT NULL,
    created_by NVARCHAR2(128) NOT NULL,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_calendar_pk PRIMARY KEY (calendar_id),
    CONSTRAINT wb_calendar_uk_scope UNIQUE (tenant_id, app_id, calendar_id)
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_activity_t (
    activity_id NVARCHAR2(64) NOT NULL,
    calendar_id NVARCHAR2(64) NOT NULL,
    tenant_id NVARCHAR2(128) NOT NULL,
    app_id NVARCHAR2(128) NOT NULL,
    name NVARCHAR2(300) NOT NULL,
    start_time TIMESTAMPTZ NOT NULL,
    end_time TIMESTAMPTZ NOT NULL,
    participant_json TEXT NOT NULL,
    activity_owner NVARCHAR2(128),
    created_by NVARCHAR2(128) NOT NULL,
    content TEXT,
    extensions_json TEXT,
    agent_id NVARCHAR2(128) NOT NULL,
    task_detail TEXT NOT NULL,
    trigger_at TIMESTAMPTZ NOT NULL,
    arranger_id NVARCHAR2(128),
    delegation_ref TEXT,
    task_owner_id NVARCHAR2(128),
    creation_chat_skill_id NVARCHAR2(128),
    version BIGINT NOT NULL DEFAULT 1,
    dispatch_status NVARCHAR2(32) NOT NULL DEFAULT 'PENDING',
    trigger_id NVARCHAR2(64),
    dispatch_skill_id NVARCHAR2(128),
    dispatch_skill_source NVARCHAR2(32),
    dispatch_agent_id NVARCHAR2(128),
    dispatch_owner_id NVARCHAR2(128),
    dispatch_task_detail TEXT,
    session_id NVARCHAR2(64),
    run_id NVARCHAR2(64),
    lease_owner NVARCHAR2(128),
    lease_version BIGINT NOT NULL DEFAULT 0,
    lease_until TIMESTAMPTZ,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMPTZ,
    first_sent_at TIMESTAMPTZ,
    error_code NVARCHAR2(128),
    task_id NVARCHAR2(64),
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_activity_pk PRIMARY KEY (activity_id),
    CONSTRAINT wb_activity_uk_trigger UNIQUE (trigger_id),
    CONSTRAINT wb_activity_uk_task UNIQUE (task_id),
    CONSTRAINT wb_activity_fk_calendar FOREIGN KEY (tenant_id, app_id, calendar_id) REFERENCES fin_ex_wb_calendar_t (tenant_id, app_id, calendar_id),
    CONSTRAINT wb_activity_fk_task FOREIGN KEY (task_id, tenant_id) REFERENCES fin_ex_wb_task_t (task_id, tenant_id),
    CONSTRAINT wb_activity_ck_link CHECK ((task_id IS NULL AND dispatch_status <> 'TASK_CREATED')
        OR (task_id IS NOT NULL AND trigger_id IS NOT NULL AND dispatch_status = 'TASK_CREATED'))
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_calendar_reg_t (
    tenant_id NVARCHAR2(128) NOT NULL,
    app_id NVARCHAR2(128) NOT NULL,
    request_id NVARCHAR2(128) NOT NULL,
    calendar_id NVARCHAR2(64) NOT NULL,
    payload_hash NVARCHAR2(64) NOT NULL,
    ack_json TEXT NOT NULL,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_cal_reg_pk PRIMARY KEY (tenant_id, app_id, request_id),
    CONSTRAINT wb_cal_reg_fk_calendar FOREIGN KEY (tenant_id, app_id, calendar_id) REFERENCES fin_ex_wb_calendar_t (tenant_id, app_id, calendar_id)
);

CREATE INDEX IF NOT EXISTS ix_wb_calendar_list ON fin_ex_wb_calendar_t (tenant_id, calendar_id);
CREATE INDEX IF NOT EXISTS ix_wb_activity_reminders ON fin_ex_wb_activity_t (tenant_id, calendar_id, start_time, activity_id);
CREATE INDEX IF NOT EXISTS ix_wb_activity_due ON fin_ex_wb_activity_t (dispatch_status, trigger_at, activity_id);
CREATE INDEX IF NOT EXISTS ix_wb_activity_retry ON fin_ex_wb_activity_t (dispatch_status, next_retry_at, activity_id);
CREATE INDEX IF NOT EXISTS ix_wb_activity_lease ON fin_ex_wb_activity_t (dispatch_status, lease_until, activity_id);
CREATE INDEX IF NOT EXISTS ix_wb_activity_link_pending ON fin_ex_wb_activity_t (trigger_at, activity_id)
    WHERE task_id IS NULL AND run_id IS NOT NULL AND (error_code IS NULL OR error_code <> 'TASK_OWNERSHIP_CONFLICT');

COMMENT ON TABLE fin_ex_wb_calendar_t IS '租户共享日历，日程继承日历的租户和应用';
COMMENT ON COLUMN fin_ex_wb_calendar_t.calendar_id IS '服务端生成的稳定日历 ID';
COMMENT ON COLUMN fin_ex_wb_calendar_t.tenant_id IS '可信租户，卡片共享边界';
COMMENT ON COLUMN fin_ex_wb_calendar_t.app_id IS '日历所属应用，登记时据此确定批次应用';
COMMENT ON COLUMN fin_ex_wb_calendar_t.calendar_name IS '卡片名称，允许同名';
COMMENT ON COLUMN fin_ex_wb_calendar_t.created_by IS '登录建卡用户，作为日程默认安排人，不作为可见性条件';
COMMENT ON COLUMN fin_ex_wb_calendar_t.creation_date IS '首次写入时刻';
COMMENT ON COLUMN fin_ex_wb_calendar_t.last_update_date IS '最后有效写入时刻';

COMMENT ON TABLE fin_ex_wb_activity_t IS '一条日程一次触发，直接关联一个已确认的工作台任务';
COMMENT ON COLUMN fin_ex_wb_activity_t.activity_id IS '服务端生成的稳定日程 ID';
COMMENT ON COLUMN fin_ex_wb_activity_t.calendar_id IS '所属日历 ID';
COMMENT ON COLUMN fin_ex_wb_activity_t.tenant_id IS '继承卡片的租户';
COMMENT ON COLUMN fin_ex_wb_activity_t.app_id IS '继承卡片的应用';
COMMENT ON COLUMN fin_ex_wb_activity_t.name IS '共享提醒标题';
COMMENT ON COLUMN fin_ex_wb_activity_t.start_time IS '计划展示开始时刻，提醒分页排序键';
COMMENT ON COLUMN fin_ex_wb_activity_t.end_time IS '计划展示结束时刻';
COMMENT ON COLUMN fin_ex_wb_activity_t.participant_json IS '业务参与人数组，不是提醒或任务的读权限';
COMMENT ON COLUMN fin_ex_wb_activity_t.activity_owner IS '日程管理人，不推断为授权安排人或任务 owner';
COMMENT ON COLUMN fin_ex_wb_activity_t.created_by IS '登记创建方业务标识';
COMMENT ON COLUMN fin_ex_wb_activity_t.content IS '展示说明，不作为触发 query';
COMMENT ON COLUMN fin_ex_wb_activity_t.extensions_json IS '登记方扩展业务数据';
COMMENT ON COLUMN fin_ex_wb_activity_t.agent_id IS '负责建单的业务 Agent 标识';
COMMENT ON COLUMN fin_ex_wb_activity_t.task_detail IS '登记的待创建任务原文';
COMMENT ON COLUMN fin_ex_wb_activity_t.trigger_at IS '约定首次触发时刻';
COMMENT ON COLUMN fin_ex_wb_activity_t.arranger_id IS '日程安排人，默认取建卡用户，离线派发时另行核验委托';
COMMENT ON COLUMN fin_ex_wb_activity_t.delegation_ref IS '受保护的委托引用，不保存凭据';
COMMENT ON COLUMN fin_ex_wb_activity_t.task_owner_id IS '预期任务 owner，取日程安排人';
COMMENT ON COLUMN fin_ex_wb_activity_t.creation_chat_skill_id IS '登记所在轮次的可信实际出站技能，无证据时为空';
COMMENT ON COLUMN fin_ex_wb_activity_t.version IS '日程版本，用于条件写入';
COMMENT ON COLUMN fin_ex_wb_activity_t.dispatch_status IS '建单投递状态，独立于任务执行进度';
COMMENT ON COLUMN fin_ex_wb_activity_t.trigger_id IS '认领时分配的唯一建单请求号';
COMMENT ON COLUMN fin_ex_wb_activity_t.dispatch_skill_id IS '首次认领固定的实际目标技能';
COMMENT ON COLUMN fin_ex_wb_activity_t.dispatch_skill_source IS '首次选择技能的依据';
COMMENT ON COLUMN fin_ex_wb_activity_t.dispatch_agent_id IS '冻结的业务 Agent，用于任务归属核对';
COMMENT ON COLUMN fin_ex_wb_activity_t.dispatch_owner_id IS '冻结的任务 owner，用于任务归属核对';
COMMENT ON COLUMN fin_ex_wb_activity_t.dispatch_task_detail IS '冻结的问答输入，重试仍使用原文';
COMMENT ON COLUMN fin_ex_wb_activity_t.session_id IS '已准入的平台新会话，不是下游会话';
COMMENT ON COLUMN fin_ex_wb_activity_t.run_id IS '已准入的新 Run，与会话引用原子写入';
COMMENT ON COLUMN fin_ex_wb_activity_t.lease_owner IS '当前认领实例';
COMMENT ON COLUMN fin_ex_wb_activity_t.lease_version IS '认领代数，阻止过期实例写入';
COMMENT ON COLUMN fin_ex_wb_activity_t.lease_until IS '本次认领到期时刻';
COMMENT ON COLUMN fin_ex_wb_activity_t.attempt_count IS '持久化投递尝试次数';
COMMENT ON COLUMN fin_ex_wb_activity_t.next_retry_at IS '允许下次重试或核查的时刻';
COMMENT ON COLUMN fin_ex_wb_activity_t.first_sent_at IS '首次实际发送时刻，无可靠证据时为空';
COMMENT ON COLUMN fin_ex_wb_activity_t.error_code IS '最近一次投递错误分类，不含私聊或凭据';
COMMENT ON COLUMN fin_ex_wb_activity_t.task_id IS '已确认的工作台任务 ID，未确认时为空';
COMMENT ON COLUMN fin_ex_wb_activity_t.creation_date IS '首次写入时刻';
COMMENT ON COLUMN fin_ex_wb_activity_t.last_update_date IS '最后有效写入时刻';

COMMENT ON TABLE fin_ex_wb_calendar_reg_t IS '登记请求的不可变批次回执，与整批日程同事务提交';
COMMENT ON COLUMN fin_ex_wb_calendar_reg_t.tenant_id IS '登记请求的租户，与目标日历一致';
COMMENT ON COLUMN fin_ex_wb_calendar_reg_t.app_id IS '目标日历所属应用';
COMMENT ON COLUMN fin_ex_wb_calendar_reg_t.request_id IS '整批登记幂等键，不是建单触发号';
COMMENT ON COLUMN fin_ex_wb_calendar_reg_t.calendar_id IS '首次登记目标日历';
COMMENT ON COLUMN fin_ex_wb_calendar_reg_t.payload_hash IS '有序业务内容指纹';
COMMENT ON COLUMN fin_ex_wb_calendar_reg_t.ack_json IS '首次登记完整有序响应，重放时不查询实时状态';
COMMENT ON COLUMN fin_ex_wb_calendar_reg_t.creation_date IS '首次写入时刻';
COMMENT ON COLUMN fin_ex_wb_calendar_reg_t.last_update_date IS '最后有效写入时刻';

COMMIT;
