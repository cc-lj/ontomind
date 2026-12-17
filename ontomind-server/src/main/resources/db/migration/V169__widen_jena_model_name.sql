-- jena_model_name 存的是实例命名图 graph_uri（覆盖/清空时带 __v<时间戳> 指纹），与 tm_ontology_instance.graph_uri 同宽 500。
-- 历史版本在多次覆盖后把多个指纹叠加进 graph_uri，超过 VARCHAR(200) 导致装载成功后保存任务失败；
-- 新代码已改为「剥掉旧指纹 + 单层新指纹」，这里加宽兜底存量长值与长实例名。
ALTER TABLE tm_instantiation_task ALTER COLUMN jena_model_name TYPE VARCHAR(500);
