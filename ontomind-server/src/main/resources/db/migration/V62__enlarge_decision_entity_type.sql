-- V62: 决策审计实体 entity_type 从 VARCHAR(30) 扩到 VARCHAR(500)
-- 本体知识问答（query.py）上报的实体 entityType 存完整 class IRI（如 http://…/Person），
-- 原 VARCHAR(30) 过短导致实体 INSERT 失败 → 整条决策事务回滚 → 决策审计无记录

ALTER TABLE tm_decision_entity ALTER COLUMN entity_type TYPE VARCHAR(500);
