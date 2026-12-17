-- =============================================================
-- OntoMind Polaris 元数据持久化 - 独立库初始化
-- 用途：给 Apache Polaris 的 relational-jdbc 持久化提供独立库，
--       与 ontomind 业务库隔离。Polaris 首次启动会自动在库内
--       建 polaris_schema 及 entities/grant_records 等表（无需手工建表）。
-- 执行（幂等，可重复执行）:
--   docker exec -i ontomind-postgres psql -U ontomind < init-polaris-db.sql
-- 说明：CREATE DATABASE 无 IF NOT EXISTS，用 \gexec 实现幂等建库。
-- =============================================================

SELECT 'CREATE DATABASE polaris'
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'polaris')
\gexec
