-- V55: Notebook Git 仓库绑定表
-- notebook ↔ 私有 Git 仓库，token AES-128-CBC 加密存储，不存明文

CREATE TABLE tm_git_repo_binding (
    id              VARCHAR(36)  NOT NULL,
    username        VARCHAR(50)  NOT NULL,
    notebook_path   VARCHAR(500) NOT NULL,
    repo_url        VARCHAR(500) NOT NULL,
    branch          VARCHAR(100) NOT NULL DEFAULT 'main',
    token_encrypted TEXT         NULL,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT pk_git_repo_binding PRIMARY KEY (id),
    CONSTRAINT uk_git_repo_binding_user_notebook UNIQUE (username, notebook_path)
);

CREATE INDEX idx_git_repo_binding_username ON tm_git_repo_binding(username);

COMMENT ON TABLE tm_git_repo_binding IS 'Notebook Git 仓库绑定';
COMMENT ON COLUMN tm_git_repo_binding.username IS '账号（notebook 侧 JUPYTERHUB_USER）';
COMMENT ON COLUMN tm_git_repo_binding.notebook_path IS 'notebook 相对 root_dir 的路径';
COMMENT ON COLUMN tm_git_repo_binding.repo_url IS 'Git 仓库 HTTPS URL';
COMMENT ON COLUMN tm_git_repo_binding.branch IS '分支名（默认 main）';
COMMENT ON COLUMN tm_git_repo_binding.token_encrypted IS 'AES-128-CBC 加密的 PAT（Base64）';
