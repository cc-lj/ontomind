-- V157: 服务主体种子兜底回填（幂等）
-- 背景：V145/V147 已标记应用后，环境可能因 restore / schema 漂移丢失 iam_identity 的服务身份行，
--   导致 agent 调 MCP 工具时 CurrentSubject.resolveServiceIdentity("internal-service") 查无此人，
--   ToolAccessGuard 返回「未认证」。本迁移在 V145/V147 基础上幂等重插：已存在跳过、缺失补回，
--   避免各环境因同样原因重复踩坑。后续再因 restore 丢行，可另起新版本按同款 ON CONFLICT 补种。
-- 依赖：iam_role_assignment 引用的 role-org-admin / default-org 来自 V143 基础种子（本迁移不重复建）。

INSERT INTO iam_identity (id, source, external_id, display_name) VALUES
  ('service-internal', 'service', 'internal-service', '内部服务'),
  ('service-agent',    'service', 'agent',           '本体智能体'),
  ('service-notebook', 'service', 'notebook',        'Notebook'),
  ('service-mcp',      'service', 'mcp',             'MCP 工具')
ON CONFLICT DO NOTHING;

INSERT INTO iam_role_assignment (id, subject_type, subject_id, role_id, scope_type, scope_id, effect) VALUES
  ('svc-internal-org-admin', 'SERVICE', 'service-internal', 'role-org-admin', 'ORGANIZATION', 'default-org', 'ALLOW'),
  ('svc-agent-org-admin',    'SERVICE', 'service-agent',    'role-org-admin', 'ORGANIZATION', 'default-org', 'ALLOW'),
  ('svc-notebook-org-admin', 'SERVICE', 'service-notebook', 'role-org-admin', 'ORGANIZATION', 'default-org', 'ALLOW'),
  ('svc-mcp-org-admin',      'SERVICE', 'service-mcp',      'role-org-admin', 'ORGANIZATION', 'default-org', 'ALLOW')
ON CONFLICT DO NOTHING;
