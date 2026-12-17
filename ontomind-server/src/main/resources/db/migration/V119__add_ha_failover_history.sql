-- 主备切换历史（设计 §6.4.1 主备管理页「切换历史」）：时间、触发人、结果、耗时。
-- 落 PG（CloudNativePG 主备共享），切主后新主能读到完整历史。
-- 只记录「手动切换」（server 写 REQUESTED → failover 控制器翻转 → 新主启动时补 COMPLETED）；
-- 自动 failover 由控制器独立翻转、无 PG 写入，暂不入表（控制器镜像无 psql，见 deploy/k8s/README.md 已知局限）。
CREATE TABLE IF NOT EXISTS tm_ha_failover_history (
    id             VARCHAR(36) PRIMARY KEY,
    trigger_type   VARCHAR(16) NOT NULL,          -- MANUAL（预留 AUTO）
    triggered_by   VARCHAR(128),                  -- 触发人（JWT 用户名）
    from_role      VARCHAR(16),                   -- 旧 active 角色（primary / standby）
    to_role        VARCHAR(16),                   -- 新 active 角色（切主完成后补）
    status         VARCHAR(16) NOT NULL,          -- REQUESTED / COMPLETED / FAILED
    request_nonce  VARCHAR(64),                   -- 触发信号 nonce（对应 failover 控制器的 ConfigMap 信号）
    message        VARCHAR(512),                  -- 结果说明（失败原因 / 被后续切换覆盖等）
    created_at     TIMESTAMP NOT NULL,            -- 请求发起时间
    completed_at   TIMESTAMP                      -- 完成时间（耗时 = completed_at - created_at）
);

CREATE INDEX IF NOT EXISTS idx_ha_failover_history_created ON tm_ha_failover_history (created_at);
CREATE INDEX IF NOT EXISTS idx_ha_failover_history_status ON tm_ha_failover_history (status);
