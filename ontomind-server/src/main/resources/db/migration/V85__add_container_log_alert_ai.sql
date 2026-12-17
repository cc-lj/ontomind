-- 容器日志告警 AI 分析字段：由 ContainerLogAlertAiService 在扫描落库后对新增 ERROR 告警调 LLM，
-- 生成结构化「告警格式」（标题 / 摘要 / 建议），供 Dots 主动值守展示与 chat 播报。
ALTER TABLE tm_container_log_alert
    ADD COLUMN IF NOT EXISTS ai_title       VARCHAR(500),
    ADD COLUMN IF NOT EXISTS ai_summary     TEXT,
    ADD COLUMN IF NOT EXISTS ai_suggestion  TEXT,
    ADD COLUMN IF NOT EXISTS ai_analyzed_at TIMESTAMP;

-- 未分析（ai_analyzed_at 为空）的 error 告警按 last_seen_at 顺序扫描，配合 AI 分析服务分批消费
CREATE INDEX IF NOT EXISTS idx_container_log_alert_ai_pending
    ON tm_container_log_alert (ai_analyzed_at, last_seen_at DESC);
