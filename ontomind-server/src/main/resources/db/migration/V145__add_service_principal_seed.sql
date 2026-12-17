-- V145: 服务主体种子 —— internal-service 归一化身份 + 默认组织全权限授权（P4）
-- 由「整体放行」收口为「显式身份 + 授权」；后续可按需收窄该授权的 scope 以限制内部服务。

INSERT INTO iam_identity (id, source, external_id, display_name)
VALUES ('service-internal', 'service', 'internal-service', '内部服务')
ON CONFLICT DO NOTHING;

INSERT INTO iam_role_assignment (id, subject_type, subject_id, role_id, scope_type, scope_id, effect)
VALUES ('svc-internal-org-admin', 'SERVICE', 'service-internal', 'role-org-admin', 'ORGANIZATION', 'default-org', 'ALLOW')
ON CONFLICT DO NOTHING;
