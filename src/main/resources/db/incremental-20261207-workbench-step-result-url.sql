-- 工作台现有部署在应用升级前执行，可重复运行。历史步骤无结果链接时保持 NULL。
BEGIN;

ALTER TABLE fin_ex_wb_task_step_t ADD COLUMN IF NOT EXISTS result_url TEXT;
COMMENT ON COLUMN fin_ex_wb_task_step_t.result_url IS '步骤首次完成时上报的可选结果链接';

COMMIT;
