-- V28: 聊天会话持久化表
-- 支持本体知识问答、多模知识服务、本体智能体三个模块的会话历史保存

CREATE TABLE IF NOT EXISTS tm_chat_session (
    id              VARCHAR(36)  NOT NULL,
    username        VARCHAR(50)  NOT NULL,
    title           VARCHAR(500),
    chat_type       VARCHAR(50)  NOT NULL,
    config_json     TEXT,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_chat_session PRIMARY KEY (id)
);

CREATE INDEX IF NOT EXISTS idx_chat_session_user_type ON tm_chat_session(username, chat_type);

CREATE TABLE IF NOT EXISTS tm_chat_message (
    id              VARCHAR(36)  NOT NULL,
    session_id      VARCHAR(36)  NOT NULL,
    role            VARCHAR(20)  NOT NULL,
    content         TEXT,
    metadata_json   TEXT,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_chat_message PRIMARY KEY (id),
    CONSTRAINT fk_chat_message_session FOREIGN KEY (session_id)
        REFERENCES tm_chat_session(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_chat_message_session ON tm_chat_message(session_id);
