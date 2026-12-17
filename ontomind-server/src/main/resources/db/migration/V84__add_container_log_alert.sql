-- 容器日志告警表：定时扫描 docker 容器日志，把 ERROR/WARN 关键行沉淀为告警记录，
-- 供 Dots 主动值守「日志告警·系统类」直接查询，避免每次页面轮询都实时扫描 docker 日志。
CREATE TABLE IF NOT EXISTS tm_container_log_alert (
    id            VARCHAR(36)  PRIMARY KEY,
    container     VARCHAR(255) NOT NULL,
    image         VARCHAR(500),
    level         VARCHAR(20)  NOT NULL,          -- error / warning
    status        VARCHAR(20)  NOT NULL DEFAULT 'active',  -- active=异常 / resolved=已恢复正常
    message       TEXT         NOT NULL,          -- 原始日志行
    reason        TEXT,                           -- 告警原因解释（扫描时按模式生成）
    message_hash  VARCHAR(64)  NOT NULL,          -- container+message 的 MD5，用于去重
    first_seen_at TIMESTAMP    NOT NULL,
    last_seen_at  TIMESTAMP    NOT NULL,
    created_at    TIMESTAMP    NOT NULL
);

-- 去重唯一索引：同一容器内同一条日志行只保留一条，重复出现时刷新 last_seen_at
CREATE UNIQUE INDEX IF NOT EXISTS uk_container_log_alert_hash ON tm_container_log_alert (container, message_hash);
CREATE INDEX IF NOT EXISTS idx_container_log_alert_last_seen ON tm_container_log_alert (last_seen_at DESC);
CREATE INDEX IF NOT EXISTS idx_container_log_alert_status ON tm_container_log_alert (status);
