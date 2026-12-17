"""统一 Redis 客户端工厂（单机 from_url / k8s Sentinel master_for 双模）。

契约见 docs/DEPLOY.md §2：设了 REDIS_SENTINELS + REDIS_MASTER_NAME → Sentinel.master_for
主从自动发现；没设 → 退回 from_url(REDIS_URL)，单机 compose 行为不变。
"""
from __future__ import annotations

from typing import List, Optional, Tuple
from urllib.parse import urlparse

from src.ontomind_agent.config import Settings, get_settings
from src.ontomind_agent.utils.logger import logger


def _sentinel_endpoints(config: Settings) -> Optional[List[Tuple[str, int]]]:
    """解析 REDIS_SENTINELS（逗号分隔 host:port）→ [(host, port)]；未配置返回 None。"""
    raw = getattr(config, "redis_sentinels", "")
    master_name = getattr(config, "redis_master_name", "")
    if not raw or not master_name:
        return None
    endpoints: List[Tuple[str, int]] = []
    for item in raw.split(","):
        item = item.strip()
        if not item:
            continue
        host, _, port = item.rpartition(":")
        try:
            endpoints.append((host, int(port)))
        except ValueError:
            logger.warning(f"忽略非法 REDIS_SENTINELS 项: {item}")
    return endpoints or None


def _connection_kwargs(config: Settings) -> dict:
    """从 redis_url 抠出密码/库号，复用给 Sentinel 的 master_for。

    密码优先取独立的 redis_password（compose 单独注入 REDIS_PASSWORD，不再拼进 URL，
    避免密码含 @/: 等特殊字符破坏 URL 解析）；未设时回退 URL 内嵌密码，兼容旧式
    redis://:pass@host。
    """
    url = urlparse(config.redis_url)
    kw: dict = {"db": 0, "decode_responses": True, "encoding": "utf-8"}
    password = getattr(config, "redis_password", "") or url.password or url.username
    if password:
        kw["password"] = password
    path = (url.path or "").strip("/")
    if path.isdigit():
        kw["db"] = int(path)
    return kw


def get_sync_redis(config: Optional[Settings] = None):
    """同步客户端。k8s 走 Sentinel master_for，单机走 from_url。"""
    import redis

    config = config or get_settings()
    kw = _connection_kwargs(config)
    eps = _sentinel_endpoints(config)
    if eps:
        from redis.sentinel import Sentinel

        sentinel = Sentinel(eps, socket_timeout=1, socket_connect_timeout=1)
        return sentinel.master_for(config.redis_master_name, **kw)
    return redis.from_url(
        config.redis_url,
        **kw,
        socket_timeout=1,
        socket_connect_timeout=1,
    )


def get_async_redis(config: Optional[Settings] = None):
    """异步客户端。k8s 走 Sentinel master_for，单机走 from_url。"""
    import redis.asyncio as aioredis

    config = config or get_settings()
    kw = _connection_kwargs(config)
    eps = _sentinel_endpoints(config)
    if eps:
        from redis.asyncio.sentinel import Sentinel

        sentinel = Sentinel(eps, socket_timeout=1, socket_connect_timeout=1)
        return sentinel.master_for(config.redis_master_name, **kw)
    return aioredis.from_url(config.redis_url, **kw)
