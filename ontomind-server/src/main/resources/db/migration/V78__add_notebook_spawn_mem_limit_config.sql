-- V78: Notebook 单用户容器内存上限（系统管理 → 系统配置 可后台调整）
-- mem-limit-gb: 单用户容器内存上限（GB），0 或空 = 按宿主机内存自适应。
--   仅对「新 spawn 的容器」生效——Docker 无法调整运行中容器的 mem_limit，
--   DockerSpawner 只在 create 容器那一刻读该值。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('notebook.spawn.mem-limit-gb', '', 'Notebook 单用户容器内存上限(GB)，0/空=按宿主机自适应；仅对新打开的容器生效')
ON CONFLICT (config_key) DO NOTHING;
