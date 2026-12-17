-- V59: 决策审计「任务流程」跟踪
-- 一次智能体运行 = 一个 task（task_id），运行内的每次工具调用 = 一个步骤决策（tool_name 非空）
-- 根决策（顶层 QUERY/ACTION）tool_name 为空；步骤决策按 created_at 排序还原执行顺序

ALTER TABLE tm_decision ADD COLUMN IF NOT EXISTS task_id   VARCHAR(64);
ALTER TABLE tm_decision ADD COLUMN IF NOT EXISTS tool_name VARCHAR(64);

CREATE INDEX IF NOT EXISTS idx_decision_task_id ON tm_decision(task_id);
CREATE INDEX IF NOT EXISTS idx_decision_tool_name ON tm_decision(tool_name);

COMMENT ON COLUMN tm_decision.task_id IS '任务流程关联身份（一次智能体运行 = 一个 taskId）';
COMMENT ON COLUMN tm_decision.tool_name IS 'MCP/工具名（步骤决策非空；根决策为空）';
