-- 文件夹表增加存储类型字段，区分本地/MinIO/S3
ALTER TABLE tm_folder ADD COLUMN IF NOT EXISTS storage_type VARCHAR(20) DEFAULT 'LOCAL';

-- 索引
CREATE INDEX IF NOT EXISTS idx_tm_folder_storage_type ON tm_folder(storage_type);
CREATE INDEX IF NOT EXISTS idx_tm_folder_tenant_storage ON tm_folder(tenant_id, storage_type);
