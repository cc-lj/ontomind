-- V71: Doris Stream Load 导入参数（系统管理 → 系统配置 可后台调整）
-- enabled:   全局开关，关闭后 Doris 导入回退 JDBC 批量 INSERT
-- http-port: FE HTTP 端口（Stream Load 走 HTTP PUT，默认 8030）
-- chunk-mb:  单次上传分块大小（MB），超出即触发一次 HTTP PUT
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('doris.stream-load.enabled', 'true', 'Doris Stream Load 全局开关（关闭后回退 JDBC 批量 INSERT）'),
('doris.stream-load.http-port', '8030', 'Doris Stream Load FE HTTP 端口（默认 8030）'),
('doris.stream-load.chunk-mb', '20', 'Doris Stream Load 单次上传分块大小（MB）')
ON CONFLICT (config_key) DO NOTHING;
