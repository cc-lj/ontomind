-- V81: 租户名全局唯一 + 本体实例名租户内唯一
-- 根因：createTenant / create 只有应用层 exists 检查、没有数据库唯一约束，
-- 双击提交或并发请求时，两个请求会同时通过检查、先后落库 → 出现同名记录（如两条「教育租户」）。
-- 应用层 exists 检查保留用于友好报错，数据库唯一约束才是最终防线；此处先清理存量重复，再补约束。
-- 注意：本体实例名唯一性作用域是「同一租户内」，不同租户之间允许同名实例。

-- 1) 清理重名租户：每组同名租户保留 created_at 最早（并列取 id 最小）的一条，
--    其余租户名下的实例先迁移到保留者名下，再删除重复租户。
WITH ranked AS (
    SELECT id, name,
           ROW_NUMBER() OVER (PARTITION BY name ORDER BY created_at ASC, id ASC) AS rn
    FROM tm_tenant
),
keep AS (
    SELECT id, name FROM ranked WHERE rn = 1
),
dup AS (
    SELECT id, name FROM ranked WHERE rn > 1
)
UPDATE tm_ontology_instance i
SET tenant_id = k.id
FROM dup d
JOIN keep k ON k.name = d.name
WHERE i.tenant_id = d.id;

DELETE FROM tm_tenant
WHERE id IN (
    SELECT id FROM (
        SELECT id, ROW_NUMBER() OVER (PARTITION BY name ORDER BY created_at ASC, id ASC) AS rn
        FROM tm_tenant
    ) x WHERE rn > 1
);

-- 2) 清理同一租户内的重名本体实例：每组保留 created_at 最早（并列取 id 最小）的一条。
--    （重名实例仅可能由历史并发创建/改名产生，现实极少；被删实例对应的命名图数据仍留在 TDB2，
--      如需回收可在删除/清空流程中一并处理。）
DELETE FROM tm_ontology_instance
WHERE id IN (
    SELECT id FROM (
        SELECT id, ROW_NUMBER() OVER (PARTITION BY tenant_id, name ORDER BY created_at ASC, id ASC) AS rn
        FROM tm_ontology_instance
    ) x WHERE rn > 1
);

-- 3) 数据库唯一约束（最终防线）
ALTER TABLE tm_tenant ADD CONSTRAINT uq_tenant_name UNIQUE (name);
ALTER TABLE tm_ontology_instance ADD CONSTRAINT uq_instance_tenant_name UNIQUE (tenant_id, name);
