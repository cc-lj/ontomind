-- V128: Pellet/SWRL 推理物化模型规模上限（系统管理 → 系统配置 可后台调整）
-- 超过此三元组数即改走「规则相关投影」的增量推理，而非把整库读进堆内存（默认 1000000 = 100 万）
-- 调大须保证 JVM 堆足够（内存 Model 单份约 0.5~1KB/三元组，流水线含快照 + gRPC 转换等多份副本）
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('reasoning.max-materialize-triples', '1000000', '推理物化模型规模上限（三元组数，默认 1000000）：超过则改走规则相关投影的增量推理，避免整库进内存 OOM')
ON CONFLICT (config_key) DO NOTHING;
