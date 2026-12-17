-- V65: SHACL 形状约束校验
-- tm_shacl_shape    形状库（实例级 B 点按 graph_uri 命名图维度一套合同；模式级 A 点挂 ontology_id）
-- tm_shacl_violation 违规结果（档0：仅报告/标记，不自动改数据；供违规看板逐条查看）

CREATE TABLE tm_shacl_shape (
    id            VARCHAR(36)  PRIMARY KEY,
    graph_uri     VARCHAR(500),
    ontology_id   VARCHAR(100),
    name          VARCHAR(200),
    ttl_content   TEXT         NOT NULL,
    version       INTEGER      NOT NULL DEFAULT 1,
    created_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE UNIQUE INDEX idx_shacl_shape_graph    ON tm_shacl_shape(graph_uri);
CREATE INDEX idx_shacl_shape_ontology  ON tm_shacl_shape(ontology_id);

CREATE TABLE tm_shacl_violation (
    id            VARCHAR(36)  PRIMARY KEY,
    graph_uri     VARCHAR(500),
    ontology_id   VARCHAR(100),
    focus_node    TEXT,
    result_path   TEXT,
    message       TEXT,
    severity      VARCHAR(16),
    source_shape  TEXT,
    value         TEXT,
    checked_at    TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_shacl_violation_graph ON tm_shacl_violation(graph_uri);
CREATE INDEX idx_shacl_violation_ont   ON tm_shacl_violation(ontology_id);
