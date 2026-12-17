-- V152: iam_policy 的 scope_id / resource_pattern 支持多值（逗号合并）后放宽为 TEXT
-- 原因：实例库/谓词 IRI 支持多选、逗号合并存进单字段，全选时长度可能超过原 VARCHAR(500)，
--       报「数据值超出字段长度限制」。改为 TEXT（Postgres 无长度限制）。
ALTER TABLE iam_policy ALTER COLUMN scope_id TYPE TEXT;
ALTER TABLE iam_policy ALTER COLUMN resource_pattern TYPE TEXT;
