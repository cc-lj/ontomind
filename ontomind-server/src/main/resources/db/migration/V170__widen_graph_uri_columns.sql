-- 统一放宽所有镜像实例命名图 URI 的列，避免历史叠加指纹/长实例名在任一链路保存失败。
-- 注：新代码已改为「剥掉旧指纹 + 单层新指纹」（GraphUriUtil），这里主要兜底存量值与长租户/实例名。
ALTER TABLE tm_instantiation_task ALTER COLUMN jena_model_name TYPE VARCHAR(5000);
ALTER TABLE tm_ontology_instance ALTER COLUMN graph_uri TYPE VARCHAR(5000);
ALTER TABLE tm_shacl_shape ALTER COLUMN graph_uri TYPE VARCHAR(5000);
ALTER TABLE tm_shacl_violation ALTER COLUMN graph_uri TYPE VARCHAR(5000);
ALTER TABLE tm_decision ALTER COLUMN instance_graph_uri TYPE VARCHAR(5000);
ALTER TABLE tm_decision ALTER COLUMN decision_graph_uri TYPE VARCHAR(5000);
