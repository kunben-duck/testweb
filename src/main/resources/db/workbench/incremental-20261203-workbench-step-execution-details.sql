-- 已部署工作台的升级脚本：DBA 在维护窗口、正确的业务 schema 下执行，先加列再部署新版 Mapper。
-- 新建环境使用最新建表脚本，无需重复执行。无默认值、无回填或新索引。
BEGIN;

ALTER TABLE fin_ex_wb_task_step_t ADD COLUMN execution_details_json TEXT;
COMMENT ON COLUMN fin_ex_wb_task_step_t.execution_details_json IS '步骤首次完成时上报的有序业务动作；未提供时为空';

COMMIT;
