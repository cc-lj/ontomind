-- V173: 流水线异步作业持久化（服务重启后孤儿作业收尾）
--
-- 背景：Step3 生成 / Step5 加载的作业状态只存在内存（step5JobStatus）。服务重启后内存态丢失，
-- /pipeline/load/status 与 /pipeline/generate/status 会一直返回 processing，前端永久转圈。
-- 现在作业启动即登记到 tm_pipeline_async_job，终态落库；启动时把仍为非终态的作业统一置 failed。

ALTER TABLE tm_pipeline_async_job ADD COLUMN IF NOT EXISTS error_message TEXT;
ALTER TABLE tm_pipeline_async_job ADD COLUMN IF NOT EXISTS updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP;

-- 老数据（若有）补 updated_at，供按时间清理历史记录
UPDATE tm_pipeline_async_job SET updated_at = created_at WHERE updated_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_pp_aj_status ON tm_pipeline_async_job(status);
