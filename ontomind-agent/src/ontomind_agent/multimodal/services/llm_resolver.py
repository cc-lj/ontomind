"""LLM 解析器 — 根据 model_key 解析为 ChatOpenAI 实例（带 TTL 缓存 + 连接池复用）"""
import time
import asyncio
import httpx
from typing import Optional


def _strip_api_suffix(url: str) -> str:
    """去掉末尾的 /chat/completions 或 /responses 接口后缀，统一归一到 OpenAI 兼容 base URL"""
    for suffix in ("/chat/completions", "/responses"):
        if url.endswith(suffix):
            return url[: -len(suffix)]
    return url


def _ssl_client_kwargs(ignore_ssl_errors: bool) -> dict:
    """返回关闭 SSL 证书校验所需的 ChatOpenAI http_client 参数（自签名/私有证书场景）"""
    if ignore_ssl_errors:
        return {
            "http_client": httpx.Client(verify=False),
            "http_async_client": httpx.AsyncClient(verify=False),
        }
    return {}


# 模块级连接池复用，避免每次 resolve_llm 新建 TCP 连接
_http_client: Optional[httpx.AsyncClient] = None
_client_lock = asyncio.Lock()


async def _get_http_client() -> httpx.AsyncClient:
    """获取模块级复用的 httpx.AsyncClient（懒初始化 + 线程安全）"""
    global _http_client
    if _http_client is None or _http_client.is_closed:
        async with _client_lock:
            if _http_client is None or _http_client.is_closed:
                _http_client = httpx.AsyncClient(
                    timeout=httpx.Timeout(30),
                    headers={"Content-Type": "application/json"},
                )
    return _http_client


# TTL 缓存：缓存 provider 配置和模型配置（60s TTL）
_cache: dict[str, tuple[float, any]] = {}
CACHE_TTL = 60  # 秒


def _cache_get(key: str):
    entry = _cache.get(key)
    if entry and time.monotonic() - entry[0] < CACHE_TTL:
        return entry[1]
    return None


def _cache_set(key: str, value):
    _cache[key] = (time.monotonic(), value)


async def _fetch_provider_config(client: httpx.AsyncClient, server_api_url: str, provider_id: str) -> dict:
    """从 Java 后端获取 provider 配置（带缓存）"""
    cache_key = f"provider:{provider_id}"
    cached = _cache_get(cache_key)
    if cached:
        return cached

    resp = await client.get(f"{server_api_url}/model-providers/{provider_id}")
    resp.raise_for_status()
    body = resp.json()
    provider = body.get("data", body)
    _cache_set(cache_key, provider)
    return provider


async def _fetch_model_config(client: httpx.AsyncClient, server_api_url: str, provider_id: str, model_id: str) -> dict | None:
    """从 Java 后端获取模型配置（带缓存）"""
    cache_key = f"model:{provider_id}:{model_id}"
    cached = _cache_get(cache_key)
    if cached is not None:
        return cached

    resp = await client.get(f"{server_api_url}/model-providers/{provider_id}/models")
    resp.raise_for_status()
    body = resp.json()
    models = body.get("data", body)
    model_config = next((m for m in models if m.get("modelId") == model_id), None)
    _cache_set(cache_key, model_config)
    return model_config


async def resolve_llm(model_key: str, server_api_url: str):
    """解析 model_key (providerId::modelId 或纯模型名) → ChatOpenAI 实例"""
    from langchain_openai import ChatOpenAI

    if "::" not in model_key:
        # 纯模型名，直接返回（无 provider 配置）
        return ChatOpenAI(model=model_key, temperature=0.7)

    provider_id, model_id = model_key.split("::", 1)
    client = await _get_http_client()

    provider = await _fetch_provider_config(client, server_api_url, provider_id)
    api_url = provider.get("apiUrl", "")
    api_key = provider.get("apiKey", "")
    auth_scheme = provider.get("authScheme", "BEARER")
    ignore_ssl_errors = bool(provider.get("ignoreSslErrors", False))

    model_config = await _fetch_model_config(client, server_api_url, provider_id, model_id)
    max_tokens = model_config.get("maxTokens") if model_config else None
    temperature = float(model_config.get("temperature", 0.7)) if model_config else 0.7

    kwargs = dict(
        model=model_id,
        api_key=api_key,
        base_url=_strip_api_suffix(api_url),
        temperature=temperature,
    )
    if max_tokens is not None:
        kwargs["max_tokens"] = max_tokens
    if str(auth_scheme).upper() == "RAW":
        # 私有化部署模型：Authorization 不带 Bearer 前缀，直接放原始 key
        kwargs["default_headers"] = {"Authorization": api_key}
    kwargs.update(_ssl_client_kwargs(ignore_ssl_errors))
    return ChatOpenAI(**kwargs)


async def resolve_llm_config(model_key: str, server_api_url: str) -> dict:
    """解析 model_key 并返回可序列化的配置字典（用于跨节点传递）。

    返回 dict 包含 model, api_key, base_url, max_tokens 等字段。
    """
    if "::" not in model_key:
        return {"model": model_key, "api_key": None, "base_url": None, "max_tokens": None}

    provider_id, model_id = model_key.split("::", 1)
    client = await _get_http_client()

    provider = await _fetch_provider_config(client, server_api_url, provider_id)
    api_url = provider.get("apiUrl", "")
    api_key = provider.get("apiKey", "")
    auth_scheme = provider.get("authScheme", "BEARER")
    ignore_ssl_errors = bool(provider.get("ignoreSslErrors", False))

    model_config = await _fetch_model_config(client, server_api_url, provider_id, model_id)
    max_tokens = model_config.get("maxTokens") if model_config else None
    temperature = float(model_config.get("temperature", 0.7)) if model_config else 0.7

    return {
        "model": model_id,
        "api_key": api_key,
        "base_url": _strip_api_suffix(api_url),
        "max_tokens": max_tokens,
        "temperature": temperature,
        "auth_scheme": auth_scheme,
        "ignore_ssl_errors": ignore_ssl_errors,
    }


def build_llm_from_config(config: dict):
    """从配置字典构建 ChatOpenAI 实例（用于 synthesize 节点从缓存恢复 LLM）"""
    from langchain_openai import ChatOpenAI

    kwargs = dict(
        model=config.get("model", ""),
        api_key=config.get("api_key"),
        base_url=config.get("base_url"),
        temperature=config.get("temperature", 0.7),
    )
    if config.get("max_tokens") is not None:
        kwargs["max_tokens"] = config["max_tokens"]
    if str(config.get("auth_scheme", "BEARER")).upper() == "RAW" and config.get("api_key"):
        kwargs["default_headers"] = {"Authorization": config["api_key"]}
    kwargs.update(_ssl_client_kwargs(bool(config.get("ignore_ssl_errors", False))))
    return ChatOpenAI(**kwargs)
