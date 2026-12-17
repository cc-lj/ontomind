"""
A2A Client — 远程 Agent 调用客户端

用于 OntoMind 作为 A2A 客户端接入远程 Agent：
1. 发现: 拉取对方 Agent Card
2. 认证: 按 securitySchemes 提供凭据
3. 通信: JSON-RPC 2.0 over HTTP + SSE
"""
import asyncio
import json
from typing import Optional, AsyncGenerator

import httpx

from src.ontomind_agent.utils.logger import logger


class A2AClient:
    """A2A 远程 Agent 调用客户端"""

    def __init__(self, config: dict):
        """
        Args:
            config: 接入方配置 (a2a_config.yaml clients[] 中的一项)
            {
                "discovery": {"mode": "wellknown", "cardUrl": "https://..."},
                "auth": {"type": "bearer", "bearerToken": "..."},
                "policy": {"streaming": true, "timeoutMs": 30000},
            }
        """
        self.config = config
        self._card: Optional[dict] = None
        self._rpc_url: Optional[str] = None

    async def discover(self) -> dict:
        """发现远程 Agent：拉取并缓存 Agent Card"""
        discovery = self.config.get("discovery", {})
        mode = discovery.get("mode", "wellknown")

        if mode == "paste":
            self._card = discovery.get("cardJson", {})
        else:
            card_url = discovery.get("cardUrl", "")
            if not card_url.endswith("/.well-known/agent-card.json"):
                card_url = card_url.rstrip("/") + "/.well-known/agent-card.json"

            async with httpx.AsyncClient(timeout=10) as client:
                resp = await client.get(card_url)
                resp.raise_for_status()
                self._card = resp.json()

        # 提取 RPC URL
        base_url = self._card.get("url", "").rstrip("/")
        self._rpc_url = f"{base_url}/a2a/"

        logger.info(f"[A2AClient] Agent 发现成功: {self._card.get('name')}, rpc_url={self._rpc_url}")
        return self._card

    def get_skills(self) -> list[dict]:
        """获取远程 Agent 的 Skills 列表"""
        if not self._card:
            return []
        return self._card.get("skills", [])

    def get_security_schemes(self) -> dict:
        """获取远程 Agent 的安全方案"""
        if not self._card:
            return {}
        return self._card.get("securitySchemes", {})

    async def send_message(self, message: str, context_id: str = "") -> dict:
        """同步发送消息并等待结果"""
        body = self._build_request("tasks/send", {
            "message": message,
            "contextId": context_id,
        })
        return await self._call_jsonrpc(body)

    async def send_message_streaming(
        self, message: str, context_id: str = ""
    ) -> AsyncGenerator[dict, None]:
        """SSE 流式发送消息"""
        body = self._build_request("tasks/sendSubscribe", {
            "message": message,
            "contextId": context_id,
        })

        headers = self._build_headers()
        headers["Accept"] = "text/event-stream"

        async with httpx.AsyncClient(timeout=self._get_timeout()) as client:
            async with client.stream(
                "POST", self._rpc_url, json=body, headers=headers
            ) as resp:
                resp.raise_for_status()
                async for line in resp.aiter_lines():
                    if line.startswith("data: "):
                        try:
                            data = json.loads(line[6:])
                            yield data
                        except json.JSONDecodeError:
                            continue

    async def get_task(self, task_id: str) -> dict:
        """查询 Task 状态"""
        body = self._build_request("tasks/get", {"taskId": task_id})
        return await self._call_jsonrpc(body)

    async def cancel_task(self, task_id: str) -> dict:
        """取消 Task"""
        body = self._build_request("tasks/cancel", {"taskId": task_id})
        return await self._call_jsonrpc(body)

    async def list_tasks(self, context_id: str = "", limit: int = 20) -> dict:
        """列出 Tasks"""
        body = self._build_request("tasks/list", {
            "contextId": context_id,
            "limit": limit,
        })
        return await self._call_jsonrpc(body)

    # ── Internal ─────────────────────────────────────────

    def _build_request(self, method: str, params: dict) -> dict:
        import uuid
        return {
            "jsonrpc": "2.0",
            "method": method,
            "params": params,
            "id": str(uuid.uuid4())[:8],
        }

    def _build_headers(self) -> dict:
        auth = self.config.get("auth", {})
        headers = {"Content-Type": "application/json"}

        auth_type = auth.get("type", "")
        if auth_type == "bearer":
            token = auth.get("bearerToken", "")
            if token:
                # 支持环境变量引用 ${VAR}
                if token.startswith("${") and token.endswith("}"):
                    import os
                    var_name = token[2:-1]
                    token = os.environ.get(var_name, "")
                headers["Authorization"] = f"Bearer {token}"
        elif auth_type == "apiKey":
            key = auth.get("apiKey", "")
            if key.startswith("${") and key.endswith("}"):
                import os
                var_name = key[2:-1]
                key = os.environ.get(var_name, "")
            headers["X-API-Key"] = key

        return headers

    def _get_timeout(self) -> int:
        policy = self.config.get("policy", {})
        return (policy.get("timeoutMs", 30000) / 1000) + 5  # 额外 5s 缓冲

    async def _call_jsonrpc(self, body: dict) -> dict:
        headers = self._build_headers()
        async with httpx.AsyncClient(timeout=self._get_timeout()) as client:
            resp = await client.post(self._rpc_url, json=body, headers=headers)
            resp.raise_for_status()
            return resp.json()
