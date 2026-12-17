-- V156: 内置角色权限去掉「管理(ADMIN)」—— 角色权限只保留 读/写/删除 三项（ADMIN 是角色级动作，不参与数据鉴权）
UPDATE iam_role
SET permissions = 'READ,WRITE,DELETE'
WHERE id IN ('role-org-admin', 'role-tenant-admin');
