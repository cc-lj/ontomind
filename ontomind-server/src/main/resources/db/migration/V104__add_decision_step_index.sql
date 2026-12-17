-- V104: 决策审计步骤决策加显式顺序列 step_index。
-- 原先「任务流程」步骤顺序完全依赖 created_at 排序还原执行顺序；
-- Agent 侧并发上报（asyncio.gather）后 created_at 不再保证与真实执行顺序一致，
-- 故引入 step_index（同 taskId 下从 0 递增）作为步骤排序的权威依据，created_at 仅兜底。
ALTER TABLE tm_decision ADD COLUMN IF NOT EXISTS step_index INT;

CREATE INDEX IF NOT EXISTS idx_decision_task_step ON tm_decision(task_id, step_index);

COMMENT ON COLUMN tm_decision.step_index IS '步骤决策在同 taskId 下的执行顺序（从 0 起）；根决策为空，排序时回退 created_at';
