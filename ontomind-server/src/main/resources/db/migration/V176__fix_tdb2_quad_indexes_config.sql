-- V176: 修正 tdb2.quad-indexes 存量非法值
-- 背景：Jena TDB2 的 QuadTable 只支持 4 或 6 个 quad 索引（TDB2StorageBuilder.buildQuadTable 硬校验），
-- 之前默认值与页面选项允许 1/2/3/5 个，新建租户把非法集合写进 tdb.cfg 后打开数据集即抛
-- "Wrong number of quad table indexes"，表现为「添加租户」500。
-- 这里把存量非 4/6 个的配置统一改为默认 4 个；运行时代码也会对非法值兜底回退默认，
-- 但页面展示/再次保存仍需要合法值。
UPDATE tm_system_config
SET config_value = 'GSPO,GPOS,GOSP,SPOG',
    updated_at   = now()
WHERE config_key = 'tdb2.quad-indexes'
  AND config_value IS NOT NULL
  AND cardinality(regexp_split_to_array(regexp_replace(config_value, '\s', '', 'g'), ',')) NOT IN (4, 6);
