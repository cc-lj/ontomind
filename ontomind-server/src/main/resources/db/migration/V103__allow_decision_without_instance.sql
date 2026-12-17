-- V103: 决策审计允许 instance_id 为空 —— 支持未绑定本体实例库的智能体对话也记录决策。
-- 原本 instance_id NOT NULL，导致未携带 ontology_names 的 Hermes 对话被埋点跳过无法入库。
ALTER TABLE tm_decision ALTER COLUMN instance_id DROP NOT NULL;

COMMENT ON COLUMN tm_decision.instance_id IS '实例化本体实例库 ID（未绑定本体实例的对话为空）';
