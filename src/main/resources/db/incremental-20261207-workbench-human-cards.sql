-- Existing workbench upgrade. Re-run after the final old writer has drained during rolling deployment.
BEGIN;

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

COMMIT;

BEGIN;

-- Use the durable CARD Parts, including REMOVE tombstones. Expiring output-frame payloads
-- and current UI visibility are deliberately not inputs. Never manufacture a business receipt.
CREATE TEMPORARY TABLE wb_hcard_backfill ON COMMIT DROP AS
WITH cards AS (
    SELECT p.task_id, o.step_id, o.agent_id, o.assignment_version, p.creation_date, p.last_update_date,
           CAST(p.payload_json AS jsonb) AS payload
    FROM fin_ex_wb_task_op_part_t p JOIN fin_ex_wb_task_operation_t o
      ON o.task_id=p.task_id AND o.operation_id=p.operation_id
    WHERE o.scope='STEP' AND p.part_type='CARD' AND p.source_type='workbench.step_card'
), revisions AS (
    SELECT task_id,step_id,agent_id,assignment_version,creation_date,last_update_date,payload,
           payload->>'waitEventId' AS wait_event_id, payload->>'cardId' AS card_id,
           CAST(payload->>'outputSeq' AS BIGINT) AS seq, CAST(payload->>'_taskVersion' AS BIGINT) AS task_version
    FROM cards
    WHERE payload->>'purpose'='HUMAN' AND payload->>'action' IN ('UPSERT','REMOVE')
      AND payload->>'waitEventId' IS NOT NULL AND payload->>'cardId' IS NOT NULL
      AND payload->>'outputSeq' IS NOT NULL AND payload->>'_taskVersion' IS NOT NULL
), ordered AS (
    SELECT r.*, ROW_NUMBER() OVER (PARTITION BY task_id,step_id,wait_event_id,card_id ORDER BY seq DESC) AS newest,
           MIN(seq) OVER (PARTITION BY task_id,step_id,wait_event_id,card_id) AS first_seq,
           FIRST_VALUE(task_version) OVER (PARTITION BY task_id,step_id,wait_event_id,card_id ORDER BY seq) AS first_task_version,
           FIRST_VALUE(creation_date) OVER (PARTITION BY task_id,step_id,wait_event_id,card_id ORDER BY seq) AS created_at
    FROM revisions r
), descriptions AS (
    SELECT r.*, ROW_NUMBER() OVER (PARTITION BY task_id,step_id,wait_event_id,card_id ORDER BY seq DESC) AS newest
    FROM revisions r WHERE payload->>'action'='UPSERT'
)
SELECT o.task_id,o.step_id,o.wait_event_id,o.card_id,o.first_seq AS first_output_seq,o.first_task_version,o.seq AS last_output_seq,
       o.assignment_version,o.agent_id,o.task_version,o.payload->>'action' AS action,
       CAST(d.payload->'visibleUserIds' AS TEXT) AS visible_users_json,
       d.payload->>'appId' AS app_id,d.payload->>'cardType' AS card_type,d.payload->>'title' AS title,
       CAST(d.payload->'data' AS TEXT) AS data_json, o.created_at AS creation_date, o.last_update_date
FROM ordered o JOIN descriptions d USING (task_id,step_id,wait_event_id,card_id)
WHERE o.newest=1 AND d.newest=1;

INSERT INTO fin_ex_wb_task_human_card_t
    (task_id,step_id,wait_event_id,card_id,first_output_seq,first_task_version,last_output_seq,assignment_version,agent_id,
     task_version,action,visible_users_json,app_id,card_type,title,data_json,creation_date,last_update_date)
SELECT task_id,step_id,wait_event_id,card_id,first_output_seq,first_task_version,last_output_seq,assignment_version,agent_id,
       task_version,action,visible_users_json,app_id,card_type,title,data_json,creation_date,last_update_date
FROM wb_hcard_backfill ORDER BY task_id,step_id,wait_event_id,card_id
ON DUPLICATE KEY UPDATE NOTHING;

-- A rolling upgrade can produce an older first revision or a newer card from an old writer.
-- Preserve concurrent writes, immutable receipt fields and the display snapshot of a handled card.
UPDATE fin_ex_wb_task_human_card_t t SET
    first_output_seq=s.first_output_seq,first_task_version=s.first_task_version,creation_date=s.creation_date
FROM wb_hcard_backfill s
WHERE t.task_id=s.task_id AND t.step_id=s.step_id AND t.wait_event_id=s.wait_event_id
  AND t.card_id=s.card_id AND s.first_output_seq<t.first_output_seq;

UPDATE fin_ex_wb_task_human_card_t t SET
    last_output_seq=s.last_output_seq,assignment_version=s.assignment_version,agent_id=s.agent_id,
    task_version=s.task_version,action=s.action,visible_users_json=s.visible_users_json,
    app_id=s.app_id,card_type=s.card_type,title=s.title,data_json=s.data_json,
    last_update_date=GREATEST(t.last_update_date,s.last_update_date)
FROM wb_hcard_backfill s
WHERE t.task_id=s.task_id AND t.step_id=s.step_id AND t.wait_event_id=s.wait_event_id
  AND t.card_id=s.card_id AND s.last_output_seq>t.last_output_seq AND t.receipt_id IS NULL;

UPDATE fin_ex_wb_task_human_card_t t SET
    last_output_seq=s.last_output_seq,assignment_version=s.assignment_version,agent_id=s.agent_id,
    task_version=s.task_version,action=s.action,last_update_date=GREATEST(t.last_update_date,s.last_update_date),
    visible_users_json=(SELECT COALESCE(CAST(json_agg(u.id ORDER BY u.id) AS TEXT),'[]')
        FROM (SELECT DISTINCT original.id
              FROM jsonb_array_elements_text(CAST(t.visible_users_json AS jsonb)) original(id)
              JOIN jsonb_array_elements_text(CAST(s.visible_users_json AS jsonb)) latest(id)
                ON original.id=latest.id) u)
FROM wb_hcard_backfill s
WHERE t.task_id=s.task_id AND t.step_id=s.step_id AND t.wait_event_id=s.wait_event_id
  AND t.card_id=s.card_id AND s.last_output_seq>t.last_output_seq AND t.receipt_id IS NOT NULL;

COMMIT;
