-- V32: 本体智能体用户技能持久化表
-- 解决"我的技能" localStorage 存储在重建部署后丢失的问题

CREATE TABLE IF NOT EXISTS tm_agent_user_skill (
    id              VARCHAR(36)  NOT NULL,
    username        VARCHAR(50)  NOT NULL,
    skill_name      VARCHAR(500) NOT NULL,
    description     TEXT,
    tag             VARCHAR(100),
    prompt          TEXT,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_agent_user_skill PRIMARY KEY (id),
    CONSTRAINT uk_agent_user_skill_user_name UNIQUE (username, skill_name)
);

CREATE INDEX IF NOT EXISTS idx_agent_user_skill_user ON tm_agent_user_skill(username);
