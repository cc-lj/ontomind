-- V31: 本体智能体定时任务持久化表
-- 解决 localStorage 存储在重建部署后丢失的问题

CREATE TABLE IF NOT EXISTS tm_agent_schedule_task (
    id              VARCHAR(36)  NOT NULL,
    username        VARCHAR(50)  NOT NULL,
    name            VARCHAR(500) NOT NULL,
    execution_count VARCHAR(20)  NOT NULL DEFAULT 'multiple',
    frequency       VARCHAR(20),
    hour_interval   INT,
    weekly_day      INT,
    monthly_day     INT,
    execution_time  VARCHAR(5)   NOT NULL DEFAULT '09:00',
    command         TEXT,
    status          VARCHAR(20)  NOT NULL DEFAULT 'active',
    next_run        TIMESTAMP,
    last_run        TIMESTAMP,
    run_count       INT          NOT NULL DEFAULT 0,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_agent_schedule_task PRIMARY KEY (id)
);

CREATE INDEX IF NOT EXISTS idx_agent_schedule_task_user ON tm_agent_schedule_task(username);
