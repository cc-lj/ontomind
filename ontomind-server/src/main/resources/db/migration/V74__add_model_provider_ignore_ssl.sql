-- V74: 模型供应商忽略 HTTPS 证书校验开关
-- 私有化部署的模型供应商常使用自签名证书或内部 CA，默认 JVM 信任库不含其根证书，
-- 导致测试连接/代理转发时报 "unable to find valid certification path"。
-- ignore_ssl_errors = true 时，后端对该供应商的 HTTPS 请求跳过证书与主机名校验。

ALTER TABLE tm_model_provider ADD COLUMN IF NOT EXISTS ignore_ssl_errors BOOLEAN DEFAULT FALSE;

COMMENT ON COLUMN tm_model_provider.ignore_ssl_errors IS '是否忽略 HTTPS 证书校验（私有化部署自签名证书用）';
