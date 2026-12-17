-- =============================================
-- Schema for imported file data (Excel, CSV)
-- =============================================
CREATE SCHEMA IF NOT EXISTS imported;
COMMENT ON SCHEMA imported IS 'Schema for file-imported data tables (Excel, CSV, etc.)';

-- =============================================
-- Data Import Job tracking table
-- =============================================
CREATE TABLE IF NOT EXISTS tm_data_import_job (
    id                  VARCHAR(36)   PRIMARY KEY,
    tenant_id           VARCHAR(36)   NOT NULL DEFAULT 'default',
    file_upload_id      VARCHAR(36)   NOT NULL,
    datasource_id       VARCHAR(36)   NOT NULL,
    virtual_table_id    VARCHAR(36),
    physical_table_name VARCHAR(200)  NOT NULL,
    sheet_name          VARCHAR(200),
    total_rows          INTEGER       NOT NULL DEFAULT 0,
    imported_rows       INTEGER       NOT NULL DEFAULT 0,
    batch_size          INTEGER       NOT NULL DEFAULT 1000,
    progress_percent    DOUBLE PRECISION NOT NULL DEFAULT 0.0,
    status              VARCHAR(20)   NOT NULL DEFAULT 'PENDING',
    error_message       TEXT,
    schema_json         TEXT,
    config_json         TEXT,
    started_at          TIMESTAMP,
    completed_at        TIMESTAMP,
    created_at          TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at          TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_import_job_tenant_id ON tm_data_import_job(tenant_id);
CREATE INDEX IF NOT EXISTS idx_import_job_file_upload_id ON tm_data_import_job(file_upload_id);
CREATE INDEX IF NOT EXISTS idx_import_job_datasource_id ON tm_data_import_job(datasource_id);
CREATE INDEX IF NOT EXISTS idx_import_job_status ON tm_data_import_job(status);

COMMENT ON TABLE tm_data_import_job IS '数据导入任务表（Excel/CSV → 物理表）';
COMMENT ON COLUMN tm_data_import_job.status IS 'PENDING/PROCESSING/COMPLETED/FAILED/CANCELLED';
COMMENT ON COLUMN tm_data_import_job.physical_table_name IS '在 imported schema 中的物理表名';
COMMENT ON COLUMN tm_data_import_job.sheet_name IS 'Excel 工作表名称';
COMMENT ON COLUMN tm_data_import_job.schema_json IS '导入时的表结构快照（JSON）';
COMMENT ON COLUMN tm_data_import_job.config_json IS '导入配置（类型映射覆盖、空值处理等）';
