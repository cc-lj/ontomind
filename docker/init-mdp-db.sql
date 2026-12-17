-- =============================================================
-- OntoMind MDP 模块 - 数据库表初始化
-- 使用现有 ontomind 库，表前缀 mdp_ 区分
-- 执行: docker exec -i ontomind-postgres psql -U ontomind -d ontomind < init-mdp-db.sql
-- =============================================================

-- Notebook 元数据
CREATE TABLE IF NOT EXISTS mdp_notebook (
    id              VARCHAR(64) PRIMARY KEY,
    tenant_id       VARCHAR(64) NOT NULL,
    name            VARCHAR(300) NOT NULL,
    description     TEXT,
    jupyter_path    VARCHAR(500),
    default_datasource_id VARCHAR(64),
    polaris_catalog_ref VARCHAR(200),
    status          VARCHAR(20) DEFAULT 'draft',
    created_by      VARCHAR(100),
    created_at      TIMESTAMP DEFAULT NOW(),
    updated_at      TIMESTAMP DEFAULT NOW()
);

-- 资产同步记录（Polaris 同步去重）
CREATE TABLE IF NOT EXISTS mdp_polaris_sync_log (
    id              SERIAL PRIMARY KEY,
    source_type     VARCHAR(30) NOT NULL,
    source_id       VARCHAR(255) NOT NULL,
    polaris_ref     VARCHAR(500) NOT NULL,
    last_synced_at  TIMESTAMP DEFAULT NOW(),
    UNIQUE(source_type, source_id)
);

-- Notebook 模型配置
CREATE TABLE IF NOT EXISTS mdp_notebook_model_config (
    notebook_id     VARCHAR(64) PRIMARY KEY,
    provider_id     VARCHAR(64) NOT NULL,
    model_id        VARCHAR(200) NOT NULL,
    updated_at      TIMESTAMP DEFAULT NOW()
);

-- Ray 计算任务
CREATE TABLE IF NOT EXISTS mdp_ray_job (
    id              VARCHAR(64) PRIMARY KEY,
    tenant_id       VARCHAR(64) NOT NULL,
    name            VARCHAR(300) NOT NULL,
    job_type        VARCHAR(30) NOT NULL DEFAULT 'NOTEBOOK_SCHEDULE',
    notebook_id     VARCHAR(64),
    parameters_json TEXT,
    config_json     TEXT,
    status          VARCHAR(20) DEFAULT 'pending',
    progress        INTEGER DEFAULT 0,
    result_json     TEXT,
    error_message   TEXT,
    ray_job_id      VARCHAR(200),
    schedule_cron   VARCHAR(100),
    schedule_enabled BOOLEAN DEFAULT FALSE,
    started_at      TIMESTAMP,
    completed_at    TIMESTAMP,
    created_by      VARCHAR(100),
    created_at      TIMESTAMP DEFAULT NOW(),
    updated_at      TIMESTAMP DEFAULT NOW()
);

-- 审计日志 (Phase 3)
CREATE TABLE IF NOT EXISTS mdp_audit_log (
    id              SERIAL PRIMARY KEY,
    tenant_id       VARCHAR(64) NOT NULL,
    user_id         VARCHAR(100) NOT NULL,
    action          VARCHAR(50) NOT NULL,
    resource        VARCHAR(500) NOT NULL,
    mcp_tool        VARCHAR(100),
    source          VARCHAR(50) NOT NULL,
    client_ip       VARCHAR(50),
    created_at      TIMESTAMP DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_mdp_audit_user ON mdp_audit_log(user_id);
CREATE INDEX IF NOT EXISTS idx_mdp_audit_created ON mdp_audit_log(created_at);
CREATE INDEX IF NOT EXISTS idx_mdp_ray_job_status ON mdp_ray_job(status);
CREATE INDEX IF NOT EXISTS idx_mdp_notebook_tenant ON mdp_notebook(tenant_id);
