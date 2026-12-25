-- 已部署工作台先安装分组 summary 字段，再在同一业务 schema 下执行本脚本。无需回填旧消息。
BEGIN;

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

COMMENT ON TABLE fin_ex_wb_task_group_msg_t IS '工作台分组摘要与私聊回答关联及待投递水位';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.task_id IS '绑定任务';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.group_id IS '所属分组';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.session_id IS '投递目标私聊会话';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.message_id IS '首次投递生成的固定回答 ID，未投递时为空';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.view_hash IS '已通知的分组摘要视图指纹，不可见时为空';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.deliver_after IS '下次可投递时间，空表示已处理';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.creation_date IS '关联登记时间';
COMMENT ON COLUMN fin_ex_wb_task_group_msg_t.last_update_date IS '最近同步时间';

COMMIT;
