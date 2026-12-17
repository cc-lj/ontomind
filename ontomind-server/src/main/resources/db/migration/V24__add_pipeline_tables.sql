-- V24: 实例化流水线相关表

-- 数据属性映射表
CREATE TABLE IF NOT EXISTS tm_pipeline_data_prop_mapping (
    id SERIAL PRIMARY KEY,
    task_id VARCHAR(36) NOT NULL,
    class_name VARCHAR(255) NOT NULL,
    property_iri TEXT NOT NULL,
    property_label VARCHAR(255),
    column_name VARCHAR(255),
    column_type VARCHAR(100),
    column_comment TEXT,
    data_type VARCHAR(100),
    transform_rule TEXT,
    confidence INT DEFAULT 0,
    reason TEXT
);

CREATE INDEX IF NOT EXISTS idx_pp_dpm_task ON tm_pipeline_data_prop_mapping(task_id);

-- 对象属性映射表
CREATE TABLE IF NOT EXISTS tm_pipeline_obj_prop_mapping (
    id SERIAL PRIMARY KEY,
    task_id VARCHAR(36) NOT NULL,
    class_name VARCHAR(255) NOT NULL,
    property_iri TEXT NOT NULL,
    property_label VARCHAR(255),
    target_class_iri TEXT,
    target_class_label VARCHAR(255),
    matched_column VARCHAR(255),
    confidence INT DEFAULT 0,
    reason TEXT
);

CREATE INDEX IF NOT EXISTS idx_pp_opm_task ON tm_pipeline_obj_prop_mapping(task_id);

-- 异步任务记录表
CREATE TABLE IF NOT EXISTS tm_pipeline_async_job (
    job_id VARCHAR(36) PRIMARY KEY,
    type VARCHAR(50) NOT NULL,
    task_id VARCHAR(36) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'pending',
    progress INT DEFAULT 0,
    result JSONB,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    finished_at TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_pp_aj_task ON tm_pipeline_async_job(task_id);
CREATE INDEX IF NOT EXISTS idx_pp_aj_status ON tm_pipeline_async_job(status);

-- 用户提示词模板表
CREATE TABLE IF NOT EXISTS tm_pipeline_prompt_template (
    id SERIAL PRIMARY KEY,
    user_id VARCHAR(36) NOT NULL,
    name VARCHAR(100) NOT NULL,
    content TEXT NOT NULL,
    is_default BOOLEAN DEFAULT FALSE,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_pp_pt_user ON tm_pipeline_prompt_template(user_id);
