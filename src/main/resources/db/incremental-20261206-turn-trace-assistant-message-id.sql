-- 由 DBA 在正确业务 schema 的维护窗口执行，然后再部署新版 Mapper。
-- 仅用于尚无本列的已部署观测表；不回填历史，不添加默认值、索引或外键。
BEGIN;

ALTER TABLE fin_ex_turn_trace_t ADD COLUMN assistant_message_id NVARCHAR2(64);

COMMENT ON COLUMN fin_ex_turn_trace_t.assistant_message_id IS '成功完成时实际保存的最终assistant消息ID，含占位消息；等待、取消、失败或未保存回答时为空。';

COMMIT;
