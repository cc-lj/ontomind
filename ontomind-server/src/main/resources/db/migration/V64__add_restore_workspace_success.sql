-- OntoMind 智能本体平台 - 恢复记录增加工作区恢复状态字段
-- V64__add_restore_workspace_success.sql

ALTER TABLE tm_restore_record ADD COLUMN IF NOT EXISTS workspace_success BOOLEAN DEFAULT FALSE;

COMMENT ON COLUMN tm_restore_record.workspace_success IS '工作区目录（notebook / jupyterhub）恢复是否成功';
