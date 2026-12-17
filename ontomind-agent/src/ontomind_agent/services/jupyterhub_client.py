"""JupyterHub 客户端 — 供 notebook chat/git 对外服务 façade 使用。

外部 ontonb_ token → username 后，经这里：
  1. ensure_server(username)     用 Hub service token（admin）确保用户单用户容器已启动（幂等 spawn）
  2. get_user_token(username)     用 service token mint 一个每用户 API token（缓存）
  3. proxy(...)                  用该用户 token 代理请求到 {hub}/user/{username}{path}，流式透传

Hub 地址：{jupyterhub_api_url}（bind_url，如 http://ontomind-jupyterhub:8000/jupyter）。
Hub REST 前缀 {base}/hub/api/...，用户服务器代理 {base}/user/{username}/...
"""
import asyncio
import os
import time
from typing import Any, AsyncIterator, Optional
from urllib.parse import quote

import httpx

from src.ontomind_agent.config import Settings
from src.ontomind_agent.utils.logger import logger


def _ensure_server_timeout_seconds() -> float:
    """ensure_server 就绪等待上限。

    与 JupyterHub 的 Spawner.start_timeout 配套（默认 300s）：Hub 端允许慢启动后，
    agent 侧若仍只等 150s 会先超时，后续 proxy 请求会误报 503。可用环境变量覆盖。
    """
    try:
        v = float(os.environ.get("JUPYTERHUB_ENSURE_SERVER_TIMEOUT_SECONDS", "300"))
    except (TypeError, ValueError):
        return 300.0
    return v if v > 0 else 300.0


class _ServerGone(RuntimeError):
    """上游单用户服务器 503（容器 OOM 被杀/消失），需强制重启后重试。"""


class JupyterHubClient:
    """JupyterHub REST + 用户服务器代理客户端"""

    def __init__(self, config: Settings):
        self.config = config
        self.base_url = config.jupyterhub_api_url.rstrip("/")
        self.service_token = config.jupyterhub_service_token
        self._client: Optional[httpx.AsyncClient] = None
        # username -> minted 用户 token 缓存（进程内，避免每请求 mint 一次）
        self._user_token_cache: dict[str, str] = {}

    async def _get_client(self) -> httpx.AsyncClient:
        if self._client is None:
            # 代理用户服务器时可能长时间无响应（chat 工具循环可达分钟级），超时放宽
            self._client = httpx.AsyncClient(timeout=httpx.Timeout(600.0, connect=30.0))
        return self._client

    async def close(self):
        if self._client:
            await self._client.aclose()
            self._client = None

    async def _hub_request(self, method: str, path: str, **kwargs) -> httpx.Response:
        """带 service token 调 Hub REST API。service token 未配置时直接 401。"""
        if not self.service_token:
            raise RuntimeError("JUPYTERHUB_SERVICE_TOKEN 未配置，无法访问 JupyterHub")
        client = await self._get_client()
        url = f"{self.base_url}{path}"
        headers = kwargs.pop("headers", {})
        headers["Authorization"] = f"Bearer {self.service_token}"
        resp = await client.request(method, url, headers=headers, **kwargs)
        logger.debug(f"Hub API: {method} {url} -> {resp.status_code}")
        return resp

    def _safe_username(self, username: str) -> str:
        return quote(username, safe="")

    async def ensure_server(self, username: str) -> None:
        """确保用户单用户服务器已启动（幂等）。

        POST /hub/api/users/{username}/server 触发 spawn；已运行则 400（already running），
        两种情况都视为成功。随后轮询用户状态直到 server 就绪（有界等待，超时不阻断，
        由后续 proxy 请求自行报 503）。
        """
        safe = self._safe_username(username)
        try:
            resp = await self._hub_request("POST", f"/hub/api/users/{safe}/server", json={})
            if resp.status_code >= 400 and resp.status_code != 400:
                logger.warning(f"ensure_server spawn 失败: {username} status={resp.status_code} body={resp.text[:200]}")
        except Exception as e:
            logger.warning(f"ensure_server 触发 spawn 异常: {username} {e}")

        # 有界就绪等待：JupyterHub spawn 较慢（Jupyter AI v3 扩展加载），
        # 默认最多等 ~300s（与 Hub start_timeout 配套，JUPYTERHUB_ENSURE_SERVER_TIMEOUT_SECONDS 可覆盖）；
        # 就绪后立刻返回，超时则交给 proxy 报错。
        deadline = time.monotonic() + _ensure_server_timeout_seconds()
        while time.monotonic() < deadline:
            try:
                resp = await self._hub_request("GET", f"/hub/api/users/{safe}")
                if resp.status_code == 200:
                    data = resp.json()
                    server = data.get("servers", {}).get("", {}) if isinstance(data, dict) else None
                    if server and server.get("ready"):
                        return
            except Exception as e:
                logger.debug(f"ensure_server 就绪探测异常: {e}")
            await asyncio.sleep(2.0)
        logger.warning(f"ensure_server 就绪等待超时: {username}")

    async def _force_restart(self, username: str) -> None:
        """单用户 server 实际已死（OOM 被杀/容器消失）但 Hub 状态仍陈旧报 running 时，
        强制重启：先 DELETE 停掉陈旧 server（同时清掉 CHP 代理路由），确认其确实停止后，
        再走 ensure_server 重新 spawn。不依赖 Hub 的 poll 时机，由 proxy 收到 503 时触发。
        """
        safe = self._safe_username(username)
        try:
            resp = await self._hub_request("DELETE", f"/hub/api/users/{safe}/server")
            logger.info(f"force_restart 停止陈旧 server: {username} status={resp.status_code}")
        except Exception as e:
            logger.warning(f"force_restart 停止陈旧 server 异常: {username} {e}")

        # 确认 server 确已停止（ready=False）再 spawn。不假设 DELETE 是否同步：若 Hub
        # 异步停止，这里轮询最多等 15s；若 server 本就已 stopped（Hub 已 poll 到容器消失、
        # DELETE 返回 400），此处首轮即满足，直接进入 spawn。stop 完成时 ready 必为 False。
        stop_deadline = time.monotonic() + 15.0
        while time.monotonic() < stop_deadline:
            try:
                resp = await self._hub_request("GET", f"/hub/api/users/{safe}")
                if resp.status_code == 200:
                    data = resp.json()
                    server = data.get("servers", {}).get("", {}) if isinstance(data, dict) else None
                    if not server or not server.get("ready"):
                        break
            except Exception as e:
                logger.debug(f"force_restart 停止确认探测异常: {e}")
            await asyncio.sleep(1.0)

        await self.ensure_server(username)

    async def get_user_token(self, username: str) -> str:
        """mint 一个每用户 API token（带缓存），用于代理请求到用户服务器。"""
        cached = self._user_token_cache.get(username)
        if cached:
            return cached
        safe = self._safe_username(username)
        resp = await self._hub_request(
            "POST",
            f"/hub/api/users/{safe}/tokens",
            json={
                "note": "ontomind-notebook-external-api",
                # 显式声明 scope：代理到 /user/{username}/... 需要该用户 server 访问权。
                # 不依赖 JupyterHub 默认 scope（不同版本默认集不一致），避免 mint 出的
                # token 缺 access:servers!user={name} 导致单用户服务器 403。
                "scopes": [f"access:servers!user={username}"],
            },
        )
        if resp.status_code >= 300:
            raise RuntimeError(f"mint 用户 token 失败: {username} status={resp.status_code} body={resp.text[:200]}")
        data = resp.json()
        token = (data.get("token") if isinstance(data, dict) else None) or ""
        if not token:
            raise RuntimeError(f"mint 用户 token 为空: {username}")
        self._user_token_cache[username] = token
        return token

    async def proxy(
        self,
        method: str,
        username: str,
        path: str,
        body: Optional[bytes] = None,
        headers: Optional[dict[str, str]] = None,
    ) -> httpx.Response:
        """代理请求到用户服务器（缓冲），返回 httpx.Response（git 等小体量 JSON 用）。

        503（CHP 上游不可达 = 单用户容器 OOM 被杀/消失）时强制重启后重试一次。
        """
        await self.ensure_server(username)
        user_token = await self.get_user_token(username)
        resp = await self._proxy_once(method, username, path, body, headers, user_token)
        if resp.status_code == 503:
            logger.warning(f"用户服务器 503（疑似 OOM 被杀），强制重启后重试: {username}")
            await self._force_restart(username)
            user_token = await self.get_user_token(username)
            resp = await self._proxy_once(method, username, path, body, headers, user_token)
        return resp

    async def _proxy_once(
        self,
        method: str,
        username: str,
        path: str,
        body: Optional[bytes],
        headers: Optional[dict[str, str]],
        user_token: str,
    ) -> httpx.Response:
        client = await self._get_client()
        url = self._user_url(username, path)
        req_headers = self._auth_headers(user_token, headers)
        resp = await client.request(method, url, content=body, headers=req_headers)
        logger.debug(f"JupyterHub proxy: {method} {url} -> {resp.status_code}")
        return resp

    async def proxy_stream(
        self,
        method: str,
        username: str,
        path: str,
        body: Optional[bytes] = None,
        headers: Optional[dict[str, str]] = None,
    ) -> AsyncIterator[bytes]:
        """流式代理到用户服务器，逐块透传字节（chat NDJSON 流式输出用）。

        首包 503（CHP 上游不可达 = 单用户容器 OOM 被杀/消失）时强制重启后重试一次；
        重试仍 503 则按 RuntimeError 交给路由层转成 error 事件。
        """
        await self.ensure_server(username)
        user_token = await self.get_user_token(username)
        try:
            async for chunk in self._stream_once(method, username, path, body, headers, user_token):
                yield chunk
        except _ServerGone:
            logger.warning(f"用户服务器流式 503（疑似 OOM 被杀），强制重启后重试: {username}")
            await self._force_restart(username)
            user_token = await self.get_user_token(username)
            async for chunk in self._stream_once(method, username, path, body, headers, user_token):
                yield chunk

    async def _stream_once(
        self,
        method: str,
        username: str,
        path: str,
        body: Optional[bytes],
        headers: Optional[dict[str, str]],
        user_token: str,
    ) -> AsyncIterator[bytes]:
        client = await self._get_client()
        url = self._user_url(username, path)
        req_headers = self._auth_headers(user_token, headers)
        async with client.stream(method, url, content=body, headers=req_headers) as resp:
            logger.debug(f"JupyterHub proxy stream: {method} {url} -> {resp.status_code}")
            if resp.status_code == 503:
                raise _ServerGone("单用户服务器不可用（OOM 重启后仍未就绪）")
            if resp.status_code >= 400:
                text = (await resp.aread()).decode(errors="replace")[:500]
                raise RuntimeError(f"上游用户服务器返回 {resp.status_code}: {text}")
            async for chunk in resp.aiter_bytes():
                yield chunk

    def _user_url(self, username: str, path: str) -> str:
        safe = self._safe_username(username)
        return f"{self.base_url}/user/{safe}{path}"

    def _auth_headers(self, user_token: str, extra: Optional[dict[str, str]]) -> dict[str, str]:
        headers = {"Authorization": f"Bearer {user_token}"}
        if extra:
            headers.update(extra)
        return headers

    def clear_token_cache(self, username: str) -> None:
        self._user_token_cache.pop(username, None)
