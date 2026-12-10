-- DBA 手动执行：先备份，暂停所有实例观测并排空写入，在目标业务 schema 的维护窗口执行。
-- 仅适用于已核实的旧单列主键 fin_ex_agent_observation_t_pkey (observation_id)。
-- 先检查依赖和其他唯一索引；非标准结构须单独评审，不要使用 CASCADE。
-- 锁不可用或任一步失败时停止并 ROLLBACK；有跨 Trace 重号后不可直接恢复旧主键。
START TRANSACTION;
LOCK TABLE fin_ex_agent_observation_t IN ACCESS EXCLUSIVE MODE NOWAIT;
ALTER TABLE fin_ex_agent_observation_t DROP CONSTRAINT fin_ex_agent_observation_t_pkey RESTRICT;
ALTER TABLE fin_ex_agent_observation_t ADD CONSTRAINT pk_fin_ex_obs_trace_span PRIMARY KEY (trace_id, observation_id);
COMMENT ON COLUMN fin_ex_agent_observation_t.observation_id IS '调用尝试标识，与trace_id组成联合主键，不能单独用于全表定位。';
COMMENT ON COLUMN fin_ex_agent_observation_t.trace_id IS '所属问答标识，与observation_id共同定位一次调用；不设强外键。';
COMMIT;
