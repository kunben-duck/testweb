-- 新建用户最近使用技能表。若已有旧版 (user_id, skill_id) 唯一约束，须先确认存量归属并单独升级。
CREATE TABLE IF NOT EXISTS fin_ex_user_skill_usage_t (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    user_id VARCHAR(64) NOT NULL,
    target_type VARCHAR(32) NOT NULL,
    skill_id VARCHAR(128) NOT NULL,
    skill_name VARCHAR(256),
    created_by INT8 DEFAULT NULL,
    creation_date TIMESTAMP DEFAULT pg_systimestamp() NOT NULL,
    last_updated_by INT8 DEFAULT NULL,
    last_update_date TIMESTAMP DEFAULT pg_systimestamp(),
    delete_flag NVARCHAR2(1) DEFAULT '0' NOT NULL,
    CONSTRAINT uk_fin_ex_user_skill_usage UNIQUE (tenant_id, user_id, target_type, skill_id)
);

CREATE INDEX IF NOT EXISTS idx_fin_ex_user_skill_usage_recent
    ON fin_ex_user_skill_usage_t (tenant_id, user_id, last_update_date DESC);

COMMENT ON TABLE fin_ex_user_skill_usage_t IS '用户最近使用技能摘要，按租户、用户、目标类型和技能唯一，跨应用共用。';
COMMENT ON COLUMN fin_ex_user_skill_usage_t.id IS '业务生成的记录主键，重复使用保持不变。';
COMMENT ON COLUMN fin_ex_user_skill_usage_t.tenant_id IS '可信身份上下文中的租户标识。';
COMMENT ON COLUMN fin_ex_user_skill_usage_t.user_id IS '系统归属用户标识，取 UserContext.ownerUserId()。';
COMMENT ON COLUMN fin_ex_user_skill_usage_t.target_type IS '调用目标类型：DOMAIN_AGENT 领域技能，DOMAIN_EXPERT Relay 专家。';
COMMENT ON COLUMN fin_ex_user_skill_usage_t.skill_id IS '实际调用的领域技能 skillId 或 Relay 专家 roleName。';
COMMENT ON COLUMN fin_ex_user_skill_usage_t.skill_name IS '预留的技能名称，ChatService 不写入或覆盖。';
COMMENT ON COLUMN fin_ex_user_skill_usage_t.created_by IS '首次写入的 globalUserId，缺失时为空。';
COMMENT ON COLUMN fin_ex_user_skill_usage_t.creation_date IS '首次写入的调用时间（UTC），重复使用不刷新。';
COMMENT ON COLUMN fin_ex_user_skill_usage_t.last_updated_by IS '最近更新人的 globalUserId，缺失时为空。';
COMMENT ON COLUMN fin_ex_user_skill_usage_t.last_update_date IS '有效行记录最近调用时间，删除行记录删除时间（UTC），用于排序和防止迟到写入。';
COMMENT ON COLUMN fin_ex_user_skill_usage_t.delete_flag IS '逻辑删除标记，0 有效，1 已删除；删除后再次使用可恢复。';
