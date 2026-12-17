-- V168: 外部 MCP 服务「透传调用方身份」开关。
-- 背景：网关按主体做工具级 IAM 后转发，但上游 MCP（如平台自带 ontomind-mcp）回调
-- ontomind-server REST 时默认拿不到调用方身份，IAM 按匿名 fail-closed → /datasources 403，
-- 目录类工具只能看到 Polaris 侧数据。
-- 该开关仅对可信的**内部** MCP 开启：开启后网关把入站的
-- X-Ontomind-Session-Token / X-Ontomind-User 透传给上游。
-- ⚠️ 对第三方 MCP 开启等于把用户凭据交给它（可绕过网关工具级 IAM 直连平台），默认关闭。
ALTER TABLE tm_mcp_server
    ADD COLUMN IF NOT EXISTS forward_identity BOOLEAN NOT NULL DEFAULT FALSE;

COMMENT ON COLUMN tm_mcp_server.forward_identity IS
    '是否把调用方身份头透传给上游 MCP（仅可信内部服务开启；第三方开启等于交出用户凭据）';
