-- V125: 手工主键覆盖层（PK Override）。
-- 背景：表主键（含复合键）原本只能从源库 JDBC 元数据自动识别，无手工修正入口。
-- 本表存用户对某张表手工指定的主键列（多列即复合键），读取时优先于自动识别；
-- 参考 Palantir Ontology 的「用户配置主键」语义：手工覆盖 > 自动识别，可清除恢复自动。
-- schema_name 无 schema 的数据源（如 MySQL 以 catalog 区分库）归一为空串，保证唯一键覆盖。
CREATE TABLE IF NOT EXISTS tm_pk_override (
    id            VARCHAR(36)  PRIMARY KEY,
    tenant_id     VARCHAR(64)  NOT NULL DEFAULT 'default',
    datasource_id VARCHAR(36)  NOT NULL,
    schema_name   VARCHAR(255) NOT NULL DEFAULT '',
    table_name    VARCHAR(255) NOT NULL,
    pk_columns    TEXT         NOT NULL,   -- JSON 数组，如 ["meter_no","data_time"]
    created_at    TIMESTAMP    NOT NULL,
    updated_at    TIMESTAMP    NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_pk_override_ds_table
    ON tm_pk_override (datasource_id, schema_name, table_name);

CREATE INDEX IF NOT EXISTS idx_pk_override_datasource ON tm_pk_override (datasource_id);
