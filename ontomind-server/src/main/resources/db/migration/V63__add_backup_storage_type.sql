-- OntoMind 智能本体平台 - 备份记录增加存储后端字段（本地 -> MinIO 迁移）
-- V63__add_backup_storage_type.sql

ALTER TABLE tm_backup_record ADD COLUMN IF NOT EXISTS storage_type VARCHAR(20) DEFAULT 'LOCAL';
ALTER TABLE tm_backup_record ADD COLUMN IF NOT EXISTS storage_path VARCHAR(500);

COMMENT ON COLUMN tm_backup_record.storage_type IS '备份存储后端：LOCAL/MINIO';
COMMENT ON COLUMN tm_backup_record.storage_path IS 'MinIO 对象前缀，如 backup/{backupId}/';
