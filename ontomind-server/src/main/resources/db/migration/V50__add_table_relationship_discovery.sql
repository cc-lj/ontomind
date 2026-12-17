-- V50: 多表关系发现模块
-- 4 new tables: business_domain, domain_version, domain_table, table_relationship

CREATE TABLE IF NOT EXISTS tm_business_domain (
    id                 VARCHAR(36)   NOT NULL PRIMARY KEY,
    tenant_id          VARCHAR(100)  NOT NULL DEFAULT 'default',
    name               VARCHAR(255)  NOT NULL,
    description        TEXT          NULL,
    current_version_id VARCHAR(36)   NULL,
    created_at         TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at         TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_business_domain_tenant ON tm_business_domain (tenant_id);

CREATE TABLE IF NOT EXISTS tm_domain_version (
    id                  VARCHAR(36)   NOT NULL PRIMARY KEY,
    domain_id            VARCHAR(36)   NOT NULL,
    version_label        VARCHAR(100)  NOT NULL,
    version_number       INTEGER       NOT NULL,
    trigger_type         VARCHAR(30)   NOT NULL,
    change_summary       TEXT          NULL,
    yaml_full_snapshot   TEXT          NULL,
    relationships_count  INTEGER       NOT NULL DEFAULT 0,
    created_at           TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_by           VARCHAR(100)  NULL,
    CONSTRAINT fk_domain_version_domain FOREIGN KEY (domain_id) REFERENCES tm_business_domain(id)
);
CREATE INDEX IF NOT EXISTS idx_domain_version_domain ON tm_domain_version (domain_id, version_number DESC);

CREATE TABLE IF NOT EXISTS tm_domain_table (
    id             VARCHAR(36)  NOT NULL PRIMARY KEY,
    domain_id       VARCHAR(36)  NOT NULL,
    datasource_id   VARCHAR(36)  NOT NULL,
    schema_name     VARCHAR(200) NULL,
    table_name      VARCHAR(200) NOT NULL,
    CONSTRAINT fk_domain_table_domain FOREIGN KEY (domain_id) REFERENCES tm_business_domain(id),
    CONSTRAINT fk_domain_table_datasource FOREIGN KEY (datasource_id) REFERENCES tm_datasource(id),
    UNIQUE (domain_id, datasource_id, schema_name, table_name)
);
CREATE INDEX IF NOT EXISTS idx_domain_table_domain ON tm_domain_table (domain_id);

CREATE TABLE IF NOT EXISTS tm_table_relationship (
    id                VARCHAR(36)   NOT NULL PRIMARY KEY,
    domain_id          VARCHAR(36)   NOT NULL,
    version_id         VARCHAR(36)   NULL,
    source_table_id    VARCHAR(36)   NOT NULL,
    target_table_id    VARCHAR(36)   NOT NULL,
    source_columns     TEXT          NOT NULL,
    target_columns     TEXT          NOT NULL,
    relationship_type  VARCHAR(20)   NOT NULL DEFAULT 'ONE_TO_MANY',
    join_type          VARCHAR(20)   NOT NULL DEFAULT 'INNER_JOIN',
    join_condition     TEXT          NULL,
    description        TEXT          NULL,
    confidence         DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    discovery_method   VARCHAR(20)   NOT NULL DEFAULT 'MANUAL',
    semantic_label     VARCHAR(255)  NULL,
    metadata_json      TEXT          NULL,
    created_at         TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at         TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_table_relationship_domain FOREIGN KEY (domain_id) REFERENCES tm_business_domain(id),
    CONSTRAINT fk_table_relationship_version FOREIGN KEY (version_id) REFERENCES tm_domain_version(id),
    CONSTRAINT fk_table_relationship_source FOREIGN KEY (source_table_id) REFERENCES tm_domain_table(id),
    CONSTRAINT fk_table_relationship_target FOREIGN KEY (target_table_id) REFERENCES tm_domain_table(id)
);
CREATE INDEX IF NOT EXISTS idx_table_relationship_domain ON tm_table_relationship (domain_id);
CREATE INDEX IF NOT EXISTS idx_table_relationship_version ON tm_table_relationship (version_id);
CREATE INDEX IF NOT EXISTS idx_table_relationship_source ON tm_table_relationship (source_table_id);
CREATE INDEX IF NOT EXISTS idx_table_relationship_target ON tm_table_relationship (target_table_id);
