-- DBA 在业务 schema 下先执行。历史行 NULL 可见，不回填；所有实例升级后才开放主动入口。
BEGIN;
ALTER TABLE fin_ex_chat_session_t ADD COLUMN visible_flag NVARCHAR2(1);
ALTER TABLE fin_ex_chat_session_t ALTER COLUMN visible_flag SET DEFAULT '1';
COMMENT ON COLUMN fin_ex_chat_session_t.visible_flag IS '0 主动首问未公开；1 或历史 NULL 用户可见。';
COMMIT;
