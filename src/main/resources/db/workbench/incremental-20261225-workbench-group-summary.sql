BEGIN;

ALTER TABLE fin_ex_wb_task_group_t ADD COLUMN IF NOT EXISTS summary TEXT;
COMMENT ON COLUMN fin_ex_wb_task_group_t.summary IS '主责 Agent 上报的分组整体摘要，独立于组内步骤摘要和进度';

COMMIT;
