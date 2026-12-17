-- V67: 实例化流水线 TTL 引擎 Java 化
-- 知识服务用文件目录承载 original.ttl / uploaded.ttl / merged.ttl，
-- Java 化后改为 DB 字段承载：
--   original_ttl  -> 平台导出的本体 schema（fetchOntologyTtlForPipeline 写入）
--   uploaded_ttl  -> 用户上传 TTL（ttl_only 模式 uploadPipelineTtl 写入）
--   ttl_backup      -> 合并后的最终 TTL（mergePipelineTtl 写入，等价 merged.ttl）

ALTER TABLE tm_instantiation_task ADD COLUMN IF NOT EXISTS original_ttl TEXT;
ALTER TABLE tm_instantiation_task ADD COLUMN IF NOT EXISTS uploaded_ttl TEXT;
