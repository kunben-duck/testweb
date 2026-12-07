-- 工作台应用升级前执行。保留已有任务的字典版本及扩展值外键。
BEGIN;

ALTER TABLE fin_ex_wb_task_t ALTER COLUMN schema_version DROP NOT NULL;
COMMENT ON COLUMN fin_ex_wb_task_t.schema_version IS '建单时或首次写入扩展字段时固定的已发布字典版本，尚未绑定时为空';

COMMIT;
