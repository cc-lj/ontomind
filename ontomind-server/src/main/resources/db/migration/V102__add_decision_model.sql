-- V102: 决策审计新增「模型」列，记录本次执行选用的大模型名称（模型管理中的 modelId）。
-- 用于决策审计列表 / 详情 / 任务流程中展示本次执行所用的大模型。
ALTER TABLE tm_decision ADD COLUMN model VARCHAR(255);

COMMENT ON COLUMN tm_decision.model IS '本次执行选用的大模型名称(modelId)';
