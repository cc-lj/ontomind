-- V34: tm_sop 表新增 requirement 字段，保存业务需求描述
ALTER TABLE tm_sop ADD COLUMN IF NOT EXISTS requirement TEXT;
