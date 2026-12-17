-- V33: SOP 业务流程表 + 版本快照表 + Skill 扩展 + SkillVersion 表

-- 1. SOP 业务流程表
CREATE TABLE IF NOT EXISTS tm_sop (
    id                VARCHAR(36)  PRIMARY KEY,
    ontology_id       VARCHAR(36),
    name              VARCHAR(200) NOT NULL,
    description       TEXT,
    markdown_content  TEXT,
    status            VARCHAR(20)  NOT NULL DEFAULT 'DRAFT',
    created_at        TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_sop_ontology_id ON tm_sop(ontology_id);
CREATE INDEX IF NOT EXISTS idx_sop_status ON tm_sop(status);

-- 2. SOP 版本快照表
CREATE TABLE IF NOT EXISTS tm_sop_version (
    id                  VARCHAR(36)  PRIMARY KEY,
    sop_id              VARCHAR(36)  NOT NULL,
    version_number      INT          NOT NULL,
    markdown_snapshot   TEXT     NOT NULL,
    change_description  TEXT,
    changed_by          VARCHAR(100),
    created_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_sop_version_sop FOREIGN KEY (sop_id) REFERENCES tm_sop(id)
);
CREATE INDEX IF NOT EXISTS idx_sop_version_sop_id ON tm_sop_version(sop_id);

-- 3. Skill 表扩展：新增 markdown_content 和 updated_at
ALTER TABLE tm_skill ADD COLUMN IF NOT EXISTS markdown_content TEXT;
ALTER TABLE tm_skill ADD COLUMN IF NOT EXISTS updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP;

-- 4. Skill 版本快照表
CREATE TABLE IF NOT EXISTS tm_skill_version (
    id                  VARCHAR(36)  PRIMARY KEY,
    skill_id            VARCHAR(36)  NOT NULL,
    version_number      INT          NOT NULL,
    markdown_snapshot   TEXT     NOT NULL,
    change_description  TEXT,
    changed_by          VARCHAR(100),
    created_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_skill_version_skill FOREIGN KEY (skill_id) REFERENCES tm_skill(id)
);
CREATE INDEX IF NOT EXISTS idx_skill_version_skill_id ON tm_skill_version(skill_id);
