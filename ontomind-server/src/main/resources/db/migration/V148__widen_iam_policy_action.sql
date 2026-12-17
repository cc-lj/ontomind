-- V148: 策略动作改多值（逗号分隔，与 iam_role.permissions 一致）—— READ,WRITE,DELETE 可组合
ALTER TABLE iam_policy ALTER COLUMN action TYPE VARCHAR(100);
