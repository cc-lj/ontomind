-- V35: 业务需求版本快照表，支持需求描述的多版本管理
CREATE TABLE IF NOT EXISTS tm_sop_requirement_version (
    id                  VARCHAR(36)  PRIMARY KEY,
    sop_id              VARCHAR(36)  NOT NULL,
    version_number      INT          NOT NULL,
    requirement         TEXT         NOT NULL,
    change_description  TEXT,
    changed_by          VARCHAR(100),
    created_at          TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_req_version_sop FOREIGN KEY (sop_id) REFERENCES tm_sop(id)
);
CREATE INDEX IF NOT EXISTS idx_req_version_sop_id ON tm_sop_requirement_version(sop_id);
