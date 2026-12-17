-- V61: Notebook AI 全局 Git 连接配置 + notebook 工程 Git 信息
-- 每用户一个 GitLab 仓库，所有 notebook 工程作为仓库下子文件夹
-- token AES-128-CBC 加密存储（不存明文），与 tm_git_repo_binding 一致

CREATE TABLE tm_git_connection (
    username         VARCHAR(50)  NOT NULL,
    gitlab_base_url  VARCHAR(500) NOT NULL,
    project_id       VARCHAR(100) NOT NULL,
    project_path     VARCHAR(500),
    repo_url         VARCHAR(500) NOT NULL,
    branch           VARCHAR(100) NOT NULL DEFAULT 'main',
    token_encrypted  TEXT         NULL,
    created_at       TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at       TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_git_connection PRIMARY KEY (username)
);

COMMENT ON TABLE tm_git_connection IS 'Notebook AI 全局 Git 连接（每用户一个 GitLab 仓库）';
COMMENT ON COLUMN tm_git_connection.username IS '账号（notebook 侧 JUPYTERHUB_USER）';
COMMENT ON COLUMN tm_git_connection.gitlab_base_url IS '自建 GitLab 地址（如 https://gitlab.example.com）';
COMMENT ON COLUMN tm_git_connection.project_id IS 'GitLab 项目 ID';
COMMENT ON COLUMN tm_git_connection.project_path IS 'GitLab 项目路径（namespace/project）';
COMMENT ON COLUMN tm_git_connection.repo_url IS 'Git 仓库 HTTPS URL（http_url_to_repo）';
COMMENT ON COLUMN tm_git_connection.branch IS '默认分支名';
COMMENT ON COLUMN tm_git_connection.token_encrypted IS 'AES-128-CBC 加密的 GitLab PAT（Base64）';

CREATE TABLE tm_notebook_git_info (
    id                 VARCHAR(36)  NOT NULL,
    username           VARCHAR(50)  NOT NULL,
    notebook_id        VARCHAR(64)  NOT NULL,
    project_folder     VARCHAR(200) NOT NULL,
    branch             VARCHAR(100) NOT NULL,
    last_commit_hash   VARCHAR(64),
    last_commit_message VARCHAR(500),
    last_commit_time   TIMESTAMP,
    last_push_time     TIMESTAMP,
    CONSTRAINT pk_notebook_git_info PRIMARY KEY (id),
    CONSTRAINT uk_notebook_git_info_user_nb UNIQUE (username, notebook_id)
);

CREATE INDEX idx_notebook_git_info_username ON tm_notebook_git_info(username);

COMMENT ON TABLE tm_notebook_git_info IS 'notebook 工程的 Git 同步信息（push 后回写）';
COMMENT ON COLUMN tm_notebook_git_info.username IS '账号';
COMMENT ON COLUMN tm_notebook_git_info.notebook_id IS 'notebook 工程 ID（= Git 子文件夹名）';
COMMENT ON COLUMN tm_notebook_git_info.project_folder IS 'Git 仓库内项目文件夹路径';
COMMENT ON COLUMN tm_notebook_git_info.last_commit_hash IS '最近一次提交的 hash';
COMMENT ON COLUMN tm_notebook_git_info.last_commit_message IS '最近一次提交评论';
COMMENT ON COLUMN tm_notebook_git_info.last_commit_time IS '最近一次提交时间';
COMMENT ON COLUMN tm_notebook_git_info.last_push_time IS '最近一次推送时间';
