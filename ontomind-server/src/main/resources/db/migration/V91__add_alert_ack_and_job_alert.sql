-- 历史日志告警：容器告警增加「手工恢复 / 软删除」标记；作业类告警新增独立表 tm_job_alert。
-- 供 Dots 主动值守「日志告警」面板的「查看历史」抽屉（表格 + 每日趋势图）统一查询。
ALTER TABLE tm_container_log_alert
    ADD COLUMN IF NOT EXISTS manually_resolved BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS deleted           BOOLEAN NOT NULL DEFAULT false;

CREATE INDEX IF NOT EXISTS idx_container_log_alert_deleted ON tm_container_log_alert (deleted);

-- 作业类告警表：本体构建 / 实例化流水线执行失败沉淀为告警记录（多模 MDP 预留 category='mdp'）。
-- 由 JobAlertScheduler 每 5 分钟扫描 tm_build_task / tm_instantiation_task 的失败任务 upsert。
CREATE TABLE IF NOT EXISTS tm_job_alert (
    id                VARCHAR(36)  PRIMARY KEY,
    category          VARCHAR(20)  NOT NULL,          -- build / pipeline / mdp（预留）
    name              VARCHAR(500),                   -- 告警名称（任务名）
    description       TEXT,                           -- 告警说明
    log_detail        TEXT,                           -- 日志详情（失败信息）
    suggestion        TEXT,                           -- 消除建议
    status            VARCHAR(20)  NOT NULL DEFAULT 'active',  -- active=异常 / resolved=已恢复（手工）
    source_id         VARCHAR(255) NOT NULL,          -- 源任务 id（tm_build_task.id / tm_instantiation_task.id）
    link              VARCHAR(255),                   -- 前端跳转路径
    manually_resolved BOOLEAN      NOT NULL DEFAULT false,
    deleted           BOOLEAN      NOT NULL DEFAULT false,
    occurred_at       TIMESTAMP,                      -- 首次失败时间（每日趋势按此统计）
    last_seen_at      TIMESTAMP,
    created_at        TIMESTAMP    NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_job_alert_category_source ON tm_job_alert (category, source_id);
CREATE INDEX IF NOT EXISTS idx_job_alert_deleted ON tm_job_alert (deleted);
CREATE INDEX IF NOT EXISTS idx_job_alert_occurred ON tm_job_alert (occurred_at);
