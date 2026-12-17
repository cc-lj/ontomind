-- V151: iam_policy 补内置标记列 + 默认基础权限策略（可被直接删除的兜底）
-- 目的：IamPolicy 实体已引用 is_builtin（内置策略删除时放行、不做角色引用拦截），
--       但 V144 建 iam_policy 表时漏了这列，导致表结构与实体漂移；此处补列。
--       同时 seed 一条「默认基础权限策略」绑定到默认只读角色，作为升级兜底。
--       seed 用 ON CONFLICT DO UPDATE：历史库已手工回填过该行时，也能纠正 is_builtin=TRUE。

-- 1. 内置标记列（默认 FALSE；内置策略删除时放行，自定义策略仍走「被角色引用则禁止删除」的级联保护）
ALTER TABLE iam_policy ADD COLUMN IF NOT EXISTS is_builtin BOOLEAN NOT NULL DEFAULT FALSE;

-- 2. 默认基础权限策略（无约束兜底：ALLOW 全部谓词；绑定到默认只读角色）
--    注：策略默认「允许全部谓词」，本质是 no-op；基础读权限由 role-instance-reader 的 READ 动作提供，
--    字段级收放由用户后续按需新增 DENY 策略覆盖。
INSERT INTO iam_policy (id, name, scope_type, scope_id, effect, action, resource_type, resource_pattern, is_builtin)
VALUES ('seed-default-policy', '默认策略（基础权限）', 'ORGANIZATION', 'default-org', 'ALLOW', 'READ', 'PREDICATE', '*', TRUE)
ON CONFLICT (id) DO UPDATE SET is_builtin = EXCLUDED.is_builtin;

-- 3. 默认策略绑定到默认只读角色（幂等）
INSERT INTO iam_role_policy (role_id, policy_id)
VALUES ('role-instance-reader', 'seed-default-policy')
ON CONFLICT DO NOTHING;
