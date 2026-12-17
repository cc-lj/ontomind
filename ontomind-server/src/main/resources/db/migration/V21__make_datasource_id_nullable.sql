-- V21: 允许实例化任务的数据源为空（允许仅基于TTL本体实例化，不连接数据库）
ALTER TABLE tm_instantiation_task ALTER COLUMN datasource_id DROP NOT NULL;
