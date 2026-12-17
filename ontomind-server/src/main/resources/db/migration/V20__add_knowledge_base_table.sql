-- 知识库管理表：管理外部知识库（向量库/图数据库）的连接配置
CREATE TABLE IF NOT EXISTS tm_knowledge_base (
    id                VARCHAR(36)   PRIMARY KEY,
    tenant_id         VARCHAR(36)   NOT NULL DEFAULT 'default',
    name              VARCHAR(100)  NOT NULL,
    description       VARCHAR(255),
    category          VARCHAR(10)   NOT NULL,
    backend           VARCHAR(20)   NOT NULL,
    config_json       TEXT          NOT NULL,
    status            VARCHAR(20)   DEFAULT 'disconnected',
    last_connected_at TIMESTAMP,
    created_at        TIMESTAMP     NOT NULL,
    updated_at        TIMESTAMP     NOT NULL
);

CREATE INDEX idx_tm_knowledge_base_tenant_id ON tm_knowledge_base(tenant_id);
