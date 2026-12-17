-- V147: 服务主体种子 —— 区分 agent / notebook / mcp 三个内部服务（P4）
-- 各服务初始授默认组织全权限（等价旧 internal-service 行为），后续可按需收窄各自 scope。
-- internal-service 仍保留为未带 X-Service-Name 头的兜底身份。

INSERT INTO iam_identity (id, source, external_id, display_name) VALUES
  ('service-agent',    'service', 'agent',    '本体智能体'),
  ('service-notebook', 'service', 'notebook', 'Notebook'),
  ('service-mcp',      'service', 'mcp',      'MCP 工具')
ON CONFLICT DO NOTHING;

INSERT INTO iam_role_assignment (id, subject_type, subject_id, role_id, scope_type, scope_id, effect) VALUES
  ('svc-agent-org-admin',    'SERVICE', 'service-agent',    'role-org-admin', 'ORGANIZATION', 'default-org', 'ALLOW'),
  ('svc-notebook-org-admin', 'SERVICE', 'service-notebook', 'role-org-admin', 'ORGANIZATION', 'default-org', 'ALLOW'),
  ('svc-mcp-org-admin',      'SERVICE', 'service-mcp',      'role-org-admin', 'ORGANIZATION', 'default-org', 'ALLOW')
ON CONFLICT DO NOTHING;
