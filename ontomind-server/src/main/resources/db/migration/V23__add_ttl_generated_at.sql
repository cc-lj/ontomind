-- V23: 补充 tm_ontology 表的 TTL 文件生成时间列
ALTER TABLE tm_ontology ADD COLUMN IF NOT EXISTS ttl_generated_at TIMESTAMP;
