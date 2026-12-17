-- V149: 补 V143 之后新建租户的组织归属。
-- V143 只在迁移时对「当时已存在的租户」回填 organization_id='default-org'；
-- 之后经 createTenant 新建的租户该列为 NULL，导致 admin 的 org-admin 授权（scope=default-org）
-- 匹配不到组织祖先 → 访问本体知识库报「无权限访问该租户数据：无授权」。
-- 此处兜底回填所有无归属租户；新建路径已由 TenantServiceImpl.createTenant 默认归入默认组织。
UPDATE tm_tenant SET organization_id = 'default-org' WHERE organization_id IS NULL;
