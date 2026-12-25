-- 工作台全量初始化：在已创建 ChatService 会话表的业务 schema 中执行。
BEGIN;

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_schema_t (
    tenant_id NVARCHAR2(128) NOT NULL,
    app_id NVARCHAR2(128) NOT NULL,
    schema_version NVARCHAR2(128) NOT NULL,
    definition_json TEXT NOT NULL,
    semantic_doc_ref TEXT NOT NULL,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_schema_pk PRIMARY KEY (tenant_id, app_id, schema_version)
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_t (
    task_id NVARCHAR2(64) NOT NULL,
    tenant_id NVARCHAR2(128) NOT NULL,
    owner_id NVARCHAR2(128) NOT NULL,
    owner_name NVARCHAR2(256) NOT NULL,
    creator_type NVARCHAR2(32) NOT NULL,
    creator_id NVARCHAR2(128) NOT NULL,
    creator_name NVARCHAR2(256) NOT NULL,
    create_request_id NVARCHAR2(128) NOT NULL,
    channel NVARCHAR2(32) NOT NULL,
    locale NVARCHAR2(32) NOT NULL,
    app_id NVARCHAR2(128) NOT NULL,
    app_name NVARCHAR2(256) NOT NULL,
    business_code NVARCHAR2(128),
    title NVARCHAR2(300) NOT NULL,
    description NVARCHAR2(1000),
    status NVARCHAR2(32) NOT NULL,
    status_description TEXT,
    progress_summary NVARCHAR2(1000),
    responsible_agent_id NVARCHAR2(128) NOT NULL,
    responsible_agent_name NVARCHAR2(256) NOT NULL,
    agent_execution_status NVARCHAR2(128) NOT NULL,
    tags_json TEXT NOT NULL DEFAULT '[]',
    executing_agents_json TEXT NOT NULL,
    collaborators_json TEXT NOT NULL DEFAULT '[]',
    skills_json TEXT NOT NULL DEFAULT '[]',
    context_json TEXT,
    extensions_json TEXT NOT NULL DEFAULT '{}',
    schema_version NVARCHAR2(128),
    plan_start_at TIMESTAMPTZ,
    plan_end_at TIMESTAMPTZ,
    started_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    deleted_at TIMESTAMPTZ,
    task_version BIGINT NOT NULL DEFAULT 1,
    assignment_version BIGINT NOT NULL DEFAULT 1,
    last_feed_seq BIGINT NOT NULL DEFAULT 0,
    last_task_output_seq BIGINT NOT NULL DEFAULT 0,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_task_pk PRIMARY KEY (task_id),
    CONSTRAINT wb_task_uk_req UNIQUE (tenant_id, app_id, create_request_id),
    CONSTRAINT wb_task_uk_tenant UNIQUE (task_id, tenant_id),
    CONSTRAINT wb_task_uk_dict UNIQUE (task_id, tenant_id, app_id, schema_version),
    CONSTRAINT wb_task_fk_dict FOREIGN KEY (tenant_id, app_id, schema_version) REFERENCES fin_ex_wb_task_schema_t (tenant_id, app_id, schema_version)
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_member_t (
    task_id NVARCHAR2(64) NOT NULL,
    tenant_id NVARCHAR2(128) NOT NULL,
    user_id NVARCHAR2(128) NOT NULL,
    display_name NVARCHAR2(256) NOT NULL,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_member_pk PRIMARY KEY (task_id, user_id),
    CONSTRAINT wb_member_fk_task FOREIGN KEY (task_id, tenant_id) REFERENCES fin_ex_wb_task_t (task_id, tenant_id)
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_group_t (
    task_id NVARCHAR2(64) NOT NULL,
    group_id NVARCHAR2(128) NOT NULL,
    title NVARCHAR2(100) NOT NULL,
    sort_order INTEGER NOT NULL,
    removed_at TIMESTAMPTZ,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    summary TEXT,
    CONSTRAINT wb_group_pk PRIMARY KEY (task_id, group_id),
    CONSTRAINT wb_group_fk_task FOREIGN KEY (task_id) REFERENCES fin_ex_wb_task_t (task_id)
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_step_t (
    task_id NVARCHAR2(64) NOT NULL,
    step_id NVARCHAR2(128) NOT NULL,
    group_id NVARCHAR2(128),
    title NVARCHAR2(100) NOT NULL,
    description TEXT,
    sort_order INTEGER NOT NULL,
    status NVARCHAR2(32) NOT NULL,
    status_description TEXT,
    summary TEXT,
    executing_agents_json TEXT NOT NULL DEFAULT '[]',
    executor_assignment_version BIGINT NOT NULL,
    plan_start_at TIMESTAMPTZ,
    plan_end_at TIMESTAMPTZ,
    started_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    removed_at TIMESTAMPTZ,
    step_version BIGINT NOT NULL DEFAULT 1,
    last_output_seq BIGINT NOT NULL DEFAULT 0,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    execution_details_json TEXT,
    result_url TEXT,
    CONSTRAINT wb_step_pk PRIMARY KEY (task_id, step_id),
    CONSTRAINT wb_step_fk_task FOREIGN KEY (task_id) REFERENCES fin_ex_wb_task_t (task_id),
    CONSTRAINT wb_step_fk_group FOREIGN KEY (task_id, group_id) REFERENCES fin_ex_wb_task_group_t (task_id, group_id)
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_session_t (
    session_id NVARCHAR2(64) NOT NULL,
    task_id NVARCHAR2(64) NOT NULL,
    tenant_id NVARCHAR2(128) NOT NULL,
    user_id NVARCHAR2(128) NOT NULL,
    relation_type NVARCHAR2(32) NOT NULL,
    open_request_id NVARCHAR2(128) NOT NULL,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_session_pk PRIMARY KEY (session_id),
    CONSTRAINT wb_session_uk_open UNIQUE (task_id, user_id, open_request_id),
    CONSTRAINT wb_session_fk_task FOREIGN KEY (task_id, tenant_id) REFERENCES fin_ex_wb_task_t (task_id, tenant_id),
    CONSTRAINT wb_session_fk_chat FOREIGN KEY (session_id) REFERENCES fin_ex_chat_session_t (id),
    CONSTRAINT wb_session_ck_kind CHECK (relation_type IN ('SOURCE', 'PERSONAL'))
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_event_t (
    task_id NVARCHAR2(64) NOT NULL,
    task_version BIGINT NOT NULL,
    feed_seq BIGINT NOT NULL,
    source_event_id NVARCHAR2(128) NOT NULL,
    payload_hash NVARCHAR2(64) NOT NULL,
    changes_json TEXT NOT NULL,
    ack_json TEXT NOT NULL,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_event_pk PRIMARY KEY (task_id, task_version),
    CONSTRAINT wb_event_uk_source UNIQUE (task_id, source_event_id),
    CONSTRAINT wb_event_uk_feed UNIQUE (task_id, feed_seq),
    CONSTRAINT wb_event_fk_task FOREIGN KEY (task_id) REFERENCES fin_ex_wb_task_t (task_id)
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_operation_t (
    task_id NVARCHAR2(64) NOT NULL,
    operation_id NVARCHAR2(128) NOT NULL,
    scope NVARCHAR2(32) NOT NULL,
    step_id NVARCHAR2(128),
    agent_id NVARCHAR2(128) NOT NULL,
    assignment_version BIGINT NOT NULL,
    status NVARCHAR2(32) NOT NULL,
    last_frame_no BIGINT NOT NULL DEFAULT 0,
    content TEXT,
    checkpoint_json TEXT NOT NULL,
    input_bytes BIGINT NOT NULL DEFAULT 0,
    started_at TIMESTAMPTZ NOT NULL,
    finished_at TIMESTAMPTZ,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_operation_pk PRIMARY KEY (task_id, operation_id),
    CONSTRAINT wb_operation_fk_task FOREIGN KEY (task_id) REFERENCES fin_ex_wb_task_t (task_id),
    CONSTRAINT wb_operation_fk_step FOREIGN KEY (task_id, step_id) REFERENCES fin_ex_wb_task_step_t (task_id, step_id),
    CONSTRAINT wb_operation_ck_scope CHECK ((scope = 'TASK' AND step_id IS NULL) OR (scope = 'STEP' AND step_id IS NOT NULL))
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_op_part_t (
    task_id NVARCHAR2(64) NOT NULL,
    operation_id NVARCHAR2(128) NOT NULL,
    part_order INTEGER NOT NULL,
    part_type NVARCHAR2(32) NOT NULL,
    source_type NVARCHAR2(128),
    content_text TEXT,
    title NVARCHAR2(256),
    status NVARCHAR2(32),
    channel NVARCHAR2(32),
    display_hint NVARCHAR2(32),
    visible BOOLEAN NOT NULL,
    payload_json TEXT NOT NULL,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_op_part_pk PRIMARY KEY (task_id, operation_id, part_order),
    CONSTRAINT wb_op_part_fk_op FOREIGN KEY (task_id, operation_id) REFERENCES fin_ex_wb_task_operation_t (task_id, operation_id)
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_output_frame_t (
    task_id NVARCHAR2(64) NOT NULL,
    operation_id NVARCHAR2(128) NOT NULL,
    step_id NVARCHAR2(128),
    first_frame_no BIGINT NOT NULL,
    last_frame_no BIGINT NOT NULL,
    payload_hash NVARCHAR2(64) NOT NULL,
    first_output_seq BIGINT,
    last_output_seq BIGINT,
    first_feed_seq BIGINT,
    last_feed_seq BIGINT,
    ack_json TEXT NOT NULL,
    events_json TEXT,
    expires_at TIMESTAMPTZ NOT NULL,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_output_frame_pk PRIMARY KEY (task_id, operation_id, first_frame_no),
    CONSTRAINT wb_output_frame_fk_op FOREIGN KEY (task_id, operation_id) REFERENCES fin_ex_wb_task_operation_t (task_id, operation_id),
    CONSTRAINT wb_output_frame_ck_input CHECK (first_frame_no >= 1 AND last_frame_no >= first_frame_no),
    CONSTRAINT wb_output_frame_ck_output CHECK ((first_output_seq IS NULL AND last_output_seq IS NULL)
        OR (first_output_seq IS NOT NULL AND last_output_seq IS NOT NULL AND first_output_seq >= 1 AND last_output_seq >= first_output_seq)),
    CONSTRAINT wb_output_frame_ck_feed CHECK ((first_feed_seq IS NULL AND last_feed_seq IS NULL AND (step_id IS NOT NULL OR first_output_seq IS NULL))
        OR (step_id IS NULL AND first_output_seq IS NOT NULL AND first_feed_seq IS NOT NULL AND last_feed_seq IS NOT NULL
            AND first_feed_seq >= 1 AND last_feed_seq - first_feed_seq = last_output_seq - first_output_seq))
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_audit_t (
    audit_id NVARCHAR2(64) NOT NULL,
    task_id NVARCHAR2(64) NOT NULL,
    actor_type NVARCHAR2(32) NOT NULL,
    actor_id NVARCHAR2(128) NOT NULL,
    object_type NVARCHAR2(32) NOT NULL,
    object_id NVARCHAR2(128) NOT NULL,
    action NVARCHAR2(128) NOT NULL,
    source_id NVARCHAR2(128) NOT NULL,
    run_id NVARCHAR2(64),
    outcome NVARCHAR2(32) NOT NULL,
    detail_json TEXT NOT NULL,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_audit_pk PRIMARY KEY (audit_id),
    CONSTRAINT wb_audit_fk_task FOREIGN KEY (task_id) REFERENCES fin_ex_wb_task_t (task_id)
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_ext_value_t (
    task_id NVARCHAR2(64) NOT NULL,
    field_key NVARCHAR2(128) NOT NULL,
    tenant_id NVARCHAR2(128) NOT NULL,
    app_id NVARCHAR2(128) NOT NULL,
    schema_version NVARCHAR2(128) NOT NULL,
    text_value NVARCHAR2(300),
    number_value NUMERIC,
    time_value TIMESTAMPTZ,
    bool_value BOOLEAN,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_ext_value_pk PRIMARY KEY (task_id, field_key),
    CONSTRAINT wb_ext_value_fk_task FOREIGN KEY (task_id, tenant_id, app_id, schema_version) REFERENCES fin_ex_wb_task_t (task_id, tenant_id, app_id, schema_version),
    CONSTRAINT wb_ext_value_fk_dict FOREIGN KEY (tenant_id, app_id, schema_version) REFERENCES fin_ex_wb_task_schema_t (tenant_id, app_id, schema_version),
    CONSTRAINT wb_ext_value_ck_type CHECK ((CASE WHEN text_value IS NULL THEN 0 ELSE 1 END
        + CASE WHEN number_value IS NULL THEN 0 ELSE 1 END
        + CASE WHEN time_value IS NULL THEN 0 ELSE 1 END
        + CASE WHEN bool_value IS NULL THEN 0 ELSE 1 END) = 1)
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_human_card_t (
    task_id NVARCHAR2(64) NOT NULL,
    step_id NVARCHAR2(128) NOT NULL,
    wait_event_id NVARCHAR2(128) NOT NULL,
    card_id NVARCHAR2(128) NOT NULL,
    first_output_seq BIGINT NOT NULL,
    first_task_version BIGINT NOT NULL,
    last_output_seq BIGINT NOT NULL,
    assignment_version BIGINT NOT NULL,
    agent_id NVARCHAR2(128) NOT NULL,
    task_version BIGINT NOT NULL,
    action NVARCHAR2(16) NOT NULL,
    visible_users_json TEXT NOT NULL,
    app_id NVARCHAR2(128) NOT NULL,
    card_type NVARCHAR2(128) NOT NULL,
    title NVARCHAR2(256),
    data_json TEXT NOT NULL,
    receipt_id NVARCHAR2(128),
    receipt_hash NVARCHAR2(64),
    receipt_event_id NVARCHAR2(128),
    handled_by NVARCHAR2(128),
    handled_at TIMESTAMPTZ,
    result_summary NVARCHAR2(1000),
    result_data_json TEXT,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    card_url TEXT,
    CONSTRAINT wb_hcard_pk PRIMARY KEY (task_id, step_id, wait_event_id, card_id),
    CONSTRAINT wb_hcard_receipt_uk UNIQUE (task_id, receipt_id),
    CONSTRAINT wb_hcard_fk_step FOREIGN KEY (task_id, step_id) REFERENCES fin_ex_wb_task_step_t (task_id, step_id),
    CONSTRAINT wb_hcard_ck_seq CHECK (first_output_seq > 0 AND last_output_seq >= first_output_seq),
    CONSTRAINT wb_hcard_ck_action CHECK (action IN ('UPSERT', 'REMOVE')),
    CONSTRAINT wb_hcard_ck_receipt CHECK ((receipt_id IS NULL AND receipt_event_id IS NULL AND receipt_hash IS NULL
        AND handled_by IS NULL AND handled_at IS NULL AND result_summary IS NULL)
        OR (receipt_id IS NOT NULL AND receipt_event_id IS NOT NULL AND receipt_hash IS NOT NULL))
);

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_card_msg_t (
    task_id NVARCHAR2(64) NOT NULL,
    step_id NVARCHAR2(128) NOT NULL,
    wait_event_id NVARCHAR2(128) NOT NULL,
    card_id NVARCHAR2(128) NOT NULL,
    session_id NVARCHAR2(64) NOT NULL,
    message_id NVARCHAR2(64),
    view_hash NVARCHAR2(64),
    deliver_after TIMESTAMPTZ,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_card_msg_pk PRIMARY KEY (task_id, step_id, wait_event_id, card_id, session_id),
    CONSTRAINT wb_card_msg_fk_card FOREIGN KEY (task_id, step_id, wait_event_id, card_id)
        REFERENCES fin_ex_wb_task_human_card_t (task_id, step_id, wait_event_id, card_id)
);

CREATE UNIQUE INDEX IF NOT EXISTS ix_fx_wb_card_msg ON fin_ex_wb_task_card_msg_t (message_id) WHERE message_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS ix_fx_wb_card_due ON fin_ex_wb_task_card_msg_t (deliver_after, creation_date) WHERE deliver_after IS NOT NULL;

CREATE TABLE IF NOT EXISTS fin_ex_wb_task_group_msg_t (
    task_id NVARCHAR2(64) NOT NULL,
    group_id NVARCHAR2(128) NOT NULL,
    session_id NVARCHAR2(64) NOT NULL,
    message_id NVARCHAR2(64),
    view_hash NVARCHAR2(64),
    deliver_after TIMESTAMPTZ,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_group_msg_pk PRIMARY KEY (task_id, group_id, session_id),
    CONSTRAINT wb_group_msg_fk_group FOREIGN KEY (task_id, group_id) REFERENCES fin_ex_wb_task_group_t (task_id, group_id)
);

CREATE UNIQUE INDEX IF NOT EXISTS ix_fx_wb_group_msg ON fin_ex_wb_task_group_msg_t (message_id) WHERE message_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS ix_fx_wb_group_due ON fin_ex_wb_task_group_msg_t (deliver_after, creation_date) WHERE deliver_after IS NOT NULL;

CREATE INDEX IF NOT EXISTS ix_fx_wb_hcard_page ON fin_ex_wb_task_human_card_t (task_id, step_id, first_output_seq);
CREATE INDEX IF NOT EXISTS ix_fx_wb_hcard_latest ON fin_ex_wb_task_human_card_t (task_id, step_id, card_id, last_output_seq);

CREATE INDEX IF NOT EXISTS ix_fx_wb_owner ON fin_ex_wb_task_t (tenant_id, owner_id, status, creation_date, task_id);
CREATE INDEX IF NOT EXISTS ix_fx_wb_app ON fin_ex_wb_task_t (tenant_id, app_id, creation_date, task_id);
CREATE INDEX IF NOT EXISTS ix_fx_wb_member ON fin_ex_wb_task_member_t (tenant_id, user_id, task_id);
CREATE INDEX IF NOT EXISTS ix_fx_wb_groups ON fin_ex_wb_task_group_t (task_id, sort_order, group_id);
CREATE INDEX IF NOT EXISTS ix_fx_wb_steps ON fin_ex_wb_task_step_t (task_id, group_id, sort_order, step_id);
CREATE INDEX IF NOT EXISTS ix_fx_wb_step_status ON fin_ex_wb_task_step_t (task_id, status);
CREATE INDEX IF NOT EXISTS ix_fx_wb_sessions ON fin_ex_wb_task_session_t (task_id, user_id, creation_date);
CREATE INDEX IF NOT EXISTS ix_fx_wb_ops ON fin_ex_wb_task_operation_t (task_id, step_id, started_at, operation_id);
CREATE INDEX IF NOT EXISTS ix_fx_wb_frames ON fin_ex_wb_task_output_frame_t (task_id, step_id, last_output_seq);
CREATE INDEX IF NOT EXISTS ix_fx_wb_feed ON fin_ex_wb_task_output_frame_t (task_id, last_feed_seq);
CREATE INDEX IF NOT EXISTS ix_fx_wb_expiry ON fin_ex_wb_task_output_frame_t (expires_at);
CREATE INDEX IF NOT EXISTS ix_fx_wb_audit ON fin_ex_wb_task_audit_t (task_id, creation_date, audit_id);
CREATE INDEX IF NOT EXISTS ix_fx_wb_ext_text ON fin_ex_wb_task_ext_value_t (tenant_id, app_id, field_key, text_value, task_id);
CREATE INDEX IF NOT EXISTS ix_fx_wb_ext_number ON fin_ex_wb_task_ext_value_t (tenant_id, app_id, field_key, number_value, task_id);
CREATE INDEX IF NOT EXISTS ix_fx_wb_ext_time ON fin_ex_wb_task_ext_value_t (tenant_id, app_id, field_key, time_value, task_id);
CREATE INDEX IF NOT EXISTS ix_fx_wb_ext_bool ON fin_ex_wb_task_ext_value_t (tenant_id, app_id, field_key, bool_value, task_id);
CREATE UNIQUE INDEX IF NOT EXISTS ux_fx_wb_control ON fin_ex_wb_task_audit_t (task_id, actor_id, source_id)
    WHERE actor_type = 'USER' AND object_type = 'TASK' AND outcome = 'REQUESTED';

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

COMMENT ON TABLE fin_ex_wb_task_t IS '任务';
COMMENT ON COLUMN fin_ex_wb_task_t.task_id IS '服务端建单生成的全局 ID';
COMMENT ON COLUMN fin_ex_wb_task_t.tenant_id IS '认证得到的隔离边界，建单后不可变';
COMMENT ON COLUMN fin_ex_wb_task_t.owner_id IS '唯一责任用户；建单/授权变更';
COMMENT ON COLUMN fin_ex_wb_task_t.owner_name IS '责任人展示名，与 ID 同批更新';
COMMENT ON COLUMN fin_ex_wb_task_t.creator_type IS '原始创建者 USER/PRODUCT，建单固定';
COMMENT ON COLUMN fin_ex_wb_task_t.creator_id IS '核实的原始创建者 ID';
COMMENT ON COLUMN fin_ex_wb_task_t.creator_name IS '建单时的创建者展示名';
COMMENT ON COLUMN fin_ex_wb_task_t.create_request_id IS '入参 requestId；在同一租户和应用内唯一，重发保持不变';
COMMENT ON COLUMN fin_ex_wb_task_t.channel IS '建单渠道，非会话端侧 channel';
COMMENT ON COLUMN fin_ex_wb_task_t.locale IS '产品声明的语言';
COMMENT ON COLUMN fin_ex_wb_task_t.app_id IS '建单时校验并保存的应用 ID；是本任务唯一的应用归属，也是列表精确筛选键';
COMMENT ON COLUMN fin_ex_wb_task_t.app_name IS '建单传入的应用展示名，模块和来源产品共用，不用名称识别应用';
COMMENT ON COLUMN fin_ex_wb_task_t.business_code IS '产品可读业务编号，不作任务主键';
COMMENT ON COLUMN fin_ex_wb_task_t.title IS '任务名称，建单/修改';
COMMENT ON COLUMN fin_ex_wb_task_t.description IS '任务详情说明';
COMMENT ON COLUMN fin_ex_wb_task_t.status IS '业务状态，仅已接受状态变化更新';
COMMENT ON COLUMN fin_ex_wb_task_t.status_description IS '状态补充说明；链接按展示策略校验';
COMMENT ON COLUMN fin_ex_wb_task_t.progress_summary IS 'Agent 进展简述，不代替步骤计数';
COMMENT ON COLUMN fin_ex_wb_task_t.responsible_agent_id IS '业务主责 ID，仅交接更新';
COMMENT ON COLUMN fin_ex_wb_task_t.responsible_agent_name IS '对应展示名，与 ID 同步';
COMMENT ON COLUMN fin_ex_wb_task_t.agent_execution_status IS '产品机机状态，非公开业务状态';
COMMENT ON COLUMN fin_ex_wb_task_t.tags_json IS '归一化标签，按名称去重';
COMMENT ON COLUMN fin_ex_wb_task_t.executing_agents_json IS '产品必传当前执行方列表，可空数组';
COMMENT ON COLUMN fin_ex_wb_task_t.collaborators_json IS '协作 Agent 列表';
COMMENT ON COLUMN fin_ex_wb_task_t.skills_json IS '推荐技能集合，不作路由凭证';
COMMENT ON COLUMN fin_ex_wb_task_t.context_json IS '产品补充上下文，非公开私聊';
COMMENT ON COLUMN fin_ex_wb_task_t.extensions_json IS '原始扩展值，和查询投影同事务';
COMMENT ON COLUMN fin_ex_wb_task_t.schema_version IS '建单时或首次写入扩展字段时固定的已发布字典版本，尚未绑定时为空';
COMMENT ON COLUMN fin_ex_wb_task_t.plan_start_at IS '按北京时间解释的任务计划开始时刻';
COMMENT ON COLUMN fin_ex_wb_task_t.plan_end_at IS '按北京时间解释的任务计划截止时刻，用于计算剩余时间';
COMMENT ON COLUMN fin_ex_wb_task_t.started_at IS '首次进入 RUNNING 的服务端提交采样，不随恢复重置';
COMMENT ON COLUMN fin_ex_wb_task_t.finished_at IS '完成/终止收口时间；只有完成时对外叫完成时间';
COMMENT ON COLUMN fin_ex_wb_task_t.deleted_at IS '获授权逻辑删除时刻，不物理级联';
COMMENT ON COLUMN fin_ex_wb_task_t.task_version IS '首次建单 1，每批业务事实加 1';
COMMENT ON COLUMN fin_ex_wb_task_t.assignment_version IS '主责指派代数，仅交接递增';
COMMENT ON COLUMN fin_ex_wb_task_t.last_feed_seq IS '统一任务 topic 水位，建单事务即分配 1';
COMMENT ON COLUMN fin_ex_wb_task_t.last_task_output_seq IS '不归步骤的归一化输出数量';
COMMENT ON COLUMN fin_ex_wb_task_t.creation_date IS '服务端首次插入采样，更新不覆盖';
COMMENT ON COLUMN fin_ex_wb_task_t.last_update_date IS '本行最后一次有效写入采样，无写入不刷新';

COMMENT ON TABLE fin_ex_wb_task_group_t IS '分组';
COMMENT ON COLUMN fin_ex_wb_task_group_t.task_id IS '所属任务';
COMMENT ON COLUMN fin_ex_wb_task_group_t.group_id IS 'Agent 提供的任务内稳定分组键';
COMMENT ON COLUMN fin_ex_wb_task_group_t.title IS '组标题';
COMMENT ON COLUMN fin_ex_wb_task_group_t.sort_order IS '展示顺序';
COMMENT ON COLUMN fin_ex_wb_task_group_t.removed_at IS '移除提交时间';
COMMENT ON COLUMN fin_ex_wb_task_group_t.creation_date IS '服务端首次插入采样，更新不覆盖';
COMMENT ON COLUMN fin_ex_wb_task_group_t.last_update_date IS '本行最后一次有效写入采样，无写入不刷新';
COMMENT ON COLUMN fin_ex_wb_task_group_t.summary IS '主责 Agent 上报的分组整体摘要，独立于组内步骤摘要和进度';

COMMENT ON TABLE fin_ex_wb_task_step_t IS '步骤';
COMMENT ON COLUMN fin_ex_wb_task_step_t.task_id IS '所属任务';
COMMENT ON COLUMN fin_ex_wb_task_step_t.step_id IS 'Agent 提供的稳定步骤 ID';
COMMENT ON COLUMN fin_ex_wb_task_step_t.group_id IS '计划中的所属组；空表示未分组';
COMMENT ON COLUMN fin_ex_wb_task_step_t.title IS '步骤标题';
COMMENT ON COLUMN fin_ex_wb_task_step_t.description IS '产品步骤说明';
COMMENT ON COLUMN fin_ex_wb_task_step_t.sort_order IS '在组内的展示序号；相同按 step_id';
COMMENT ON COLUMN fin_ex_wb_task_step_t.status IS '步骤状态，不从输出完成自动推断';
COMMENT ON COLUMN fin_ex_wb_task_step_t.status_description IS '步骤状态说明';
COMMENT ON COLUMN fin_ex_wb_task_step_t.summary IS 'Agent 单独提交的最终/阶段摘要';
COMMENT ON COLUMN fin_ex_wb_task_step_t.execution_details_json IS '步骤首次完成时上报的有序业务动作；未提供时为空';
COMMENT ON COLUMN fin_ex_wb_task_step_t.result_url IS '步骤首次完成时上报的可选结果链接';
COMMENT ON COLUMN fin_ex_wb_task_step_t.executing_agents_json IS '该步获准执行的业务 Agent';
COMMENT ON COLUMN fin_ex_wb_task_step_t.executor_assignment_version IS '授权时的任务指派代数；交接后需重新授权';
COMMENT ON COLUMN fin_ex_wb_task_step_t.plan_start_at IS '按北京时间解释的本步骤计划开始时刻';
COMMENT ON COLUMN fin_ex_wb_task_step_t.plan_end_at IS '按北京时间解释的本步骤计划截止时刻';
COMMENT ON COLUMN fin_ex_wb_task_step_t.started_at IS '本步首次启动时刻';
COMMENT ON COLUMN fin_ex_wb_task_step_t.finished_at IS '步骤达到 COMPLETED/SKIPPED/TERMINATED 的收口时间';
COMMENT ON COLUMN fin_ex_wb_task_step_t.removed_at IS '移出计划时间，历史仍可授权回顾';
COMMENT ON COLUMN fin_ex_wb_task_step_t.step_version IS '本步每个有效业务批最多加 1，输出不加';
COMMENT ON COLUMN fin_ex_wb_task_step_t.last_output_seq IS '该步所有操作共用的展示序号';
COMMENT ON COLUMN fin_ex_wb_task_step_t.creation_date IS '服务端首次插入采样，更新不覆盖';
COMMENT ON COLUMN fin_ex_wb_task_step_t.last_update_date IS '本行最后一次有效写入采样，无写入不刷新';

COMMENT ON TABLE fin_ex_wb_task_member_t IS '参与关系';
COMMENT ON COLUMN fin_ex_wb_task_member_t.task_id IS '所属任务';
COMMENT ON COLUMN fin_ex_wb_task_member_t.tenant_id IS '复制主表 tenant，受同一约束';
COMMENT ON COLUMN fin_ex_wb_task_member_t.user_id IS '获准参与用户 ID';
COMMENT ON COLUMN fin_ex_wb_task_member_t.display_name IS '成员登记时展示名';
COMMENT ON COLUMN fin_ex_wb_task_member_t.creation_date IS '服务端首次插入采样，更新不覆盖';
COMMENT ON COLUMN fin_ex_wb_task_member_t.last_update_date IS '本行最后一次有效写入采样，无写入不刷新';

COMMENT ON TABLE fin_ex_wb_task_session_t IS '任务私聊关联';
COMMENT ON COLUMN fin_ex_wb_task_session_t.session_id IS '聊天模块真实 sessionId，最多属于一份任务';
COMMENT ON COLUMN fin_ex_wb_task_session_t.task_id IS '关联任务';
COMMENT ON COLUMN fin_ex_wb_task_session_t.tenant_id IS '与会话一致的租户';
COMMENT ON COLUMN fin_ex_wb_task_session_t.user_id IS '会话唯一所有者，非任务全体成员';
COMMENT ON COLUMN fin_ex_wb_task_session_t.relation_type IS 'SOURCE 对话来源，PERSONAL 另开讨论，均私有';
COMMENT ON COLUMN fin_ex_wb_task_session_t.open_request_id IS '打开请求幂等键；SOURCE 用建单请求号';
COMMENT ON COLUMN fin_ex_wb_task_session_t.creation_date IS '服务端首次插入采样，更新不覆盖';
COMMENT ON COLUMN fin_ex_wb_task_session_t.last_update_date IS '本行最后一次有效写入采样，无写入不刷新';

COMMENT ON TABLE fin_ex_wb_task_event_t IS '业务事件';
COMMENT ON COLUMN fin_ex_wb_task_event_t.task_id IS '所属任务';
COMMENT ON COLUMN fin_ex_wb_task_event_t.task_version IS '该批唯一业务版本';
COMMENT ON COLUMN fin_ex_wb_task_event_t.feed_seq IS '该批在合并任务 topic 中的位置';
COMMENT ON COLUMN fin_ex_wb_task_event_t.source_event_id IS '状态批传入的 eventId，同一任务内唯一；创建事件由服务端使用保留前缀生成';
COMMENT ON COLUMN fin_ex_wb_task_event_t.payload_hash IS '创建事件存建单请求指纹；其他事件存对应状态批的指纹，用于识别同键异内容';
COMMENT ON COLUMN fin_ex_wb_task_event_t.changes_json IS '最小可公开变化；不存私有卡片数据';
COMMENT ON COLUMN fin_ex_wb_task_event_t.ack_json IS '创建事件存首次建单的公开回执（不含凭据）；其他事件存该批首次处理的回执';
COMMENT ON COLUMN fin_ex_wb_task_event_t.creation_date IS '服务端首次插入采样，更新不覆盖';
COMMENT ON COLUMN fin_ex_wb_task_event_t.last_update_date IS '本行最后一次有效写入采样，无写入不刷新';

COMMENT ON TABLE fin_ex_wb_task_operation_t IS '一次执行操作';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.task_id IS '所属任务';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.operation_id IS '同任务内一次业务执行稳定键';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.scope IS 'TASK 或 STEP，首批固定';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.step_id IS '仅 STEP 非空，固定不变';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.agent_id IS '该操作实际执行者业务 ID';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.assignment_version IS '接受首批时绑定的指派代数';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.status IS 'RUNNING/COMPLETED/INTERRUPTED';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.last_frame_no IS '最后已接受原始输入帧序号';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.content IS '归一化累计正文，不含工具及思考';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.checkpoint_json IS '版本化的解析/组装检查点；不是完整原始帧副本';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.input_bytes IS '接受帧的规范化 UTF-8 JSON 对象累计字节数';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.started_at IS '首次接收时间';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.finished_at IS '尾帧或强制中断时刻';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.creation_date IS '服务端首次插入采样，更新不覆盖';
COMMENT ON COLUMN fin_ex_wb_task_operation_t.last_update_date IS '本行最后一次有效写入采样，无写入不刷新';

COMMENT ON TABLE fin_ex_wb_task_op_part_t IS '展示分段';
COMMENT ON COLUMN fin_ex_wb_task_op_part_t.task_id IS '所属任务';
COMMENT ON COLUMN fin_ex_wb_task_op_part_t.operation_id IS '父操作';
COMMENT ON COLUMN fin_ex_wb_task_op_part_t.part_order IS '操作内顺序，从 1 起';
COMMENT ON COLUMN fin_ex_wb_task_op_part_t.part_type IS '展示段类型，例如 THINKING、ANSWER';
COMMENT ON COLUMN fin_ex_wb_task_op_part_t.source_type IS '归一化来源';
COMMENT ON COLUMN fin_ex_wb_task_op_part_t.content_text IS '此段可见文本，非整操作累加器';
COMMENT ON COLUMN fin_ex_wb_task_op_part_t.title IS '段标题';
COMMENT ON COLUMN fin_ex_wb_task_op_part_t.status IS '展示状态';
COMMENT ON COLUMN fin_ex_wb_task_op_part_t.channel IS '展示通道';
COMMENT ON COLUMN fin_ex_wb_task_op_part_t.display_hint IS '渲染方式';
COMMENT ON COLUMN fin_ex_wb_task_op_part_t.visible IS '是否可见；仍须执行权限过滤';
COMMENT ON COLUMN fin_ex_wb_task_op_part_t.payload_json IS '该段的展示结构，非原始业务请求';
COMMENT ON COLUMN fin_ex_wb_task_op_part_t.creation_date IS '服务端首次插入采样，更新不覆盖';
COMMENT ON COLUMN fin_ex_wb_task_op_part_t.last_update_date IS '本行最后一次有效写入采样，无写入不刷新';

COMMENT ON TABLE fin_ex_wb_task_output_frame_t IS '输出批回执与回放';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.task_id IS '所属任务';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.operation_id IS '父操作';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.step_id IS 'STEP 所属步骤，TASK 为空';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.first_frame_no IS '本批首个原始输入帧';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.last_frame_no IS '本批末个原始输入帧';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.payload_hash IS '含身份/作用域和帧数组的批指纹';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.first_output_seq IS '本批首个展示序号；无展示时为 NULL';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.last_output_seq IS '本批末个展示序号；无展示时为 NULL，当前水位仍在 ACK';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.first_feed_seq IS '仅 TASK 有展示时的全任务 topic 起点';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.last_feed_seq IS '仅 TASK 有展示时的全任务 topic 终点';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.ack_json IS '当时输入/输出水位；过期后仍可重取';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.events_json IS '归一化展示事件数组；空批 []，过期置 SQL NULL';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.expires_at IS '回放保留到期时间；不删除正文/Parts';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.creation_date IS '服务端首次插入采样，更新不覆盖';
COMMENT ON COLUMN fin_ex_wb_task_output_frame_t.last_update_date IS '本行最后一次有效写入采样，无写入不刷新';

COMMENT ON TABLE fin_ex_wb_task_audit_t IS '操作审计';
COMMENT ON COLUMN fin_ex_wb_task_audit_t.audit_id IS '服务端日志 ID';
COMMENT ON COLUMN fin_ex_wb_task_audit_t.task_id IS '所属任务';
COMMENT ON COLUMN fin_ex_wb_task_audit_t.actor_type IS 'USER/AGENT/PRODUCT';
COMMENT ON COLUMN fin_ex_wb_task_audit_t.actor_id IS '已核实操作者';
COMMENT ON COLUMN fin_ex_wb_task_audit_t.object_type IS 'TASK/STEP/SESSION 等';
COMMENT ON COLUMN fin_ex_wb_task_audit_t.object_id IS '作用对象 ID';
COMMENT ON COLUMN fin_ex_wb_task_audit_t.action IS '业务动作或批处理类别';
COMMENT ON COLUMN fin_ex_wb_task_audit_t.source_id IS '事件号或用户操作请求号';
COMMENT ON COLUMN fin_ex_wb_task_audit_t.run_id IS '关联真实聊天 Run，后台状态批为空';
COMMENT ON COLUMN fin_ex_wb_task_audit_t.outcome IS 'APPLIED/REQUESTED 等，受理不等于完成';
COMMENT ON COLUMN fin_ex_wb_task_audit_t.detail_json IS '最小必要说明，不含凭据/私聊内容';
COMMENT ON COLUMN fin_ex_wb_task_audit_t.creation_date IS '服务端首次插入采样，更新不覆盖';
COMMENT ON COLUMN fin_ex_wb_task_audit_t.last_update_date IS '本行最后一次有效写入采样，无写入不刷新';

COMMENT ON TABLE fin_ex_wb_task_human_card_t IS '按步骤等待轮次保存人工卡实例与显式业务办理回执';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.task_id IS '所属任务';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.step_id IS '所属步骤';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.wait_event_id IS '本次等待的状态批事件号';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.card_id IS '本轮卡片标识';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.first_output_seq IS '该实例的首个步骤输出序号，供稳定分页';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.first_task_version IS '该实例首帧接受时的任务版本，校验卡片与等待轮次的时间关系';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.last_output_seq IS '最近卡片修订的步骤输出序号，含撤回';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.assignment_version IS '最近修订时的主责指派代数';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.agent_id IS '最近修订的步骤执行者';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.task_version IS '最近修订时的任务版本，供换权边界校验';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.action IS '最近一次 UPSERT 或 REMOVE';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.visible_users_json IS '卡片受众，读取时仍需校验当前任务及执行授权';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.app_id IS '卡片所属应用';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.card_type IS '最近完整描述中的业务卡类型';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.title IS '最近完整卡面标题';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.data_json IS '经步骤卡规则校验的业务展示数据，撤回保留原快照';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.receipt_id IS '已确认办理回执号，同任务唯一';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.receipt_hash IS '办理回执规范化内容指纹';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.receipt_event_id IS '接收回执的状态批事件号';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.handled_by IS '业务方核实的办理人 ID';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.handled_at IS '业务方核实的办理时间';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.result_summary IS '业务方提供的只读结果摘要';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.result_data_json IS '业务方随办理回执提供的可选结构化结果，仅向卡片受众展示';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.creation_date IS '该卡实例首次写入时刻';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.last_update_date IS '最近卡面修订或办理回执的写入时刻';
COMMENT ON TABLE fin_ex_wb_task_card_msg_t IS '工作台待办与私聊回答关联及待投递水位，不复制卡面';
COMMENT ON COLUMN fin_ex_wb_task_card_msg_t.task_id IS '绑定任务';
COMMENT ON COLUMN fin_ex_wb_task_card_msg_t.step_id IS '所属步骤';
COMMENT ON COLUMN fin_ex_wb_task_card_msg_t.wait_event_id IS '等待轮次事件号';
COMMENT ON COLUMN fin_ex_wb_task_card_msg_t.card_id IS '轮次内卡片标识';
COMMENT ON COLUMN fin_ex_wb_task_card_msg_t.session_id IS '投递目标私聊会话';
COMMENT ON COLUMN fin_ex_wb_task_card_msg_t.message_id IS '首次投递生成的固定回答 ID，未投递时为空';
COMMENT ON COLUMN fin_ex_wb_task_card_msg_t.view_hash IS '已通知的可见卡面指纹，不可见时为空';
COMMENT ON COLUMN fin_ex_wb_task_card_msg_t.deliver_after IS '下次可投递时间，空表示已处理';
COMMENT ON COLUMN fin_ex_wb_task_card_msg_t.creation_date IS '关联登记时间';
COMMENT ON COLUMN fin_ex_wb_task_card_msg_t.last_update_date IS '最近同步时间';

COMMENT ON TABLE fin_ex_wb_task_group_msg_t IS '工作台分组摘要与私聊回答关联及待投递水位';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.task_id IS '绑定任务';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.group_id IS '所属分组';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.session_id IS '投递目标私聊会话';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.message_id IS '首次投递生成的固定回答 ID，未投递时为空';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.view_hash IS '已通知的分组摘要视图指纹，不可见时为空';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.deliver_after IS '下次可投递时间，空表示已处理';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.creation_date IS '关联登记时间';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.last_update_date IS '最近同步时间';

COMMENT ON COLUMN fin_ex_wb_task_human_card_t.card_url IS '最近完整卡面的可选 HTTPS 渲染地址';

COMMENT ON TABLE fin_ex_wb_task_schema_t IS '语义字典';
COMMENT ON COLUMN fin_ex_wb_task_schema_t.tenant_id IS '授权租户';
COMMENT ON COLUMN fin_ex_wb_task_schema_t.app_id IS '发布本版字段字典的应用 ID';
COMMENT ON COLUMN fin_ex_wb_task_schema_t.schema_version IS '不可变发布号';
COMMENT ON COLUMN fin_ex_wb_task_schema_t.definition_json IS '字段类型、语义、可筛选/模糊检索/排序能力与展示名';
COMMENT ON COLUMN fin_ex_wb_task_schema_t.semantic_doc_ref IS '已登记的业务语义说明引用';
COMMENT ON COLUMN fin_ex_wb_task_schema_t.creation_date IS '服务端首次插入采样，更新不覆盖';
COMMENT ON COLUMN fin_ex_wb_task_schema_t.last_update_date IS '本行最后一次有效写入采样，无写入不刷新';

COMMENT ON TABLE fin_ex_wb_task_ext_value_t IS '扩展索引投影';
COMMENT ON COLUMN fin_ex_wb_task_ext_value_t.task_id IS '所属任务';
COMMENT ON COLUMN fin_ex_wb_task_ext_value_t.field_key IS '字典字段键';
COMMENT ON COLUMN fin_ex_wb_task_ext_value_t.tenant_id IS '查询隔离范围';
COMMENT ON COLUMN fin_ex_wb_task_ext_value_t.app_id IS '取自所属任务，与其绑定的字典使用同一应用 ID';
COMMENT ON COLUMN fin_ex_wb_task_ext_value_t.schema_version IS '绑定字典版本';
COMMENT ON COLUMN fin_ex_wb_task_ext_value_t.text_value IS '文本查询值';
COMMENT ON COLUMN fin_ex_wb_task_ext_value_t.number_value IS '数值查询值';
COMMENT ON COLUMN fin_ex_wb_task_ext_value_t.time_value IS '时间查询值';
COMMENT ON COLUMN fin_ex_wb_task_ext_value_t.bool_value IS '布尔查询值';
COMMENT ON COLUMN fin_ex_wb_task_ext_value_t.creation_date IS '服务端首次插入采样，更新不覆盖';
COMMENT ON COLUMN fin_ex_wb_task_ext_value_t.last_update_date IS '本行最后一次有效写入采样，无写入不刷新';

COMMENT ON TABLE fin_ex_wb_calendar_t IS '租户共享日历，日程继承日历的租户和应用';
COMMENT ON COLUMN fin_ex_wb_calendar_t.calendar_id IS '服务端生成的稳定日历 ID';
COMMENT ON COLUMN fin_ex_wb_calendar_t.tenant_id IS '可信租户，卡片共享边界';
COMMENT ON COLUMN fin_ex_wb_calendar_t.app_id IS '日历所属应用，登记时据此确定批次应用';
COMMENT ON COLUMN fin_ex_wb_calendar_t.calendar_name IS '卡片名称，允许同名';
COMMENT ON COLUMN fin_ex_wb_calendar_t.created_by IS '日历创建人，可查看该日历下的全部日程提醒';
COMMENT ON COLUMN fin_ex_wb_calendar_t.creation_date IS '首次写入时刻';
COMMENT ON COLUMN fin_ex_wb_calendar_t.last_update_date IS '最后有效写入时刻';

COMMENT ON TABLE fin_ex_wb_activity_t IS '一条日程一次触发，直接关联一个已确认的工作台任务';
COMMENT ON COLUMN fin_ex_wb_activity_t.activity_id IS '服务端生成的稳定日程 ID';
COMMENT ON COLUMN fin_ex_wb_activity_t.calendar_id IS '所属日历 ID';
COMMENT ON COLUMN fin_ex_wb_activity_t.tenant_id IS '继承卡片的租户';
COMMENT ON COLUMN fin_ex_wb_activity_t.app_id IS '继承卡片的应用';
COMMENT ON COLUMN fin_ex_wb_activity_t.name IS '日程提醒标题';
COMMENT ON COLUMN fin_ex_wb_activity_t.start_time IS '计划展示开始时刻，提醒分页排序键';
COMMENT ON COLUMN fin_ex_wb_activity_t.end_time IS '计划展示结束时刻';
COMMENT ON COLUMN fin_ex_wb_activity_t.participant_json IS '参与人用户 ID 数组，参与人可查看该条日程提醒，任务另行鉴权';
COMMENT ON COLUMN fin_ex_wb_activity_t.activity_owner IS '日程负责人，未提供有效的批次 userId 时作为该日程的安排人';
COMMENT ON COLUMN fin_ex_wb_activity_t.created_by IS '登记创建方业务标识';
COMMENT ON COLUMN fin_ex_wb_activity_t.content IS '展示说明，不作为触发 query';
COMMENT ON COLUMN fin_ex_wb_activity_t.extensions_json IS '登记方扩展业务数据';
COMMENT ON COLUMN fin_ex_wb_activity_t.agent_id IS '负责建单的业务 Agent 标识';
COMMENT ON COLUMN fin_ex_wb_activity_t.task_detail IS '登记的待创建任务原文';
COMMENT ON COLUMN fin_ex_wb_activity_t.trigger_at IS '约定首次触发时刻';
COMMENT ON COLUMN fin_ex_wb_activity_t.arranger_id IS '日程安排人，可查看该条日程提醒。优先取批次 userId，否则取本条 activityowner，到点以该用户发起技能对话';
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
