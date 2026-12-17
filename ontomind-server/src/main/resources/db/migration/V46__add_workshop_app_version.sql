-- V46__add_workshop_app_version.sql
-- Workshop 应用版本历史管理

CREATE TABLE tm_workshop_app_version (
    id                VARCHAR(36)   NOT NULL PRIMARY KEY,
    app_id            VARCHAR(36)   NOT NULL,
    version_number    INT           NOT NULL,
    config_snapshot   TEXT          NULL,
    change_description VARCHAR(500) NULL,
    changed_by        VARCHAR(100)  NULL,
    created_at        TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT fk_wav_app_id FOREIGN KEY (app_id) REFERENCES tm_workshop_app(id) ON DELETE CASCADE
);

COMMENT ON TABLE tm_workshop_app_version IS 'Workshop应用版本快照';
COMMENT ON COLUMN tm_workshop_app_version.app_id IS '关联的Workshop应用ID';
COMMENT ON COLUMN tm_workshop_app_version.version_number IS '版本序号（自增）';
COMMENT ON COLUMN tm_workshop_app_version.config_snapshot IS '应用配置JSON快照（完整pages/widgets/variables等）';
COMMENT ON COLUMN tm_workshop_app_version.change_description IS '变更说明';
COMMENT ON COLUMN tm_workshop_app_version.changed_by IS '修改人';

CREATE INDEX idx_wav_app_id ON tm_workshop_app_version (app_id);
