"""LLM 模型解析 — 根据 providerId::modelId 获取 ChatOpenAI 实例"""
import time
import httpx
from langchain_openai import ChatOpenAI

from ..utils.logger import get_logger

logger = get_logger(__name__)

# LLM 配置缓存（TTL 5 分钟），避免每次 LLM 调用都重复查询 Java 后端
_llm_config_cache: dict[str, tuple[float, dict | None]] = {}
_LLM_CONFIG_CACHE_TTL = 300.0


def _ssl_client_kwargs(ignore_ssl_errors: bool) -> dict:
    """返回关闭 SSL 证书校验所需的 ChatOpenAI http_client 参数（自签名/私有证书场景）"""
    if ignore_ssl_errors:
        return {
            "http_client": httpx.Client(verify=False),
            "http_async_client": httpx.AsyncClient(verify=False),
        }
    return {}


async def _fetch_llm_config(model_key: str, server_api_url: str) -> dict | None:
    """从 Java 后端解析 providerId::modelId → {api_key, api_base, model, max_tokens}，带 TTL 缓存"""
    cache_key = f"{server_api_url}::{model_key}"
    entry = _llm_config_cache.get(cache_key)
    if entry and time.time() - entry[0] < _LLM_CONFIG_CACHE_TTL:
        logger.debug(f"命中 LLM 配置缓存: {model_key}")
        return entry[1]

    if "::" not in model_key:
        logger.warning(f"model_key 不含 '::'，直接作为模型名: {model_key}")
        return {"model": model_key, "api_key": "", "api_base": "", "max_tokens": 16384, "temperature": 0.7}

    provider_id, model_id = model_key.split("::", 1)

    async with httpx.AsyncClient(
        base_url=server_api_url, timeout=httpx.Timeout(30)
    ) as client:
        resp = await client.get(f"/model-providers/{provider_id}")
        resp.raise_for_status()
        body = resp.json()
        provider = body.get("data", body)
        api_url: str = provider.get("apiUrl", "")
        api_key: str = provider.get("apiKey", "")
        ignore_ssl_errors: bool = bool(provider.get("ignoreSslErrors", False))

        resp = await client.get(f"/model-providers/{provider_id}/models")
        resp.raise_for_status()
        body = resp.json()
        models = body.get("data", body)
        model_config = next(
            (m for m in models if m.get("modelId") == model_id), None
        )
        max_tokens = (
            model_config.get("maxTokens", 16384) if model_config else 16384
        )
        temperature = (
            float(model_config.get("temperature", 0.7)) if model_config else 0.7
        )

    api_base = api_url.removesuffix("/chat/completions").removesuffix("/responses")
    config = {
        "api_key": api_key,
        "api_base": api_base,
        "model": model_id,
        "max_tokens": max_tokens,
        "temperature": temperature,
        "ignore_ssl_errors": ignore_ssl_errors,
    }
    _llm_config_cache[cache_key] = (time.time(), config)
    # 清理过期条目
    now = time.time()
    expired = [k for k, v in _llm_config_cache.items() if now - v[0] > _LLM_CONFIG_CACHE_TTL * 5]
    for k in expired:
        del _llm_config_cache[k]
    return config


async def resolve_llm_params(model_key: str, server_api_url: str) -> dict | None:
    """解析 model_key → {api_key, api_base, model, max_tokens}

    供 QueryService 配置 LLM provider 使用。
    """
    try:
        return await _fetch_llm_config(model_key, server_api_url)
    except Exception as e:
        logger.warning(f"LLM 参数解析失败: {e}")
        return None


async def resolve_llm(model_key: str, server_api_url: str) -> ChatOpenAI:
    """解析 model_key (providerId::modelId) → ChatOpenAI 实例

    从 Java 后端获取供应商配置 (apiUrl/apiKey) 和模型配置 (maxTokens)。
    兼容 OpenAI / DeepSeek / Qwen 等所有兼容 OpenAI 协议的 API。
    """
    params = await _fetch_llm_config(model_key, server_api_url)

    if params is None:
        return ChatOpenAI(model=model_key, temperature=0.7)

    logger.info(
        f"LLM 解析: model={params['model']}, base_url={params['api_base']}"
    )

    return ChatOpenAI(
        model=params["model"],
        api_key=params["api_key"],
        base_url=params["api_base"],
        max_tokens=params["max_tokens"],
        temperature=params.get("temperature", 0.7),
        **_ssl_client_kwargs(bool(params.get("ignore_ssl_errors", False))),
    )
