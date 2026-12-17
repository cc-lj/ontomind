-- V37: Skill 多文件管理表
-- 支持 Skill 业务技能下管理多个文件（.md / .py / .txt 等），每个文件独立版本管理

-- 1. Skill 文件表
CREATE TABLE IF NOT EXISTS tm_skill_file (
    id          VARCHAR(36)   PRIMARY KEY,
    skill_id    VARCHAR(36)   NOT NULL,
    file_name   VARCHAR(500)  NOT NULL,
    file_type   VARCHAR(50),
    content     TEXT,
    created_at  TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at  TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_skill_file_skill FOREIGN KEY (skill_id) REFERENCES tm_skill(id)
);
CREATE INDEX IF NOT EXISTS idx_skill_file_skill_id ON tm_skill_file(skill_id);

-- 2. Skill 文件版本快照表
CREATE TABLE IF NOT EXISTS tm_skill_file_version (
    id                VARCHAR(36)  PRIMARY KEY,
    skill_file_id     VARCHAR(36)  NOT NULL,
    version_number    INT          NOT NULL,
    content_snapshot  TEXT     NOT NULL,
    change_description TEXT,
    changed_by        VARCHAR(100),
    created_at        TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_skill_file_version_file FOREIGN KEY (skill_file_id) REFERENCES tm_skill_file(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_skill_file_version_file_id ON tm_skill_file_version(skill_file_id);
