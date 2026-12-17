-- V38: tm_skill_file_version 新增 skill_version_id，关联到 tm_skill_version
-- 当保存 Markdown 创建 SkillVersion 时，同步为当前文件创建快照并绑定到该版本
-- 选择 Skill 历史版本时可通过 skill_version_id 还原该版本的文件列表

ALTER TABLE tm_skill_file_version ADD COLUMN IF NOT EXISTS skill_version_id VARCHAR(36);
CREATE INDEX IF NOT EXISTS idx_skill_file_version_sv_id ON tm_skill_file_version(skill_version_id);
