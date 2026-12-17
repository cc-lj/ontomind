-- V144: IAM 骨架 —— 组/部门、组成员、细粒度 ABAC 策略、角色-策略绑定、审计（P1）

-- 组/部门（主体侧，挂组织下，可嵌套）
CREATE TABLE IF NOT EXISTS iam_group (
    id              VARCHAR(36) PRIMARY KEY,
    name            VARCHAR(100) NOT NULL,
    description     VARCHAR(500),
    organization_id VARCHAR(36) NOT NULL,   -- 归属组织（主体侧）
    parent_id       VARCHAR(36),            -- 可空：组嵌套，映射企业部门层级
    external_source VARCHAR(20),
    external_id     VARCHAR(200),
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (organization_id, name)
);

-- 组成员（user_id 引用归一化 iam_identity.id）
CREATE TABLE IF NOT EXISTS iam_group_member (
    group_id VARCHAR(36) NOT NULL,
    user_id  VARCHAR(36) NOT NULL,
    PRIMARY KEY (group_id, user_id)
);

CREATE INDEX IF NOT EXISTS idx_iam_group_member_user ON iam_group_member(user_id);

-- 细粒度 ABAC 条件策略（AWS Condition 式，行/列级）
CREATE TABLE IF NOT EXISTS iam_policy (
    id               VARCHAR(36) PRIMARY KEY,
    name             VARCHAR(100) NOT NULL,
    scope_type       VARCHAR(20) NOT NULL,   -- ORGANIZATION / TENANT / INSTANCE
    scope_id         VARCHAR(500) NOT NULL,  -- ORGANIZATION→iam_organization.id；TENANT→tm_tenant.id；INSTANCE→graphUri
    effect           VARCHAR(10) NOT NULL,   -- ALLOW / DENY
    action           VARCHAR(20) NOT NULL,   -- READ / WRITE / ...
    resource_type    VARCHAR(20) NOT NULL,   -- PREDICATE / SUBJECT_TYPE / GRAPH / TOOL
    resource_pattern VARCHAR(500) NOT NULL,  -- 支持通配 *
    condition_json   TEXT,                   -- 环境/主体/资源属性条件（SpEL）
    priority         INT NOT NULL DEFAULT 0,
    created_at       TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_iam_policy_scope ON iam_policy(scope_type, scope_id);

-- 角色 ↔ 策略绑定
CREATE TABLE IF NOT EXISTS iam_role_policy (
    role_id   VARCHAR(36) NOT NULL,
    policy_id VARCHAR(36) NOT NULL,
    PRIMARY KEY (role_id, policy_id)
);

-- 审计：授权变更必记，拒绝访问可选记
CREATE TABLE IF NOT EXISTS iam_audit (
    id         VARCHAR(36) PRIMARY KEY,
    subject_id VARCHAR(36),
    action     VARCHAR(20) NOT NULL,   -- GRANT / REVOKE / DENY_ACCESS
    target     TEXT,
    detail     TEXT,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_iam_audit_subject ON iam_audit(subject_id);
CREATE INDEX IF NOT EXISTS idx_iam_audit_created ON iam_audit(created_at);
