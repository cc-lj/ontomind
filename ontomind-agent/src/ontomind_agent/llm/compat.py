"""
OpenAI SDK 驱动的 litellm 兼容层。
替换 litellm（含 100+ 厂商 SDK，~5GB），仅依赖 openai SDK（~5MB）。
所有目标厂商（OpenAI/DeepSeek/Zhipu/Qwen/MiniMax/Kimi/自定义）都是 OpenAI 兼容 API，
通过 api_base 区分，不需要厂商专用 SDK。

用法：把 `import litellm` 替换为 `from src.ontomind_agent.llm.compat import litellm`
"""

import httpx
from openai import AsyncOpenAI, BadRequestError as OpenAIBadRequestError


# litellm 风格的路由前缀（全部小写）。只有这些前缀需要剥掉（openai/gpt-4o → gpt-4o）；
# 模型名自身含 "/" 的（如 BAAI/bge-m3、Qwen/Qwen3_nothink、OpenAI/GPT-OSS-120B，网关要求全名）应原样透传，
# 不能无脑 split("/")[1] 剥掉——否则 BAAI/bge-m3 会被剥成 bge-m3，触发网关 403（team_model_access_denied）。
_PROVIDER_ROUTING_PREFIXES = (
    "openai/", "deepseek/", "qwen/", "zhipu/", "minimax/", "kimi/",
)


def _strip_model_prefix(model: str) -> str:
    """剥掉 litellm 路由前缀，但保留模型名自身的 '/'。"""
    m = (model or "").strip()
    if "/" in m:
        lower = m.lower()
        for prefix in _PROVIDER_ROUTING_PREFIXES:
            if lower.startswith(prefix):
                return m[len(prefix):]
    return m


async def _acompletion(**kwargs):
    """兼容 litellm.acompletion 调用签名"""
    model = kwargs.pop("model", "")
    api_key = kwargs.pop("api_key", "sk-placeholder")
    api_base_val = kwargs.pop("api_base", None)
    base_url_val = kwargs.pop("base_url", None)
    api_base = api_base_val or base_url_val
    # SSL 证书校验开关：ssl_verify=False 时关闭（忽略 https 证书校验，自签名/私有证书场景）
    ssl_verify = kwargs.pop("ssl_verify", True)
    verify_ssl = ssl_verify if isinstance(ssl_verify, bool) else str(ssl_verify).lower() not in ("false", "0", "no")
    # 归一化：去掉末尾 /chat/completions、/responses、/embeddings 接口后缀，统一到 OpenAI 兼容 base URL（SDK 会自行拼接 /chat/completions）
    # 补 /embeddings：embedding 供应商的 apiUrl 常写死 /v4/embeddings，被误当 chat base 时 SDK 会拼成 /v4/embeddings/chat/completions → 404
    for _suffix in ("/chat/completions", "/responses", "/embeddings"):
        if api_base and api_base.rstrip("/").endswith(_suffix):
            api_base = api_base.rstrip("/")[: -len(_suffix)]
            break
    # 认证方式：bearer（默认，Authorization: Bearer {key}）/ raw（Authorization: {key}，私有化部署模型常用）
    auth_scheme = kwargs.pop("auth_scheme", "bearer")

    # 去掉 litellm 路由前缀（openai/gpt-4o → gpt-4o），保留模型名自身的 "/"
    model = _strip_model_prefix(model)

    # 标准 OpenAI API 参数
    chat_kwargs = {
        "model": model,
        "messages": kwargs.pop("messages", []),
    }

    for key in ("temperature", "max_tokens", "stream", "top_p",
                 "frequency_penalty", "presence_penalty", "stop", "n"):
        if key in kwargs:
            chat_kwargs[key] = kwargs.pop(key)

    timeout = kwargs.pop("timeout", 60)

    # 未识别的参数放入 extra_body（兼容自定义参数）
    if kwargs:
        chat_kwargs["extra_body"] = kwargs

    client_kwargs = dict(base_url=api_base, api_key=api_key, timeout=timeout, max_retries=0)
    if not verify_ssl:
        # 忽略 https 证书校验（自签名/私有证书）；http2=False 避免 httpx 对 verify=False 与 HTTP/2 冲突的告警
        client_kwargs["http_client"] = httpx.AsyncClient(verify=False, http2=False)
    if str(auth_scheme).lower() == "raw":
        # OpenAI SDK 会默认加 Authorization: Bearer {key}；通过 default_headers 覆盖为原始 key（不带 Bearer）
        client_kwargs["default_headers"] = {"Authorization": api_key}
    client = AsyncOpenAI(**client_kwargs)
    return await client.chat.completions.create(**chat_kwargs)


async def _aembedding(**kwargs):
    """兼容 litellm.aembedding 调用签名（OpenAI 兼容 /embeddings 接口，供向量检索用）"""
    model = kwargs.pop("model", "")
    api_key = kwargs.pop("api_key", "sk-placeholder")
    api_base_val = kwargs.pop("api_base", None)
    base_url_val = kwargs.pop("base_url", None)
    api_base = api_base_val or base_url_val
    ssl_verify = kwargs.pop("ssl_verify", True)
    verify_ssl = ssl_verify if isinstance(ssl_verify, bool) else str(ssl_verify).lower() not in ("false", "0", "no")
    for _suffix in ("/chat/completions", "/responses", "/embeddings"):
        if api_base and api_base.rstrip("/").endswith(_suffix):
            api_base = api_base.rstrip("/")[: -len(_suffix)]
            break
    auth_scheme = kwargs.pop("auth_scheme", "bearer")
    model = _strip_model_prefix(model)
    input_text = kwargs.pop("input", None)
    timeout = kwargs.pop("timeout", 60)

    client_kwargs = dict(base_url=api_base, api_key=api_key, timeout=timeout, max_retries=0)
    if not verify_ssl:
        client_kwargs["http_client"] = httpx.AsyncClient(verify=False, http2=False)
    if str(auth_scheme).lower() == "raw":
        client_kwargs["default_headers"] = {"Authorization": api_key}
    client = AsyncOpenAI(**client_kwargs)
    return await client.embeddings.create(model=model, input=input_text)


class _LitellmCompat:
    """兼容 litellm 模块的命名空间对象"""
    drop_params = False
    set_verbose = True
    BadRequestError = OpenAIBadRequestError
    acompletion = staticmethod(_acompletion)
    aembedding = staticmethod(_aembedding)


litellm = _LitellmCompat()
