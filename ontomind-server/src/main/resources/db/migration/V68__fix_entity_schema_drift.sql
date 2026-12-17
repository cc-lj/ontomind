-- V68: 补齐 JPA 实体与 Flyway 迁移之间的 schema 漂移列
-- ddl-auto 从 update 切回 validate 后，Hibernate 校验会失败于以下实体列缺失：
--   tm_ontology.domain_id          -> Ontology.domainId（业务域关联，length=36）
--   tm_business_rule.description   -> BusinessRule.description（规则描述，length=500）
--   tm_skill_file.is_binary        -> SkillFile.binary（二进制文件标记，@Column(name="is_binary")）
-- 全部使用 IF NOT EXISTS 幂等可重入，老库（曾用 update 自动补列）重跑无副作用。

ALTER TABLE tm_ontology ADD COLUMN IF NOT EXISTS domain_id VARCHAR(36);
ALTER TABLE tm_business_rule ADD COLUMN IF NOT EXISTS description VARCHAR(500);
ALTER TABLE tm_skill_file ADD COLUMN IF NOT EXISTS is_binary BOOLEAN NOT NULL DEFAULT FALSE;
