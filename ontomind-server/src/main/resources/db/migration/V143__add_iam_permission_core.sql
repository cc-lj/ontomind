-- V143: IAM 细粒度权限 —— 组织/角色/身份/授权四张核心表 + 存量数据种子引导（P0）
-- 目标：堵住「任意登录用户可查任意命名图」的横向越权，同时保证存量用户按旧角色等价放行（deny-by-default 前的兜底）。

-- 1. 组织（主体侧顶级 + 资源侧归属，标准组织模型）
CREATE TABLE IF NOT EXISTS iam_organization (
    id              VARCHAR(36) PRIMARY KEY,
    name            VARCHAR(100) NOT NULL UNIQUE,
    description     VARCHAR(500),
    parent_id       VARCHAR(36),        -- 可空：多级组织（集团→子公司）
    external_source VARCHAR(20),        -- wecom / dingtalk / ldap / local
    external_id     VARCHAR(200),       -- 企微 corpid / LDAP 根
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 2. 角色（RBAC）
CREATE TABLE IF NOT EXISTS iam_role (
    id              VARCHAR(36) PRIMARY KEY,
    name            VARCHAR(100) NOT NULL UNIQUE,
    description     VARCHAR(500),
    is_builtin      BOOLEAN NOT NULL DEFAULT FALSE,
    external_source VARCHAR(20),
    external_id     VARCHAR(200),
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 3. 身份归一（本地账号 + 外部账号 → 归一化主体）
CREATE TABLE IF NOT EXISTS iam_identity (
    id              VARCHAR(36) PRIMARY KEY,   -- 归一化 subject id（本地账号复用 tm_user.id）
    source          VARCHAR(20) NOT NULL,      -- local / ldap / wecom / dingtalk / oidc / saml
    external_id     VARCHAR(200),              -- 外部体系唯一 ID（企微 userid / LDAP uid）
    local_user_id   VARCHAR(36),               -- 本地账号则指向 tm_user.id
    display_name    VARCHAR(100),
    attributes_json TEXT,                      -- 归一化属性（部门/职级等，供 ABAC）
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (source, external_id)
);

-- 4. 角色授权到作用域（RBAC + ReBAC 作用域继承，Azure 式）
CREATE TABLE IF NOT EXISTS iam_role_assignment (
    id           VARCHAR(36) PRIMARY KEY,
    subject_type VARCHAR(20) NOT NULL,   -- USER / GROUP / ORGANIZATION / SERVICE
    subject_id   VARCHAR(36) NOT NULL,   -- 归一化 id：USER/SERVICE→iam_identity.id，GROUP→iam_group.id，ORGANIZATION→iam_organization.id
    role_id      VARCHAR(36) NOT NULL,
    scope_type   VARCHAR(20) NOT NULL,   -- ORGANIZATION / TENANT / INSTANCE
    scope_id     VARCHAR(500) NOT NULL,  -- ORGANIZATION→iam_organization.id；TENANT→tm_tenant.id；INSTANCE→graphUri
    effect       VARCHAR(10) NOT NULL,   -- ALLOW / DENY
    expires_at   TIMESTAMP,              -- 预留：授权过期时间（暂不实现）
    created_at   TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (subject_type, subject_id, role_id, scope_type, scope_id)
);

CREATE INDEX IF NOT EXISTS idx_iam_assignment_subject ON iam_role_assignment(subject_type, subject_id);
CREATE INDEX IF NOT EXISTS idx_iam_assignment_scope ON iam_role_assignment(scope_type, scope_id);

-- 5. 资源侧归属：给现有存储租户表加组织关联
ALTER TABLE tm_tenant ADD COLUMN IF NOT EXISTS organization_id VARCHAR(36);

-- 6. 种子：默认组织 + 内置角色
INSERT INTO iam_organization (id, name, description)
VALUES ('default-org', '默认组织', '系统默认组织（存量数据归属）')
ON CONFLICT DO NOTHING;

INSERT INTO iam_role (id, name, description, is_builtin) VALUES
  ('role-org-admin',       'organization_admin', '组织下全部租户/实例库的读写删 + 授权', TRUE),
  ('role-tenant-admin',    'tenant_admin',       '租户下全部实例库的读写删 + 授权', TRUE),
  ('role-instance-writer', 'instance_writer',    '实例库读写', TRUE),
  ('role-instance-reader', 'instance_reader',    '实例库只读', TRUE)
ON CONFLICT DO NOTHING;

-- 存量租户统一归属到默认组织
UPDATE tm_tenant SET organization_id = 'default-org' WHERE organization_id IS NULL;

-- 7. 存量本地账号 → 归一化身份（iam_identity.id 复用 tm_user.id，后续 JWT/IdP 直接按此解析）
INSERT INTO iam_identity (id, source, local_user_id, display_name)
SELECT u.id, 'local', u.id, u.username FROM tm_user u
ON CONFLICT DO NOTHING;

-- 8. 存量用户按旧角色等价授权到「默认组织」作用域（覆盖该组织下所有存量/新增租户），deny-by-default 前的兜底
INSERT INTO iam_role_assignment (id, subject_type, subject_id, role_id, scope_type, scope_id, effect)
SELECT md5(u.id || ':ORG:default-org:' || r.id), 'USER', u.id, r.id, 'ORGANIZATION', 'default-org', 'ALLOW'
FROM tm_user u
JOIN iam_role r ON r.id = CASE u.role
    WHEN 'ADMIN'    THEN 'role-org-admin'
    WHEN 'OPERATOR' THEN 'role-instance-writer'
    WHEN 'VIEWER'   THEN 'role-instance-reader'
    ELSE 'role-instance-reader'
END
ON CONFLICT DO NOTHING;
