-- V47__add_workshop_published_url.sql
-- Workshop 发布链接历史管理

CREATE TABLE tm_workshop_published_url (
    id              VARCHAR(36)   NOT NULL PRIMARY KEY,
    app_id          VARCHAR(36)   NOT NULL,
    slug            VARCHAR(100)  NOT NULL,
    version_label   VARCHAR(50)   NULL,
    status          VARCHAR(20)   NOT NULL DEFAULT 'ACTIVE',
    created_at      TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT fk_wpu_app_id FOREIGN KEY (app_id) REFERENCES tm_workshop_app(id) ON DELETE CASCADE
);

COMMENT ON TABLE tm_workshop_published_url IS 'Workshop发布链接历史';
COMMENT ON COLUMN tm_workshop_published_url.app_id IS '关联的应用ID';
COMMENT ON COLUMN tm_workshop_published_url.slug IS '发布短链标识（UUID）';
COMMENT ON COLUMN tm_workshop_published_url.version_label IS '版本标签（如v1,v2）';
COMMENT ON COLUMN tm_workshop_published_url.status IS '状态：ACTIVE=在线, STOPPED=下线, DELETED=已删除';

CREATE INDEX idx_wpu_app_id ON tm_workshop_published_url (app_id);
CREATE INDEX idx_wpu_slug ON tm_workshop_published_url (slug);
CREATE INDEX idx_wpu_status ON tm_workshop_published_url (status);
