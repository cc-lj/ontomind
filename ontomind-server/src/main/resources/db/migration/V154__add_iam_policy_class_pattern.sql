-- V154: iam_policy 加 class_pattern（本体类 IRI，逗号合并）—— 类级 deny 与谓词级 deny 分开存储
ALTER TABLE iam_policy ADD COLUMN IF NOT EXISTS class_pattern TEXT;
