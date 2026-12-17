-- 文件夹表：将文件夹从 localStorage 迁移到数据库持久化
CREATE TABLE IF NOT EXISTS tm_folder (
    id          VARCHAR(36)   PRIMARY KEY,
    name        VARCHAR(255)  NOT NULL,          -- 文件夹名称
    path        VARCHAR(500)  NOT NULL UNIQUE,    -- 文件夹完整路径，如 /myFolder，唯一约束
    tenant_id   VARCHAR(36)   NOT NULL DEFAULT 'default',  -- 所属租户
    parent_path VARCHAR(500),                     -- 父文件夹路径，根目录下为 NULL
    created_at  TIMESTAMP     NOT NULL,
    updated_at  TIMESTAMP     NOT NULL
);

-- 索引
CREATE INDEX idx_tm_folder_tenant_id ON tm_folder(tenant_id);
CREATE INDEX idx_tm_folder_parent_path ON tm_folder(parent_path);
