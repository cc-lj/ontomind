-- V129: 增量推理投影的跨主语对象属性链最大扩展跳数（系统管理 → 系统配置 可后台调整）
-- 0=只投目标实例不扩展邻居；1=覆盖一跳 join（?x p ?y 且读 ?y 数据）；2=覆盖两跳链，以此类推
-- 每多一跳会多一次全库流式扫描，1.5 亿级库跳数过大会很慢，故上限 5，默认 1
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('reasoning.max-projection-hops', '1', '增量推理投影跨主语对象属性链最大扩展跳数（默认 1）：0=不扩展邻居，1=覆盖一跳 join，2=覆盖两跳链。每多一跳多一次全库流式扫描，大库跳数过大会变慢，上限 5')
ON CONFLICT (config_key) DO NOTHING;
