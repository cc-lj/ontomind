-- V36: tm_sop 表新增 skill_id 字段，持久化 SOP 与 Skill 的关联
ALTER TABLE tm_sop ADD COLUMN IF NOT EXISTS skill_id VARCHAR(36);
CREATE INDEX IF NOT EXISTS idx_sop_skill_id ON tm_sop(skill_id);
