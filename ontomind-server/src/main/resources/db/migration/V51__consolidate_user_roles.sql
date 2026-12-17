-- OntoMind 智能本体平台 - 角色合并
-- V51__consolidate_user_roles.sql
-- 移除 DATA_ENGINEER / BUSINESS_ANALYST / DOMAIN_EXPERT 三个角色，统一迁移为 OPERATOR（操作员）

UPDATE tm_user
SET role = 'OPERATOR'
WHERE role IN ('DATA_ENGINEER', 'BUSINESS_ANALYST', 'DOMAIN_EXPERT');
