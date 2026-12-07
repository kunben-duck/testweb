CREATE TABLE IF NOT EXISTS fin_ex_chat_session_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    title VARCHAR(256),
    status VARCHAR(32) NOT NULL,
    channel VARCHAR(64),
    app_id VARCHAR(128),
    app_name VARCHAR(256),
    current_leaf_message_id VARCHAR(64),
    root_session_id VARCHAR(64),
    branch_source_session_id VARCHAR(64),
    branch_source_message_id VARCHAR(64),
    last_node_order BIGINT NOT NULL DEFAULT 0,
    latest_message_seq BIGINT NOT NULL DEFAULT 0,
    last_read_seq BIGINT NOT NULL DEFAULT 0,
    metadata_json TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_session_owner_app_updated
    ON fin_ex_chat_session_t(tenant_id, user_id, app_id, updated_at, id);

CREATE TABLE IF NOT EXISTS fin_ex_chat_message_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    parent_message_id VARCHAR(64),
    node_order BIGINT NOT NULL DEFAULT 0,
    tree_depth INTEGER NOT NULL DEFAULT 0,
    sibling_index INTEGER NOT NULL DEFAULT 0,
    role VARCHAR(32) NOT NULL,
    content TEXT,
    token_count INTEGER,
    run_id VARCHAR(64),
    origin_type VARCHAR(32) NOT NULL DEFAULT 'NORMAL',
    locked BOOLEAN NOT NULL DEFAULT FALSE,
    source_session_id VARCHAR(64),
    source_message_id VARCHAR(64),
    edited_from_message_id VARCHAR(64),
    regenerated_from_message_id VARCHAR(64),
    metadata_json TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    channel NVARCHAR2(64)
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_ex_chat_message_owner_session_node_order
    ON fin_ex_chat_message_t(tenant_id, user_id, session_id, node_order);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_message_owner_session_parent
    ON fin_ex_chat_message_t(tenant_id, user_id, session_id, parent_message_id, role, sibling_index);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_message_owner_session_role_order
    ON fin_ex_chat_message_t(tenant_id, user_id, session_id, role, node_order, created_at);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_message_owner_id
    ON fin_ex_chat_message_t(tenant_id, user_id, id);

CREATE TABLE IF NOT EXISTS fin_ex_chat_message_part_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    message_id VARCHAR(64) NOT NULL,
    run_id VARCHAR(64),
    part_type VARCHAR(64) NOT NULL,
    source_type VARCHAR(128),
    content_text TEXT,
    title VARCHAR(256),
    status VARCHAR(32),
    channel VARCHAR(32),
    display_hint VARCHAR(32),
    visible BOOLEAN,
    payload_json TEXT,
    part_order INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_message_part_owner_message
    ON fin_ex_chat_message_part_t(tenant_id, user_id, session_id, message_id, part_order);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_message_part_owner_run
    ON fin_ex_chat_message_part_t(tenant_id, user_id, run_id, part_order);

CREATE TABLE IF NOT EXISTS fin_ex_chat_message_attachment_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    message_id VARCHAR(64) NOT NULL,
    document_id VARCHAR(64) NOT NULL,
    attachment_order INTEGER NOT NULL DEFAULT 0,
    name VARCHAR(512),
    content_type VARCHAR(128),
    size_bytes BIGINT,
    source_attachment_id VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_message_attachment_owner_message
    ON fin_ex_chat_message_attachment_t(tenant_id, user_id, message_id, attachment_order);

CREATE TABLE IF NOT EXISTS fin_ex_message_feedback_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    message_id VARCHAR(64) NOT NULL,
    run_id VARCHAR(64),
    rating VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    reason_code VARCHAR(128),
    comment_text TEXT,
    metadata_json TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_message_feedback_owner_message
    ON fin_ex_message_feedback_t(tenant_id, user_id, message_id, updated_at DESC);

CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_ex_message_feedback_owner_message
    ON fin_ex_message_feedback_t(tenant_id, user_id, message_id);

CREATE INDEX IF NOT EXISTS idx_fin_ex_message_feedback_owner_session_status
    ON fin_ex_message_feedback_t(tenant_id, user_id, session_id, status, message_id);

CREATE TABLE IF NOT EXISTS fin_ex_chat_share_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    owner_user_id VARCHAR(64) NOT NULL,
    source_session_id VARCHAR(64) NOT NULL,
    source_user_message_id VARCHAR(64),
    source_assistant_message_id VARCHAR(64),
    source_run_id VARCHAR(64),
    title VARCHAR(256),
    scope VARCHAR(32) NOT NULL DEFAULT 'SINGLE_TURN',
    visibility VARCHAR(32) NOT NULL DEFAULT 'INTERNAL',
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    expires_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ,
    snapshot_json TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_share_tenant_status_expires_at
    ON fin_ex_chat_share_t(tenant_id, status, expires_at);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_share_owner_created_at
    ON fin_ex_chat_share_t(tenant_id, owner_user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_share_source_assistant
    ON fin_ex_chat_share_t(tenant_id, source_assistant_message_id);

CREATE TABLE IF NOT EXISTS fin_ex_chat_share_delivery_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    owner_user_id VARCHAR(64) NOT NULL,
    share_id VARCHAR(64) NOT NULL,
    provider VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    target_accounts_json TEXT NOT NULL,
    group_ids_json TEXT NOT NULL,
    title VARCHAR(256),
    content VARCHAR(1024),
    language VARCHAR(64),
    link_url VARCHAR(1024) NOT NULL,
    provider_response_json TEXT,
    error_code VARCHAR(128),
    error_message TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    sent_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_share_delivery_owner_created_at
    ON fin_ex_chat_share_delivery_t(tenant_id, owner_user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_share_delivery_share_created_at
    ON fin_ex_chat_share_delivery_t(tenant_id, share_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_share_delivery_provider_status
    ON fin_ex_chat_share_delivery_t(tenant_id, provider, status, created_at DESC);

CREATE TABLE IF NOT EXISTS fin_ex_chat_run_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    route_type VARCHAR(64),
    agent_code VARCHAR(128),
    runtime_provider VARCHAR(128),
    runtime_session_id VARCHAR(128),
    run_mode VARCHAR(32) NOT NULL DEFAULT 'NEXT',
    parent_message_id VARCHAR(64),
    user_message_id VARCHAR(64),
    assistant_message_id VARCHAR(64),
    first_seq BIGINT,
    last_seq BIGINT,
    cancel_reason VARCHAR(256),
    started_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    metadata_json TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_run_owner_session_status_updated_at
    ON fin_ex_chat_run_t(tenant_id, user_id, session_id, status, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_run_owner_session_created_id_status
    ON fin_ex_chat_run_t(tenant_id, user_id, session_id, created_at DESC, id DESC, status);
CREATE UNIQUE INDEX IF NOT EXISTS uk_fin_ex_chat_run_active_session
    ON fin_ex_chat_run_t(tenant_id, user_id, session_id)
    WHERE status IN ('RUNNING', 'CANCELLING');
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_run_session_last_seq
    ON fin_ex_chat_run_t(session_id, last_seq);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_run_init_reconcile
    ON fin_ex_chat_run_t(status, first_seq, updated_at, id);

CREATE TABLE IF NOT EXISTS fin_ex_chat_interaction_request_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    source_run_id VARCHAR(64) NOT NULL,
    continue_run_id VARCHAR(64),
    user_message_id VARCHAR(64) NOT NULL,
    assistant_message_id VARCHAR(64) NOT NULL,
    runtime_provider VARCHAR(128),
    runtime_binding_id VARCHAR(64),
    runtime_session_id VARCHAR(128),
    approval_id VARCHAR(128),
    interaction_type VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    request_payload_json TEXT,
    response_payload_json TEXT,
    expires_at TIMESTAMPTZ,
    answered_at TIMESTAMPTZ,
    cancelled_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_interaction_owner_session_status
    ON fin_ex_chat_interaction_request_t(tenant_id, user_id, session_id, status, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_interaction_source_run
    ON fin_ex_chat_interaction_request_t(source_run_id);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_interaction_continue_run
    ON fin_ex_chat_interaction_request_t(continue_run_id);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_interaction_reconcile
    ON fin_ex_chat_interaction_request_t(status, updated_at, continue_run_id);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_interaction_approval
    ON fin_ex_chat_interaction_request_t(runtime_provider, runtime_session_id, approval_id);

CREATE TABLE IF NOT EXISTS fin_ex_intent_recognition_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64),
    run_id VARCHAR(64),
    command_id VARCHAR(128),
    query_text TEXT,
    query_hash VARCHAR(64),
    status VARCHAR(32) NOT NULL,
    intent_id VARCHAR(128),
    intent_name VARCHAR(256),
    resource_id VARCHAR(128),
    confidence NUMERIC(8, 6),
    source VARCHAR(64),
    candidate_count INTEGER,
    confidence_threshold NUMERIC(8, 6),
    accepted BOOLEAN,
    route_type VARCHAR(64),
    route_agent_code VARCHAR(128),
    route_reason VARCHAR(512),
    result_message TEXT,
    items_json TEXT,
    raw_response_json TEXT,
    error_message TEXT,
    latency_ms BIGINT,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_intent_recognition_owner_created_at
    ON fin_ex_intent_recognition_t(tenant_id, user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_fin_ex_intent_recognition_session_run
    ON fin_ex_intent_recognition_t(session_id, run_id);
CREATE INDEX IF NOT EXISTS idx_fin_ex_intent_recognition_intent_created_at
    ON fin_ex_intent_recognition_t(intent_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_fin_ex_intent_recognition_resource_accepted_created_at
    ON fin_ex_intent_recognition_t(resource_id, accepted, created_at DESC);

CREATE TABLE IF NOT EXISTS fin_ex_intent_preference_correction_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    intent_access_name VARCHAR(128) NOT NULL,
    session_id VARCHAR(64),
    source_message_id VARCHAR(64) NOT NULL,
    source_type VARCHAR(32) NOT NULL,
    query_text TEXT,
    preference_intent TEXT NOT NULL,
    preference_intent_id NVARCHAR2(128),
    original_intent TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uk_fin_ex_intent_preference_owner_access_source
        UNIQUE (tenant_id, user_id, intent_access_name, source_message_id)
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_intent_preference_owner_access_updated
    ON fin_ex_intent_preference_correction_t(
        tenant_id, user_id, intent_access_name, updated_at DESC, id DESC);

-- Apply before enabling the independent Intent feedback endpoints.
CREATE TABLE IF NOT EXISTS fin_ex_intent_feedback_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    source_message_id VARCHAR(64) NOT NULL,
    intent_access_name VARCHAR(128) NOT NULL,
    feedback_type VARCHAR(32) NOT NULL,
    comment_text TEXT,
    replacement_run_id VARCHAR(64),
    skill_id VARCHAR(128),
    intent_id VARCHAR(128),
    intent_name VARCHAR(256),
    created_at TIMESTAMPTZ NOT NULL,
    -- 同一租户、用户和Run仅允许一条反馈；不按Intent入口分别保存。
    CONSTRAINT uk_fin_ex_intent_feedback_owner_run UNIQUE (tenant_id, user_id, run_id)
);

CREATE TABLE IF NOT EXISTS fin_ex_route_memory_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    item_type VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    query_text TEXT,
    intent_id VARCHAR(128),
    intent_name VARCHAR(256),
    domain_agent_id VARCHAR(128),
    route_source VARCHAR(64),
    clarify_question TEXT,
    clarification_type VARCHAR(128),
    source_run_id VARCHAR(64),
    interaction_request_id VARCHAR(64),
    payload_json TEXT,
    folded_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_route_memory_owner_session_type_status_created_at
    ON fin_ex_route_memory_t(tenant_id, user_id, session_id, item_type, status, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_fin_ex_route_memory_interaction
    ON fin_ex_route_memory_t(interaction_request_id);

CREATE TABLE IF NOT EXISTS fin_ex_chat_run_execution_t (
    id VARCHAR(64) PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    execution_status VARCHAR(32) NOT NULL,
    owner_instance_id VARCHAR(256),
    heartbeat_at TIMESTAMPTZ,
    lease_until TIMESTAMPTZ,
    fencing_token BIGINT NOT NULL DEFAULT 1,
    recovery_strategy VARCHAR(64),
    recovered_by_instance_id VARCHAR(256),
    recovery_attempts INTEGER NOT NULL DEFAULT 0,
    recovery_lease_until TIMESTAMPTZ,
    runtime_resume_token VARCHAR(512),
    metadata_json TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    UNIQUE(run_id)
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_run_execution_status_lease_until
    ON fin_ex_chat_run_execution_t(execution_status, lease_until);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_run_execution_status_recovery_lease_until
    ON fin_ex_chat_run_execution_t(execution_status, recovery_lease_until);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_run_execution_owner_status
    ON fin_ex_chat_run_execution_t(owner_instance_id, execution_status);

CREATE SEQUENCE IF NOT EXISTS fin_ex_chat_event_seq START WITH 1 INCREMENT BY 1;

CREATE TABLE IF NOT EXISTS fin_ex_chat_event_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    seq BIGINT NOT NULL DEFAULT nextval('fin_ex_chat_event_seq'),
    event_type VARCHAR(64) NOT NULL,
    payload_json TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE(session_id, seq)
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_event_run_seq
    ON fin_ex_chat_event_t(run_id, seq);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_event_owner_session_seq
    ON fin_ex_chat_event_t(tenant_id, user_id, session_id, seq);
CREATE INDEX IF NOT EXISTS idx_fin_ex_chat_event_owner_run_seq
    ON fin_ex_chat_event_t(tenant_id, user_id, run_id, seq);

CREATE TABLE IF NOT EXISTS fin_ex_uploaded_document_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64),
    original_name VARCHAR(512) NOT NULL,
    bucket VARCHAR(128) NOT NULL,
    object_key VARCHAR(512) NOT NULL,
    content_type VARCHAR(128),
    size_bytes BIGINT,
    status VARCHAR(32) NOT NULL,
    source VARCHAR(32) NOT NULL DEFAULT 'LOCAL_UPLOAD',
    token_size BIGINT,
    metadata_json TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_uploaded_document_owner_status_updated_at
    ON fin_ex_uploaded_document_t(tenant_id, user_id, status, updated_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_fin_ex_uploaded_document_owner_session_status_updated_at
    ON fin_ex_uploaded_document_t(tenant_id, user_id, session_id, status, updated_at DESC, id DESC);

CREATE TABLE IF NOT EXISTS fin_ex_runtime_binding_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    chat_session_id VARCHAR(64) NOT NULL,
    provider VARCHAR(128) NOT NULL,
    leaf_message_id VARCHAR(64),
    runtime_session_id VARCHAR(128),
    status VARCHAR(64) NOT NULL,
    last_run_id VARCHAR(64),
    expires_at TIMESTAMPTZ,
    metadata_json TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_runtime_binding_owner_session_provider_leaf_status
    ON fin_ex_runtime_binding_t(tenant_id, user_id, chat_session_id, provider, leaf_message_id, status);
CREATE INDEX IF NOT EXISTS idx_fin_ex_runtime_binding_expires_at
    ON fin_ex_runtime_binding_t(expires_at);

-- 先部署DDL，再受控启用观测；不改变现有业务表，不建立异步记录之间的强外键。
CREATE TABLE IF NOT EXISTS fin_ex_turn_trace_t (
    trace_id NVARCHAR2(64) PRIMARY KEY,
    tenant_id NVARCHAR2(64) NOT NULL,
    user_id NVARCHAR2(64) NOT NULL,
    session_id NVARCHAR2(64),
    root_run_id NVARCHAR2(64) NOT NULL,
    root_user_message_id NVARCHAR2(64),
    source_run_id NVARCHAR2(64),
    source_trace_id NVARCHAR2(64),
    current_run_id NVARCHAR2(64),
    origin_type NVARCHAR2(32) NOT NULL,
    current_run_ordinal BIGINT NOT NULL,
    state_version INTEGER NOT NULL,
    status NVARCHAR2(32) NOT NULL,
    is_refusal BOOLEAN NOT NULL DEFAULT false,
    started_at TIMESTAMPTZ NOT NULL,
    first_business_frame_at TIMESTAMPTZ,
    first_business_frame_latency_ms BIGINT,
    finished_at TIMESTAMPTZ,
    duration_ms BIGINT,
    error_code NVARCHAR2(128),
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_trace_owner_time ON fin_ex_turn_trace_t (tenant_id, user_id, started_at, trace_id);

CREATE TABLE IF NOT EXISTS fin_ex_agent_observation_t (
    observation_id NVARCHAR2(64) PRIMARY KEY,
    trace_id NVARCHAR2(64) NOT NULL,
    tenant_id NVARCHAR2(64) NOT NULL,
    user_id NVARCHAR2(64) NOT NULL,
    session_id NVARCHAR2(64) NOT NULL,
    run_id NVARCHAR2(64) NOT NULL,
    user_message_id NVARCHAR2(64),
    parent_observation_id NVARCHAR2(64),
    retry_of_observation_id NVARCHAR2(64),
    attempt_no INTEGER NOT NULL,
    agent_type NVARCHAR2(32) NOT NULL,
    agent_mode NVARCHAR2(32),
    operation NVARCHAR2(32) NOT NULL,
    skill_id NVARCHAR2(128),
    runtime_session_id NVARCHAR2(128),
    status NVARCHAR2(32) NOT NULL,
    outcome NVARCHAR2(32),
    started_at TIMESTAMPTZ NOT NULL,
    first_business_frame_at TIMESTAMPTZ,
    first_business_frame_latency_ms BIGINT,
    finished_at TIMESTAMPTZ,
    duration_ms BIGINT,
    reject_code NVARCHAR2(128),
    reject_reason_code NVARCHAR2(128),
    reject_message TEXT,
    reject_recoverable BOOLEAN,
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_obs_trace_time ON fin_ex_agent_observation_t (tenant_id, user_id, trace_id, started_at, observation_id);
CREATE INDEX IF NOT EXISTS idx_fin_ex_obs_run ON fin_ex_agent_observation_t (tenant_id, user_id, run_id);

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
    schema_version NVARCHAR2(128) NOT NULL,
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
    creation_date TIMESTAMPTZ NOT NULL,
    last_update_date TIMESTAMPTZ NOT NULL,
    CONSTRAINT wb_hcard_pk PRIMARY KEY (task_id, step_id, wait_event_id, card_id),
    CONSTRAINT wb_hcard_receipt_uk UNIQUE (task_id, receipt_id),
    CONSTRAINT wb_hcard_fk_step FOREIGN KEY (task_id, step_id) REFERENCES fin_ex_wb_task_step_t (task_id, step_id),
    CONSTRAINT wb_hcard_ck_seq CHECK (first_output_seq > 0 AND last_output_seq >= first_output_seq),
    CONSTRAINT wb_hcard_ck_action CHECK (action IN ('UPSERT', 'REMOVE')),
    CONSTRAINT wb_hcard_ck_receipt CHECK ((receipt_id IS NULL AND receipt_event_id IS NULL AND receipt_hash IS NULL
        AND handled_by IS NULL AND handled_at IS NULL AND result_summary IS NULL)
        OR (receipt_id IS NOT NULL AND receipt_event_id IS NOT NULL AND receipt_hash IS NOT NULL))
);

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

COMMENT ON TABLE fin_ex_chat_session_t IS '聊天会话表，保存前端用户可见的会话元数据和会话生命周期状态。';
COMMENT ON COLUMN fin_ex_chat_session_t.id IS '会话主键，业务生成的 sessionId。';
COMMENT ON COLUMN fin_ex_chat_session_t.tenant_id IS '租户标识，来自服务端身份上下文，用于多租户数据隔离。';
COMMENT ON COLUMN fin_ex_chat_session_t.user_id IS '系统归属用户标识，优先使用 UserContext.globalUserId，缺省回退 UserContext.userId，用于用户级数据隔离。';
COMMENT ON COLUMN fin_ex_chat_session_t.title IS '会话标题，默认由用户首轮输入截断生成，也可由前端重命名。';
COMMENT ON COLUMN fin_ex_chat_session_t.status IS '会话状态，例如 ACTIVE、ARCHIVED、DELETED；DELETED 表示软删除，不物理删除历史事实数据。';
COMMENT ON COLUMN fin_ex_chat_session_t.channel IS '会话来源渠道，例如 web。';
COMMENT ON COLUMN fin_ex_chat_session_t.app_id IS '会话所属应用标识，用于前端分组和可选列表过滤；不替代 tenant/user 安全隔离。';
COMMENT ON COLUMN fin_ex_chat_session_t.app_name IS '会话所属应用名称的创建时展示快照，不参与查询过滤。';
COMMENT ON COLUMN fin_ex_chat_session_t.current_leaf_message_id IS '当前会话激活路径的叶子消息 ID；历史查询默认沿该节点回溯 active path。';
COMMENT ON COLUMN fin_ex_chat_session_t.root_session_id IS '分支族根会话 ID；普通会话等于自身，分支会话继承源会话根。';
COMMENT ON COLUMN fin_ex_chat_session_t.branch_source_session_id IS '当前会话从哪个源会话分支而来；普通会话为空。';
COMMENT ON COLUMN fin_ex_chat_session_t.branch_source_message_id IS '当前会话从源会话哪条消息分支而来；普通会话为空。';
COMMENT ON COLUMN fin_ex_chat_session_t.last_node_order IS '当前会话内最大消息节点序号，写入新消息时递增生成 node_order。';
COMMENT ON COLUMN fin_ex_chat_session_t.latest_message_seq IS '当前会话最新需要用户查看的 assistant 消息终态事件 sequence；仅在消息可见后单调推进。';
COMMENT ON COLUMN fin_ex_chat_session_t.last_read_seq IS '当前用户已确认展示的消息事件 sequence；只允许单调推进且不能超过 latest_message_seq。';
COMMENT ON COLUMN fin_ex_chat_session_t.metadata_json IS '会话扩展元数据 JSON，保存分支、展示或诊断扩展信息。';
COMMENT ON COLUMN fin_ex_chat_session_t.created_at IS '会话创建时间。';
COMMENT ON COLUMN fin_ex_chat_session_t.updated_at IS '会话最后更新时间，列表排序和最近访问使用。';

COMMENT ON TABLE fin_ex_chat_message_t IS '聊天消息历史表，保存已经完整落库的用户消息和完整 assistant 回复。流式 delta 不直接写入本表。';
COMMENT ON COLUMN fin_ex_chat_message_t.id IS '消息主键，业务生成的 messageId。';
COMMENT ON COLUMN fin_ex_chat_message_t.tenant_id IS '租户标识，来自服务端身份上下文。';
COMMENT ON COLUMN fin_ex_chat_message_t.user_id IS '系统归属用户标识，优先使用 UserContext.globalUserId，缺省回退 UserContext.userId。';
COMMENT ON COLUMN fin_ex_chat_message_t.session_id IS '所属聊天会话 ID，对应 fin_ex_chat_session_t.id。';
COMMENT ON COLUMN fin_ex_chat_message_t.parent_message_id IS '消息树父节点 ID；用于编辑历史问题、重新生成和 active path 回溯。';
COMMENT ON COLUMN fin_ex_chat_message_t.node_order IS '会话内消息节点创建序号，保证历史展示和分支复制排序稳定。';
COMMENT ON COLUMN fin_ex_chat_message_t.tree_depth IS '消息树深度，根可见消息为 0。';
COMMENT ON COLUMN fin_ex_chat_message_t.sibling_index IS '同一父节点下同角色候选序号，用于前端显示历史版本切换。';
COMMENT ON COLUMN fin_ex_chat_message_t.role IS '消息角色，当前主要为 user 或 assistant。';
COMMENT ON COLUMN fin_ex_chat_message_t.content IS '消息完整文本内容。assistant 消息只在 run.completed 后保存完整内容。';
COMMENT ON COLUMN fin_ex_chat_message_t.token_count IS '消息 token 数量，供上下文压缩、统计或成本分析使用，可为空。';
COMMENT ON COLUMN fin_ex_chat_message_t.run_id IS '产生该消息的 runId；分支快照消息不复制 run，因此可为空。';
COMMENT ON COLUMN fin_ex_chat_message_t.origin_type IS '消息来源类型，NORMAL 表示当前会话产生，BRANCH_SNAPSHOT 表示从源会话复制的只读快照。';
COMMENT ON COLUMN fin_ex_chat_message_t.locked IS '消息是否只读；分支历史快照为 true，不能编辑、删除或重新生成。';
COMMENT ON COLUMN fin_ex_chat_message_t.source_session_id IS '分支快照来源会话 ID；普通消息为空。';
COMMENT ON COLUMN fin_ex_chat_message_t.source_message_id IS '分支快照来源消息 ID；普通消息为空。';
COMMENT ON COLUMN fin_ex_chat_message_t.edited_from_message_id IS '编辑历史 user 消息时，新 user 消息对应的原 user 消息 ID。';
COMMENT ON COLUMN fin_ex_chat_message_t.regenerated_from_message_id IS '重新生成 assistant 回复时，新 assistant 消息对应的原 assistant 消息 ID。';
COMMENT ON COLUMN fin_ex_chat_message_t.metadata_json IS '消息扩展元数据 JSON，保存前端展示或诊断扩展信息。';
COMMENT ON COLUMN fin_ex_chat_message_t.created_at IS '消息创建时间。';
COMMENT ON COLUMN fin_ex_chat_message_t.channel IS '首次创建消息的请求端侧来源；旧消息未知时为空，复用消息不覆盖，分支快照保留来源。';

COMMENT ON TABLE fin_ex_chat_message_part_t IS '聊天消息结构化过程表，保存 assistant 正文快照、思考、工具调用、进度、agent 调用等历史回显信息。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.id IS '消息 part 主键，业务生成的 partId。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.tenant_id IS '租户标识，来自服务端身份上下文。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.user_id IS '系统归属用户标识，优先使用 UserContext.globalUserId，缺省回退 UserContext.userId。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.session_id IS 'part 所属聊天会话 ID。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.message_id IS 'part 所属 assistant 消息 ID，对应 fin_ex_chat_message_t.id。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.run_id IS '产生该 part 的 runId；分支快照 part 可继承来源 runId。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.part_type IS 'part 类型：ANSWER、MESSAGE_SNAPSHOT、PROGRESS、METADATA、AGENT、THINKING、TOOL、REFERENCE、CARD、AGENT_CLARIFICATION_REQUEST、AGENT_CLARIFICATION_RESPONSE、INTENT_CLARIFICATION_REQUEST、INTENT_CLARIFICATION_RESPONSE、DOMAIN_AGENT_REFUSAL、ROUTE_SWITCH_CONFIRMATION_REQUEST、ROUTE_SWITCH_CONFIRMATION_RESPONSE、ROUTE_SWITCH_DECLINED、RUNTIME_EVENT。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.source_type IS '下游原始事件类型，例如 agent、relay-progress、tool_call_streaming。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.content_text IS '可展示文本摘要，例如最终回答、进度文本、工具输入预览。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.title IS '前端展示标题，例如运行进度、思考过程或工具调用；为空时应用层按 part_type 默认生成。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.status IS '展示状态，例如 INFO、STARTED、STREAMING、COMPLETED、FAILED、UNKNOWN；为空时应用层按 part_type 和 payload 默认生成。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.channel IS '展示频道，例如 answer、progress、metadata、agent、thinking、tool、runtime。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.display_hint IS '展示建议，例如 inline、collapsible、hidden、debug。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.visible IS '是否默认展示该 part；ANSWER、MESSAGE_SNAPSHOT 和 debug 类 runtime event 默认不展示，避免和正文重复或噪音过多。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.payload_json IS '结构化展示载荷 JSON，保存脱敏限长后的 ChatService 标准 payload。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.part_order IS '同一 assistant 消息内 part 展示顺序。';
COMMENT ON COLUMN fin_ex_chat_message_part_t.created_at IS 'part 创建时间。';

COMMENT ON TABLE fin_ex_chat_message_attachment_t IS '聊天消息附件引用表，保存用户消息与文档库资产的关联事实。';
COMMENT ON COLUMN fin_ex_chat_message_attachment_t.id IS '消息附件引用主键，业务生成的 attachmentRefId。';
COMMENT ON COLUMN fin_ex_chat_message_attachment_t.tenant_id IS '租户标识，来自服务端身份上下文。';
COMMENT ON COLUMN fin_ex_chat_message_attachment_t.user_id IS '系统归属用户标识，优先使用 UserContext.globalUserId，缺省回退 UserContext.userId。';
COMMENT ON COLUMN fin_ex_chat_message_attachment_t.session_id IS '附件引用所属聊天会话 ID。';
COMMENT ON COLUMN fin_ex_chat_message_attachment_t.message_id IS '附件引用所属消息 ID。';
COMMENT ON COLUMN fin_ex_chat_message_attachment_t.document_id IS '被引用的文档库资产 ID。';
COMMENT ON COLUMN fin_ex_chat_message_attachment_t.attachment_order IS '同一消息内附件展示顺序。';
COMMENT ON COLUMN fin_ex_chat_message_attachment_t.name IS '附件展示名称快照，通常为原始文件名。';
COMMENT ON COLUMN fin_ex_chat_message_attachment_t.content_type IS '附件 MIME 类型快照。';
COMMENT ON COLUMN fin_ex_chat_message_attachment_t.size_bytes IS '附件字节大小快照。';
COMMENT ON COLUMN fin_ex_chat_message_attachment_t.source_attachment_id IS '分支复制时的来源附件引用 ID；普通附件为空。';
COMMENT ON COLUMN fin_ex_chat_message_attachment_t.created_at IS '附件引用创建时间。';

COMMENT ON TABLE fin_ex_message_feedback_t IS '消息反馈表，保存用户对 assistant 消息的点赞、点踩和原因说明。';
COMMENT ON COLUMN fin_ex_message_feedback_t.id IS '反馈主键，业务生成的 feedbackId。';
COMMENT ON COLUMN fin_ex_message_feedback_t.tenant_id IS '租户标识，来自服务端身份上下文。';
COMMENT ON COLUMN fin_ex_message_feedback_t.user_id IS '系统归属用户标识，优先使用 UserContext.globalUserId，缺省回退 UserContext.userId。';
COMMENT ON COLUMN fin_ex_message_feedback_t.session_id IS '被反馈消息所属会话 ID。';
COMMENT ON COLUMN fin_ex_message_feedback_t.message_id IS '被反馈的 assistant 消息 ID，对应 fin_ex_chat_message_t.id。';
COMMENT ON COLUMN fin_ex_message_feedback_t.run_id IS '反馈关联的 runId，可为空；存在时必须与消息属于同一会话。';
COMMENT ON COLUMN fin_ex_message_feedback_t.rating IS '反馈评级，例如 LIKE、DISLIKE；取消状态下保留最后一次有效评级。';
COMMENT ON COLUMN fin_ex_message_feedback_t.status IS '当前反馈状态，ACTIVE 表示仍有效，CANCELLED 表示当前用户已撤销点赞或点踩。';
COMMENT ON COLUMN fin_ex_message_feedback_t.reason_code IS '结构化反馈原因编码，便于统计归因。';
COMMENT ON COLUMN fin_ex_message_feedback_t.comment_text IS '用户补充的反馈说明文本。';
COMMENT ON COLUMN fin_ex_message_feedback_t.metadata_json IS '反馈扩展元数据 JSON，保存前端或诊断信息。';
COMMENT ON COLUMN fin_ex_message_feedback_t.created_at IS '反馈创建时间。';
COMMENT ON COLUMN fin_ex_message_feedback_t.updated_at IS '反馈最后更新时间。';

COMMENT ON TABLE fin_ex_chat_share_t IS '聊天分享表，保存单轮问答或用户明确选择消息的固定展示快照。';
COMMENT ON COLUMN fin_ex_chat_share_t.id IS '分享主键，业务生成的 shareId。';
COMMENT ON COLUMN fin_ex_chat_share_t.tenant_id IS '租户标识，用于分享查看时的默认租户级隔离。';
COMMENT ON COLUMN fin_ex_chat_share_t.owner_user_id IS '创建分享的系统归属用户标识。';
COMMENT ON COLUMN fin_ex_chat_share_t.source_session_id IS '来源聊天会话 ID。';
COMMENT ON COLUMN fin_ex_chat_share_t.source_user_message_id IS '首条来源 user 消息 ID；纯 assistant 多消息分享时为空。';
COMMENT ON COLUMN fin_ex_chat_share_t.source_assistant_message_id IS '首条来源 assistant 消息 ID；纯 user 多消息分享时为空。';
COMMENT ON COLUMN fin_ex_chat_share_t.source_run_id IS '单轮分享的来源 runId；多消息分享可能跨多个 run，因此为空。';
COMMENT ON COLUMN fin_ex_chat_share_t.title IS '分享标题；为空时由应用层根据首条非空来源消息生成。';
COMMENT ON COLUMN fin_ex_chat_share_t.scope IS '分享范围，SINGLE_TURN 或 SELECTED_MESSAGES。';
COMMENT ON COLUMN fin_ex_chat_share_t.visibility IS '访问模型，首版固定 INTERNAL，具体权限由 ChatShareAccessPolicy 判断。';
COMMENT ON COLUMN fin_ex_chat_share_t.status IS '分享状态，ACTIVE 表示可访问，REVOKED 表示创建者或删除会话后撤销。';
COMMENT ON COLUMN fin_ex_chat_share_t.expires_at IS '分享过期时间；为空表示不过期。';
COMMENT ON COLUMN fin_ex_chat_share_t.revoked_at IS '分享撤销时间；未撤销为空。';
COMMENT ON COLUMN fin_ex_chat_share_t.snapshot_json IS '固定展示快照 JSON，保存单轮问答或明确选中的消息、visible=true 的 parts 和附件展示信息；不保存反馈、Cookie 或鉴权信息。';
COMMENT ON COLUMN fin_ex_chat_share_t.created_at IS '分享创建时间。';
COMMENT ON COLUMN fin_ex_chat_share_t.updated_at IS '分享最后更新时间。';

COMMENT ON TABLE fin_ex_chat_share_delivery_t IS '聊天消息分享发送记录表，保存分享链接发送到 WeLink 等 provider 的请求摘要和发送结果。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.id IS '发送记录主键，业务生成的 deliveryId。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.tenant_id IS '租户标识，用于发送记录归属隔离。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.owner_user_id IS '分享创建者系统归属用户标识，首版默认只有创建者可发送。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.share_id IS '被发送的分享 ID，对应 fin_ex_chat_share_t.id。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.provider IS '发送 provider 编码，例如 welink。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.status IS '发送状态，SUCCESS 表示 provider 确认成功，FAILED 表示发送失败。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.target_accounts_json IS '目标用户账号 JSON 数组，来自前端入参去空去重后的结果。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.group_ids_json IS '目标群组 ID JSON 数组，来自前端入参去空去重后的结果。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.title IS '发送卡片标题，优先使用请求覆盖值，否则使用分享标题。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.content IS '发送卡片正文摘要，按配置长度截断后保存。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.language IS '前端透传语言标识。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.link_url IS '发送给 provider 的分享页完整 URL。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.provider_response_json IS 'provider 安全响应摘要 JSON，不保存 Cookie、Authorization 或企业鉴权头。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.error_code IS '发送失败错误码；成功时为空。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.error_message IS '发送失败错误信息；成功时为空。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.created_at IS '发送记录创建时间。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.sent_at IS 'provider 调用完成时间。';
COMMENT ON COLUMN fin_ex_chat_share_delivery_t.updated_at IS '发送记录最后更新时间。';

COMMENT ON TABLE fin_ex_chat_run_t IS '单轮聊天运行表，保存一次用户提问对应的后台 run 生命周期事实。';
COMMENT ON COLUMN fin_ex_chat_run_t.id IS 'run 主键，业务生成的 runId，用于 stop、retry、事件关联和排障。';
COMMENT ON COLUMN fin_ex_chat_run_t.tenant_id IS '租户标识，来自服务端身份上下文。';
COMMENT ON COLUMN fin_ex_chat_run_t.user_id IS '系统归属用户标识，优先使用 UserContext.globalUserId，缺省回退 UserContext.userId。';
COMMENT ON COLUMN fin_ex_chat_run_t.session_id IS 'run 所属前端聊天会话 ID。';
COMMENT ON COLUMN fin_ex_chat_run_t.status IS 'run 生命周期状态，包括 RUNNING、CANCELLING、CANCELLED、COMPLETED、WAITING_USER、FAILED。';
COMMENT ON COLUMN fin_ex_chat_run_t.route_type IS '本轮路由类型，例如 DOMAIN_AGENT、AGENT_RUNTIME、SYSTEM_RESPONSE。';
COMMENT ON COLUMN fin_ex_chat_run_t.agent_code IS '本轮命中的 DomainAgent 编码；非 DomainAgent 路由时为空。';
COMMENT ON COLUMN fin_ex_chat_run_t.runtime_provider IS '本轮使用的 AgentRuntime provider，例如 relay。';
COMMENT ON COLUMN fin_ex_chat_run_t.runtime_session_id IS 'AgentRuntime 内部会话 ID，用于 Runtime 多轮续接。';
COMMENT ON COLUMN fin_ex_chat_run_t.run_mode IS '本轮消息树写入模式，包括 NEXT、EDIT_USER、REGENERATE_ASSISTANT。';
COMMENT ON COLUMN fin_ex_chat_run_t.parent_message_id IS '本轮 run 挂接的消息树父节点。';
COMMENT ON COLUMN fin_ex_chat_run_t.user_message_id IS '本轮输入对应的用户消息 ID；重新生成时指向原用户消息。';
COMMENT ON COLUMN fin_ex_chat_run_t.assistant_message_id IS 'run.completed 后保存的完整 assistant 消息 ID。';
COMMENT ON COLUMN fin_ex_chat_run_t.first_seq IS 'run.started 持久化后的首个事件序号。';
COMMENT ON COLUMN fin_ex_chat_run_t.last_seq IS '该 run 当前最后一个已持久化事件序号。';
COMMENT ON COLUMN fin_ex_chat_run_t.cancel_reason IS 'run 被 stop 或系统取消时记录的取消原因。';
COMMENT ON COLUMN fin_ex_chat_run_t.started_at IS 'run 开始执行时间。';
COMMENT ON COLUMN fin_ex_chat_run_t.finished_at IS 'run 进入终态时间。';
COMMENT ON COLUMN fin_ex_chat_run_t.metadata_json IS 'run 扩展诊断元数据 JSON，例如 retryOfRunId、路由诊断信息。';
COMMENT ON COLUMN fin_ex_chat_run_t.created_at IS 'run 记录创建时间。';
COMMENT ON COLUMN fin_ex_chat_run_t.updated_at IS 'run 记录最后更新时间。';

COMMENT ON TABLE fin_ex_chat_interaction_request_t IS '聊天等待用户输入请求表，保存 Relay 澄清、审批等协议级 Interaction 等待态和续接信息。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.id IS 'Interaction 请求主键，业务生成的 interactionId。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.tenant_id IS '租户标识，来自服务端身份上下文。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.user_id IS '系统归属用户标识，优先使用 UserContext.globalUserId，缺省回退 UserContext.userId。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.session_id IS 'Interaction 请求所属聊天会话 ID。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.source_run_id IS '触发等待态的原始 runId。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.continue_run_id IS '用户提交响应后创建的续接 runId。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.user_message_id IS '原始用户问题消息 ID；续接时不再创建新的普通 user 消息。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.assistant_message_id IS '承载澄清请求、用户回答和最终回答的 assistant 消息 ID。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.runtime_provider IS '等待请求来源 Runtime provider，例如 relay。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.runtime_binding_id IS '触发等待态时使用的 RuntimeBinding ID，续接时复用并刷新该绑定。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.runtime_session_id IS 'Runtime 实际会话 ID，用于 resume 后提交 approval-result。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.approval_id IS 'Relay approval-request 返回的 approval_id，由后端保存并用于续接，前端无需传入。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.interaction_type IS '等待类型：AGENT_CLARIFICATION、INTENT_CLARIFICATION、ROUTE_SWITCH_CONFIRMATION 等。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.status IS '等待请求状态：WAITING、RESPONDING、ANSWERED、CANCELLED、EXPIRED。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.request_payload_json IS 'Relay 原始澄清/审批请求 payload，脱敏后保存，用于续接和排障。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.response_payload_json IS '用户提交的澄清/审批响应 payload，脱敏后保存。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.expires_at IS '等待请求过期时间，由 financeex.chat-interaction.default-expire-duration 计算；为空表示不过期。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.answered_at IS '等待请求被成功续接并完成的时间。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.cancelled_at IS '等待请求被取消的时间。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.created_at IS '等待请求创建时间。';
COMMENT ON COLUMN fin_ex_chat_interaction_request_t.updated_at IS '等待请求最后更新时间。';

COMMENT ON TABLE fin_ex_intent_recognition_t IS '意图识别记录表，保存每次实际调用意图服务后的输入、识别结果和最终路由采纳结果，用于准确率统计和问题定位；该表是旁路记录，不参与聊天主链路决策。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.id IS '记录主键，业务生成的 intentrecId。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.tenant_id IS '租户标识，来自服务端身份上下文。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.user_id IS '系统归属用户标识，优先使用 UserContext.globalUserId，缺省回退 UserContext.userId。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.session_id IS '触发意图识别的聊天会话 ID。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.run_id IS '触发意图识别的 ChatService runId。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.command_id IS '前端或调用方传入的命令标识，用于幂等排障。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.query_text IS '本轮用户问题文本，按 financeex.intent-record.max-query-length 截断。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.query_hash IS '本轮用户问题文本 SHA-256 摘要，用于重复问题统计。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.status IS '识别记录状态，例如 SUCCESS、NO_MATCH、FAILED、DEGRADED。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.intent_id IS '意图服务返回的意图 ID。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.intent_name IS '意图服务返回的意图名称。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.resource_id IS '意图服务推荐的资源或技能 ID，例如 resourceInstruction.resourceId。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.confidence IS '意图服务返回的最高候选置信度。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.source IS '意图候选来源，例如 llm。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.candidate_count IS '本次意图识别返回的候选数量。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.confidence_threshold IS '本次路由采用的置信度阈值。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.accepted IS '该意图候选是否被最终路由采纳。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.route_type IS '最终路由类型，例如 DOMAIN_AGENT、AGENT_RUNTIME、SYSTEM_RESPONSE。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.route_agent_code IS '最终路由选中的 agent 或 skill 编码。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.route_reason IS '最终路由原因或降级说明。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.result_message IS '意图服务返回的识别解释文本。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.items_json IS '意图服务返回的候选 items JSON，按配置截断。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.raw_response_json IS '意图服务原始响应 JSON，按配置截断；不保存 Cookie、Authorization 或请求头。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.error_message IS '识别失败、降级或无匹配时的错误说明。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.latency_ms IS '意图服务调用耗时，单位毫秒。';
COMMENT ON COLUMN fin_ex_intent_recognition_t.created_at IS '记录创建时间。';

COMMENT ON TABLE fin_ex_intent_preference_correction_t IS '用户显式选择的意图路由偏好，按租户、用户和Intent入口跨会话提供给后续意图识别。';
COMMENT ON COLUMN fin_ex_intent_preference_correction_t.id IS '偏好记录主键，业务生成的intent_pref ID。';
COMMENT ON COLUMN fin_ex_intent_preference_correction_t.tenant_id IS '租户标识，来自服务端身份上下文。';
COMMENT ON COLUMN fin_ex_intent_preference_correction_t.user_id IS '系统归属用户标识。';
COMMENT ON COLUMN fin_ex_intent_preference_correction_t.intent_access_name IS '偏好生效的逻辑Intent入口，区分大小写，不拼接request-access-name-prefix。';
COMMENT ON COLUMN fin_ex_intent_preference_correction_t.session_id IS '产生本次选择的聊天会话。';
COMMENT ON COLUMN fin_ex_intent_preference_correction_t.source_message_id IS '产生本次偏好的可信user消息ID，同一来源重复提交会覆盖。';
COMMENT ON COLUMN fin_ex_intent_preference_correction_t.source_type IS '偏好来源：INTENT_CANDIDATE为候选选择，AMBIGUOUS_ROUTE为模糊意图人工选择，INTENT_FEEDBACK_CORRECT为准确反馈，INTENT_FEEDBACK_SWITCH为候选改选反馈。';
COMMENT ON COLUMN fin_ex_intent_preference_correction_t.query_text IS '产生本次偏好的原始可信用户问题。';
COMMENT ON COLUMN fin_ex_intent_preference_correction_t.preference_intent IS '用户最终选择的意图名称。';
COMMENT ON COLUMN fin_ex_intent_preference_correction_t.preference_intent_id IS '用户选择的偏好意图ID；来自已有选择结果，缺失或无效时为空，不作为可信路由身份。';
COMMENT ON COLUMN fin_ex_intent_preference_correction_t.original_intent IS '原始识别意图名称；模糊意图没有唯一原始结果时为空。';
COMMENT ON COLUMN fin_ex_intent_preference_correction_t.created_at IS '记录首次创建时间。';
COMMENT ON COLUMN fin_ex_intent_preference_correction_t.updated_at IS '记录最后一次选择更新时间，也是发送给Intent的timestamp。';

COMMENT ON TABLE fin_ex_intent_feedback_t IS '按租户、用户和Run保存意图评价，首次有效提交后不可修改，相同提交幂等；用于历史回显及自动偏好联动，不代表系统实际路由事实。';
COMMENT ON COLUMN fin_ex_intent_feedback_t.id IS '反馈记录主键，业务生成的intent_fb ID。';
COMMENT ON COLUMN fin_ex_intent_feedback_t.tenant_id IS '租户标识，来自服务端可信身份上下文。';
COMMENT ON COLUMN fin_ex_intent_feedback_t.user_id IS '系统归属用户标识，来自UserContext.ownerUserId。';
COMMENT ON COLUMN fin_ex_intent_feedback_t.session_id IS '被评价Run所属的聊天会话ID，由服务端读取。';
COMMENT ON COLUMN fin_ex_intent_feedback_t.run_id IS '被评价的ChatService Run ID，同一归属下仅允许首次反馈，不按Intent入口分别保存。';
COMMENT ON COLUMN fin_ex_intent_feedback_t.source_message_id IS '被评价Run关联的可信user消息ID，不是assistant消息ID。';
COMMENT ON COLUMN fin_ex_intent_feedback_t.intent_access_name IS '反馈及偏好使用的逻辑Intent入口，区分大小写，不拼接request-access-name-prefix；聚合专家使用被评价Run保存的专家入口。';
COMMENT ON COLUMN fin_ex_intent_feedback_t.feedback_type IS '反馈类型：CORRECT表示认可意图，INCORRECT_COMMENT表示仅提交错误说明，INCORRECT_SWITCH表示改选候选技能。';
COMMENT ON COLUMN fin_ex_intent_feedback_t.comment_text IS '仅INCORRECT_COMMENT必填的错误说明，trim后非空且最多1024个Unicode码点；其他反馈类型为空。';
COMMENT ON COLUMN fin_ex_intent_feedback_t.replacement_run_id IS '仅INCORRECT_SWITCH必填的已受理替代Run ID，与被评价Run属于同一会话和user消息。';
COMMENT ON COLUMN fin_ex_intent_feedback_t.skill_id IS '仅INCORRECT_SWITCH必填的用户改选目标DomainAgent技能ID，不代表替代Run重路由后的最终技能。';
COMMENT ON COLUMN fin_ex_intent_feedback_t.intent_id IS '用户提交的selectedIntent意图摘要ID，可空，不作为系统实际路由事实。';
COMMENT ON COLUMN fin_ex_intent_feedback_t.intent_name IS '用户认可或改选的意图名称；CORRECT有明确目标时提供，INCORRECT_SWITCH必填，纯文字错误为空；用于自动偏好，不作为系统实际路由事实。';
COMMENT ON COLUMN fin_ex_intent_feedback_t.created_at IS '首次有效反馈的服务端UTC创建时间；相同提交幂等重试不刷新。';

COMMENT ON TABLE fin_ex_route_memory_t IS '会话意图路由记忆表，保存最新成功路由摘要和未完成意图澄清链路，不参与普通语义记忆检索。';
COMMENT ON COLUMN fin_ex_route_memory_t.id IS 'RouteMemory 主键，业务生成的 rmemId。';
COMMENT ON COLUMN fin_ex_route_memory_t.tenant_id IS '租户标识，来自服务端身份上下文。';
COMMENT ON COLUMN fin_ex_route_memory_t.user_id IS '系统归属用户标识，优先使用 UserContext.globalUserId，缺省回退 UserContext.userId。';
COMMENT ON COLUMN fin_ex_route_memory_t.session_id IS '路由记忆所属聊天会话 ID。';
COMMENT ON COLUMN fin_ex_route_memory_t.item_type IS '记忆类型：ROUTE 表示成功路由摘要，CLARIFY 表示未完成意图澄清记录。';
COMMENT ON COLUMN fin_ex_route_memory_t.status IS '记忆状态：ACTIVE、FOLDED。';
COMMENT ON COLUMN fin_ex_route_memory_t.query_text IS '触发该路由或澄清的用户问题。';
COMMENT ON COLUMN fin_ex_route_memory_t.intent_id IS '意图服务返回的 intentId。';
COMMENT ON COLUMN fin_ex_route_memory_t.intent_name IS '意图服务返回的 intentName 或展示名称。';
COMMENT ON COLUMN fin_ex_route_memory_t.domain_agent_id IS '最终绑定或显式选择的 DomainAgentId。';
COMMENT ON COLUMN fin_ex_route_memory_t.route_source IS '路由来源，例如 intent-agent、front-selected、user-confirmed。';
COMMENT ON COLUMN fin_ex_route_memory_t.clarify_question IS '意图服务返回并展示给用户的澄清问题。';
COMMENT ON COLUMN fin_ex_route_memory_t.clarification_type IS '意图服务返回的澄清类型，例如 AMBIGUOUS_ROUTE。';
COMMENT ON COLUMN fin_ex_route_memory_t.source_run_id IS '创建该路由记忆的 runId。';
COMMENT ON COLUMN fin_ex_route_memory_t.interaction_request_id IS '意图澄清对应的 Interaction 请求 ID。';
COMMENT ON COLUMN fin_ex_route_memory_t.payload_json IS '路由或澄清原始摘要 payload，脱敏后保存用于排障。';
COMMENT ON COLUMN fin_ex_route_memory_t.folded_at IS '澄清链路被最终路由折叠的时间。';
COMMENT ON COLUMN fin_ex_route_memory_t.created_at IS '记录创建时间。';
COMMENT ON COLUMN fin_ex_route_memory_t.updated_at IS '记录更新时间。';

COMMENT ON TABLE fin_ex_chat_run_execution_t IS '聊天 run 执行控制面表，保存实例归属、心跳、租约、恢复策略和 fencing token，不承载用户业务状态。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.id IS '执行控制面记录主键，业务生成的 executionId。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.run_id IS '关联的业务 runId，对应 fin_ex_chat_run_t.id；唯一。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.tenant_id IS '租户标识，冗余自 run，用于多租户扫描、排障和恢复负载治理。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.user_id IS '系统归属用户标识，冗余自 run，用于用户级排障。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.session_id IS 'run 所属聊天会话 ID，冗余自 run。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.execution_status IS '执行控制面状态，包括 RUNNING、CANCELLING、RECOVERING、COMPLETED、FAILED、CANCELLED。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.owner_instance_id IS '当前拥有该 run 执行权的应用实例运行 ID，由 ApplicationInstanceIdProvider 提供。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.heartbeat_at IS 'owner 实例最后一次刷新心跳的时间。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.lease_until IS 'owner 实例运行租约到期时间；watchdog 以该字段判定 stale run。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.fencing_token IS '写事件栅栏令牌；接管或恢复抢占时递增，用于拒绝旧实例迟到输出。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.recovery_strategy IS '最近一次 stale run 恢复使用的策略，例如 MANUAL_CONFIRMATION、FAIL_FAST、RUNTIME_TAKEOVER。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.recovered_by_instance_id IS '最近一次执行恢复动作的实例运行 ID。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.recovery_attempts IS 'stale run 恢复尝试次数。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.recovery_lease_until IS 'RECOVERING 状态的恢复租约到期时间，防止恢复实例再次挂掉后永久卡住。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.runtime_resume_token IS 'Runtime 可靠断点接管所需的恢复 token；当前 Runtime 不支持时为空。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.metadata_json IS '执行控制面扩展元数据 JSON，用于排障和未来策略扩展。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.created_at IS '执行控制面记录创建时间。';
COMMENT ON COLUMN fin_ex_chat_run_execution_t.updated_at IS '执行控制面记录最后更新时间。';

COMMENT ON SEQUENCE fin_ex_chat_event_seq IS '聊天事件恢复游标序号生成器，由数据库统一生成 seq，供 WebSocket/SSE 断点恢复使用。';

COMMENT ON TABLE fin_ex_chat_event_t IS '聊天事件事实表，保存 ChatService 标准事件，例如 run.started、message.delta、message.snapshot、runtime.progress、runtime.tool、runtime.reference、runtime.card、message.completed、run.completed、run.failed、run.cancelled；tenant_id/user_id/session_id/run_id 是防止多用户、多会话串线的事实边界。';
COMMENT ON COLUMN fin_ex_chat_event_t.id IS '事件主键，业务生成的 eventId。';
COMMENT ON COLUMN fin_ex_chat_event_t.tenant_id IS '租户标识，来自服务端身份上下文；SSE/WS 恢复查询必须携带该字段。';
COMMENT ON COLUMN fin_ex_chat_event_t.user_id IS '系统归属用户标识，优先使用 UserContext.globalUserId，缺省回退 UserContext.userId；SSE/WS 恢复查询必须携带该字段。';
COMMENT ON COLUMN fin_ex_chat_event_t.session_id IS '事件所属聊天会话 ID；写入时必须与 run 所属 session 一致。';
COMMENT ON COLUMN fin_ex_chat_event_t.run_id IS '事件所属 runId，对应 fin_ex_chat_run_t.id；写入时必须与 session、tenant、user 归属一致。';
COMMENT ON COLUMN fin_ex_chat_event_t.seq IS '事件恢复游标序号，由数据库 sequence 生成；同一会话内按 seq 补发。';
COMMENT ON COLUMN fin_ex_chat_event_t.event_type IS 'ChatService 标准事件类型，例如 run.started、message.delta、message.snapshot、message.completed、runtime.progress、runtime.metadata、runtime.agent、runtime.thinking、runtime.tool、runtime.reference、runtime.card、runtime.event、run.completed、run.failed、run.cancelled；大对象分片通过 payload.fragment/itemId/delta/complete 表达。';
COMMENT ON COLUMN fin_ex_chat_event_t.payload_json IS '事件载荷 JSON，保存前端可消费的 delta、状态、分片标记和诊断字段。';
COMMENT ON COLUMN fin_ex_chat_event_t.created_at IS '事件创建并落库时间。';

COMMENT ON TABLE fin_ex_uploaded_document_t IS '用户文档库表，保存统一 documentId、目标 provider 位置、处理状态和可引用元数据。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.id IS '文档主键，业务生成的 documentId。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.tenant_id IS '租户标识，来自服务端身份上下文。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.user_id IS '系统归属用户标识，优先使用 UserContext.globalUserId，缺省回退 UserContext.userId。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.session_id IS '文档关联的聊天会话 ID，可为空；为空表示用户文档库资产。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.original_name IS '用户上传或文档库展示的原始文件名。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.bucket IS '文档 provider 编码或对象存储 bucket；domain-agent 等 HTTP provider 使用 providerCode。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.object_key IS 'provider 内部稳定定位符；对象存储为 object key，HTTP provider 可为下游 docId 或 domain-agent-url:{sha256(url)}，不保存完整 URL。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.content_type IS '文档 MIME 类型。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.size_bytes IS '文档字节大小。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.status IS '文档状态，例如 AVAILABLE、PROCESSING、FAILED、DELETED。只有 AVAILABLE 可作为聊天附件。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.source IS '文档来源，例如 LOCAL_UPLOAD、LIBRARY、CONNECTOR、EDM_UPLOAD、S3_UPLOAD。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.token_size IS '文档解析后的 token 数量，供上下文预算和检索使用。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.metadata_json IS '文档扩展元数据 JSON，例如 providerCode、providerDocument、capabilities、上传上下文或处理诊断。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.created_at IS '文档记录创建时间。';
COMMENT ON COLUMN fin_ex_uploaded_document_t.updated_at IS '文档记录最后更新时间。';

COMMENT ON TABLE fin_ex_runtime_binding_t IS 'Runtime 续接绑定表，保存会话到 Relay Runtime 内部 session 的多轮绑定关系。';
COMMENT ON COLUMN fin_ex_runtime_binding_t.id IS '绑定主键，业务生成的 bindingId。';
COMMENT ON COLUMN fin_ex_runtime_binding_t.tenant_id IS '租户标识，来自服务端身份上下文。';
COMMENT ON COLUMN fin_ex_runtime_binding_t.user_id IS '系统归属用户标识，优先使用 UserContext.globalUserId，缺省回退 UserContext.userId。';
COMMENT ON COLUMN fin_ex_runtime_binding_t.chat_session_id IS '前端聊天会话 ID，对应 fin_ex_chat_session_t.id。';
COMMENT ON COLUMN fin_ex_runtime_binding_t.provider IS 'AgentRuntime provider 编码，例如 relay。';
COMMENT ON COLUMN fin_ex_runtime_binding_t.leaf_message_id IS '该 Runtime 内部会话对应的前端消息树叶子，避免历史编辑后复用错误上下文。';
COMMENT ON COLUMN fin_ex_runtime_binding_t.runtime_session_id IS 'AgentRuntime 内部会话 ID，用于后续请求续接上下文。';
COMMENT ON COLUMN fin_ex_runtime_binding_t.status IS '绑定状态：ACTIVE 可直接续接，RESUMABLE 仅在重新路由到同一 Runtime 时恢复，CANCELLED 不可恢复。';
COMMENT ON COLUMN fin_ex_runtime_binding_t.last_run_id IS '最近一次使用该绑定的 runId。';
COMMENT ON COLUMN fin_ex_runtime_binding_t.expires_at IS '绑定过期时间，超过后不再自动续接。';
COMMENT ON COLUMN fin_ex_runtime_binding_t.metadata_json IS '绑定扩展元数据 JSON，保存 provider 诊断或运行信息。';
COMMENT ON COLUMN fin_ex_runtime_binding_t.created_at IS '绑定创建时间。';
COMMENT ON COLUMN fin_ex_runtime_binding_t.updated_at IS '绑定最后更新时间。';

COMMENT ON TABLE fin_ex_turn_trace_t IS '完整问答观测，包含人工及异步等待；best-effort，不作为业务裁决或计费依据。';
COMMENT ON COLUMN fin_ex_turn_trace_t.trace_id IS '问答观测主键，服务端生成turn_标识，与原日志Trace无关。';
COMMENT ON COLUMN fin_ex_turn_trace_t.tenant_id IS '服务端可信租户标识。';
COMMENT ON COLUMN fin_ex_turn_trace_t.user_id IS '服务端可信归属用户标识。';
COMMENT ON COLUMN fin_ex_turn_trace_t.session_id IS 'ChatService会话ID，Trace准入前可为空。';
COMMENT ON COLUMN fin_ex_turn_trace_t.root_run_id IS '首次问答启动分配的Run ID。';
COMMENT ON COLUMN fin_ex_turn_trace_t.root_user_message_id IS '最初可信user消息ID，后续澄清新增消息不覆盖。';
COMMENT ON COLUMN fin_ex_turn_trace_t.source_run_id IS '编辑、重新生成、候选切换或旧流程关联的来源Run ID，可空。';
COMMENT ON COLUMN fin_ex_turn_trace_t.source_trace_id IS '来源问答Trace ID，可空，不读取旧日志Trace。';
COMMENT ON COLUMN fin_ex_turn_trace_t.current_run_id IS '当前Run ID；ordinal为0时仅为启动预分配值，成功准入后按阶段递增更新。';
COMMENT ON COLUMN fin_ex_turn_trace_t.origin_type IS 'Trace来源：NEXT、EDIT_USER、REGENERATE_ASSISTANT、CANDIDATE_SWITCH、LEGACY_CONTINUATION、LEGACY_STOP。';
COMMENT ON COLUMN fin_ex_turn_trace_t.current_run_ordinal IS '问答内Run阶段序号：未准入0、首Run1、成功续跑递增。';
COMMENT ON COLUMN fin_ex_turn_trace_t.state_version IS '阶段状态版本：启动前0、运行1、等待2、最终结束3，防止迟到快照回退状态。';
COMMENT ON COLUMN fin_ex_turn_trace_t.status IS '问答状态：STARTED、RUNNING、WAITING_USER、ASYNC_WAITING、COMPLETED、FAILED、CANCELLED。';
COMMENT ON COLUMN fin_ex_turn_trace_t.is_refusal IS '是否曾记录到明确Agent拒答，累计逻辑或；false不保证没有丢失的拒答观测。';
COMMENT ON COLUMN fin_ex_turn_trace_t.started_at IS '业务开始采样UTC时间，不使用数据库插入时间。';
COMMENT ON COLUMN fin_ex_turn_trace_t.first_business_frame_at IS '首次有效业务帧UTC采样时间，无可靠样本时为空。';
COMMENT ON COLUMN fin_ex_turn_trace_t.first_business_frame_latency_ms IS '从本记录开始到首个有效业务帧的毫秒数；Trace跨Run不重置。';
COMMENT ON COLUMN fin_ex_turn_trace_t.finished_at IS '最终结束UTC采样时间；Trace人工及异步等待期间为空。';
COMMENT ON COLUMN fin_ex_turn_trace_t.duration_ms IS '完整问答非负耗时毫秒，包含准备、重试、人工及异步等待，最终结束时赋值。';
COMMENT ON COLUMN fin_ex_turn_trace_t.error_code IS 'Trace最终失败已有可信错误码，未知为空；不保存技术错误文本。';
COMMENT ON COLUMN fin_ex_turn_trace_t.creation_date IS '快照首次创建UTC时间。';
COMMENT ON COLUMN fin_ex_turn_trace_t.last_update_date IS '快照最近业务采样UTC时间。';

COMMENT ON TABLE fin_ex_agent_observation_t IS '单次实际Agent调用尝试观测；不保存技术错误文本、请求或响应正文。';
COMMENT ON COLUMN fin_ex_agent_observation_t.observation_id IS '单次实际调用尝试主键，服务端生成obs_标识。';
COMMENT ON COLUMN fin_ex_agent_observation_t.trace_id IS '所属问答的turn_观测标识，不设强外键，不依赖异步写入先后顺序。';
COMMENT ON COLUMN fin_ex_agent_observation_t.tenant_id IS '服务端可信租户标识。';
COMMENT ON COLUMN fin_ex_agent_observation_t.user_id IS '服务端可信归属用户标识。';
COMMENT ON COLUMN fin_ex_agent_observation_t.session_id IS '本次调用所属的可信ChatService会话ID，不是下游会话ID。';
COMMENT ON COLUMN fin_ex_agent_observation_t.run_id IS '本次调用关联Run ID。';
COMMENT ON COLUMN fin_ex_agent_observation_t.user_message_id IS '本Run实际关联user消息ID，普通意图澄清可能不同于根消息。';
COMMENT ON COLUMN fin_ex_agent_observation_t.parent_observation_id IS '引发本逻辑调用的上游Observation ID，可空。';
COMMENT ON COLUMN fin_ex_agent_observation_t.retry_of_observation_id IS '同一逻辑调用前一次重试的Observation ID，首次为空。';
COMMENT ON COLUMN fin_ex_agent_observation_t.attempt_no IS '同一逻辑调用尝试序号，从1开始，实际重试递增。';
COMMENT ON COLUMN fin_ex_agent_observation_t.agent_type IS '调用对象：INTENT、DOMAIN_AGENT、RELAY。';
COMMENT ON COLUMN fin_ex_agent_observation_t.agent_mode IS 'Relay模式：DELEGATE或DOMAIN_EXPERT，其他为空。';
COMMENT ON COLUMN fin_ex_agent_observation_t.operation IS '调用操作：RECOGNIZE、QUERY、INTERACTION_RESPONSE、STOP、ASYNC_CALLBACK。';
COMMENT ON COLUMN fin_ex_agent_observation_t.skill_id IS 'DomainAgent技能ID或Relay专家最终roleName；Intent及Delegate为空。';
COMMENT ON COLUMN fin_ex_agent_observation_t.runtime_session_id IS '真实下游会话ID，尚未返回时为空。';
COMMENT ON COLUMN fin_ex_agent_observation_t.status IS '调用采样状态：STARTED、FINISHED，结束快照可补建缺失的开始记录。';
COMMENT ON COLUMN fin_ex_agent_observation_t.outcome IS '结果：COMPLETED、REJECTED、WAITING_USER、ASYNC_ACCEPTED、STREAM_ENDED、ERROR、TIMEOUT、CANCELLED、STOP_ACCEPTED、CALLBACK_APPLIED、CALLBACK_IGNORED。';
COMMENT ON COLUMN fin_ex_agent_observation_t.started_at IS '业务开始采样UTC时间，不使用数据库插入时间。';
COMMENT ON COLUMN fin_ex_agent_observation_t.first_business_frame_at IS '首次有效业务帧UTC采样时间，无可靠样本时为空。';
COMMENT ON COLUMN fin_ex_agent_observation_t.first_business_frame_latency_ms IS '本次调用开始到本调用首次有效业务帧的非负毫秒数；每次尝试独立计算。';
COMMENT ON COLUMN fin_ex_agent_observation_t.finished_at IS '本次调用结束UTC采样时间，包括已明确发问、拒答或异步受理的截流结束。';
COMMENT ON COLUMN fin_ex_agent_observation_t.duration_ms IS '单次实际尝试的非负毫秒耗时，包含连接获取和握手，不含前置准备及后续重试退避。';
COMMENT ON COLUMN fin_ex_agent_observation_t.reject_code IS '明确拒答控制帧中的拒答代码，可空。';
COMMENT ON COLUMN fin_ex_agent_observation_t.reject_reason_code IS '明确拒答控制帧中的原因代码，可空。';
COMMENT ON COLUMN fin_ex_agent_observation_t.reject_message IS '脱敏拒答摘要，最多1024个Unicode码点；no-store不保存文本。';
COMMENT ON COLUMN fin_ex_agent_observation_t.reject_recoverable IS '下游明确声明的拒答是否可恢复，未声明为空。';
COMMENT ON COLUMN fin_ex_agent_observation_t.creation_date IS '快照首次创建UTC时间。';
COMMENT ON COLUMN fin_ex_agent_observation_t.last_update_date IS '快照最近业务采样UTC时间。';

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
COMMENT ON COLUMN fin_ex_wb_task_t.schema_version IS '建单时固定的已发布语义字典版本';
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
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.creation_date IS '该卡实例首次写入时刻';
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.last_update_date IS '最近卡面修订或办理回执的写入时刻';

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
