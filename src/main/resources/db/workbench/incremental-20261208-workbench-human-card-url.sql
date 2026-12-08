-- 工作台现有部署在应用升级前执行。已有人工卡使用默认渲染。
BEGIN;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_attribute
                   WHERE attrelid = 'fin_ex_wb_task_human_card_t'::regclass
                     AND attname = 'card_url' AND NOT attisdropped) THEN
        ALTER TABLE fin_ex_wb_task_human_card_t ADD COLUMN card_url TEXT;
    END IF;
END;
$$;
COMMENT ON COLUMN fin_ex_wb_task_human_card_t.card_url IS '最近完整卡面的可选 HTTPS 渲染地址';

COMMIT;
