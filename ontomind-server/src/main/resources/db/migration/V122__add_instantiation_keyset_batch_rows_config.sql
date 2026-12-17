-- V122: 新增实例化有主键表 keyset 分页单批行数配置（默认 100000）。
-- 供实例化管线在「整表读取 + CSV 导出」阶段控制 keyset 分页的批大小：批越大往返越少、但单批内存物化行越多。
INSERT INTO tm_system_config (config_key, config_value, description) VALUES
('instantiation.keyset.batch-rows', '100000',
 '实例化有主键表 keyset 分页单批行数（批越大往返越少、单批内存越高）')
ON CONFLICT (config_key) DO NOTHING;
