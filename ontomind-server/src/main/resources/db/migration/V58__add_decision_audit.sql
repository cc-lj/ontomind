-- V58: 决策审计 + PROV-O 溯源
-- 「决策」作为一等节点：元数据存 PostgreSQL（快查/审计），PROV-O 三元组存 TDB2 命名图（图原生溯源）
-- 决策作用域 = 实例化后的本体实例库（instance_id），不涉及开发态本体模型

CREATE TABLE tm_decision (
    id                 VARCHAR(36)  PRIMARY KEY,
    tenant_id          VARCHAR(36),
    instance_id        VARCHAR(36)  NOT NULL,
    instance_graph_uri VARCHAR(500),
    type               VARCHAR(20)  NOT NULL,
    scenario           TEXT,
    reasoning          TEXT,
    outcome            TEXT,
    confidence         NUMERIC(5,4),
    actor_type         VARCHAR(20),
    actor_id           VARCHAR(100),
    duration_ms        BIGINT,
    decision_graph_uri VARCHAR(500),
    created_at         TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_decision_instance ON tm_decision(instance_id);
CREATE INDEX idx_decision_type ON tm_decision(type);
CREATE INDEX idx_decision_created_at ON tm_decision(created_at);

CREATE TABLE tm_decision_entity (
    id              VARCHAR(36)  PRIMARY KEY,
    decision_id     VARCHAR(36)  NOT NULL,
    prov_entity_uri VARCHAR(500),
    entity_type     VARCHAR(30),
    label           VARCHAR(500),
    iri             VARCHAR(500),
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_decision_entity_decision ON tm_decision_entity(decision_id);

CREATE TABLE tm_decision_link (
    id                 VARCHAR(36)  PRIMARY KEY,
    source_decision_id VARCHAR(36)  NOT NULL,
    target_decision_id VARCHAR(36)  NOT NULL,
    link_type          VARCHAR(30)  NOT NULL,
    note               VARCHAR(500),
    created_at         TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_decision_link_source ON tm_decision_link(source_decision_id);
CREATE INDEX idx_decision_link_target ON tm_decision_link(target_decision_id);

COMMENT ON TABLE tm_decision IS '决策审计：决策作为一等节点，作用域为实例化后的本体实例库';
COMMENT ON COLUMN tm_decision.type IS '决策类型：QUERY(问答)/UPDATE(知识更新)/INFER(SWRL推断)/ACTION(SOP执行)';
COMMENT ON COLUMN tm_decision.scenario IS '决策场景(JSON)';
COMMENT ON COLUMN tm_decision.reasoning IS '决策推理依据(JSON)';
COMMENT ON COLUMN tm_decision.outcome IS '决策结果(JSON)';
COMMENT ON COLUMN tm_decision.confidence IS '置信度 0~1';
COMMENT ON COLUMN tm_decision.decision_graph_uri IS 'PROV-O 溯源命名图 URI';
