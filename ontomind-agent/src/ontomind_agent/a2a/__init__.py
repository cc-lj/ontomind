"""
OntoMind A2A Protocol Adapter

Agent-to-Agent 协议接入层：
- 服务端暴露: Agent Card 发布 + JSON-RPC 2.0 + SSE 流式
- 客户端接入: 远程 Agent 发现 → 认证 → 调用
- 底层统一: 发现 → 认证 → 通信 (HTTP + JSON-RPC 2.0 + SSE)
"""
