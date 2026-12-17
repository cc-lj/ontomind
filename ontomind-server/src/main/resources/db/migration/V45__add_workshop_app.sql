-- V45__add_workshop_app.sql
-- Workshop 应用构建模块：应用配置持久化

CREATE TABLE tm_workshop_app (
    id                VARCHAR(36)   NOT NULL PRIMARY KEY,
    name              VARCHAR(200)  NOT NULL,
    description       TEXT          NULL,
    icon              VARCHAR(50)   NULL,
    ontology_model_id VARCHAR(100)  NULL,
    config_json       TEXT          NULL,
    theme             VARCHAR(20)   NOT NULL DEFAULT 'light',
    status            VARCHAR(20)   NOT NULL DEFAULT 'draft',
    published_slug    VARCHAR(200)  NULL,
    created_by        VARCHAR(100)  NULL,
    created_at        TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE tm_workshop_app IS 'Workshop应用配置表';
COMMENT ON COLUMN tm_workshop_app.name IS '应用名称';
COMMENT ON COLUMN tm_workshop_app.description IS '描述';
COMMENT ON COLUMN tm_workshop_app.icon IS '图标标识（emoji或icon key）';
COMMENT ON COLUMN tm_workshop_app.ontology_model_id IS '关联本体实例ID（instanceId）';
COMMENT ON COLUMN tm_workshop_app.config_json IS '完整 WorkshopApp JSON（pages/widgets/variables/events/layers/overlays）';
COMMENT ON COLUMN tm_workshop_app.theme IS '主题：light | dark';
COMMENT ON COLUMN tm_workshop_app.status IS '状态：draft | published';
COMMENT ON COLUMN tm_workshop_app.published_slug IS '发布短链标识';
COMMENT ON COLUMN tm_workshop_app.created_by IS '创建人';

CREATE INDEX idx_workshop_app_status ON tm_workshop_app (status);
CREATE INDEX idx_workshop_app_ontology ON tm_workshop_app (ontology_model_id);
CREATE INDEX idx_workshop_app_slug ON tm_workshop_app (published_slug);
