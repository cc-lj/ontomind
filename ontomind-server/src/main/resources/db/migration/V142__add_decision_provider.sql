-- V142: 决策审计新增「供应商」列，记录本次执行选用的大模型所属供应商。
-- 与 model 列配套：model 存模型 modelId，provider 存供应商名称（回退供应商 type）。
-- 由 DecisionService.record 在写入时按 model → ModelConfig → ModelProvider 回查填充。
ALTER TABLE tm_decision ADD COLUMN provider VARCHAR(255);

COMMENT ON COLUMN tm_decision.provider IS '本次执行选用的大模型所属供应商（名称，回退 type）';
