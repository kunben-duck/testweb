BEGIN;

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

COMMIT;
