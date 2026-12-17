-- 增量合并来源标注：记录生成该版本时参与合并的基线版本与增量版本 TTL，供版本列表「数据源」列展示。
ALTER TABLE tm_ontology ADD COLUMN IF NOT EXISTS merge_source VARCHAR(1000);
