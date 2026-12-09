-- 在新版工作台 Mapper 上线前执行；旧卡不回填，不改变既有结果摘要。
BEGIN;

ALTER TABLE fin_ex_wb_task_human_card_t ADD COLUMN IF NOT EXISTS result_data_json TEXT;
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.result_data_json IS '业务方随办理回执提供的可选结构化结果，仅向卡片受众展示';

COMMIT;
