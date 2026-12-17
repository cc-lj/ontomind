-- 数据加载记录按创建时间定期清理（默认保留 30 天），为清理查询补索引
CREATE INDEX IF NOT EXISTS idx_import_job_created_at ON tm_data_import_job(created_at);
