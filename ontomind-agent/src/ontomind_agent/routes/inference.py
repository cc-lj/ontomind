"""
智能推理路由
提供 LLM 直接对话能力（SOP 生成、Skill 编译等纯 LLM 任务）
"""
import json
from typing import Optional
from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import StreamingResponse

from src.ontomind_agent.config import get_settings
from src.ontomind_agent.llm.gateway import LLMGateway
from src.ontomind_agent.services.server_client import ServerApiClient
from src.ontomind_agent.utils.logger import logger

router = APIRouter()


def _get_llm() -> LLMGateway:
    return LLMGateway(get_settings())


def _get_server_client() -> ServerApiClient:
    return ServerApiClient(get_settings())



def _provider_type_to_litellm_prefix(provider_type: str) -> str:
    """将 Java ProviderType 映射为 litellm 模型前缀

    注意：所有 OpenAI 兼容 API（DEEPSEEK、ZHIPU、CUSTOM）都使用 openai/ 前缀，
    通过 api_base 参数指定实际的 API 地址，确保用户配置的 URL 被正确使用。
    """
    mapping = {
        "DEEPSEEK": "openai/",  # DeepSeek API 是 OpenAI 兼容的，使用 openai/ 前缀确保 api_base 生效
        "QWEN": "openai/",      # 通义千问 API 也是 OpenAI 兼容的
        "OPENAI": "openai/",
        "ZHIPU": "openai/",     # 智谱 API 是 OpenAI 兼容的
        "CUSTOM": "openai/",
    }
    return mapping.get(provider_type.upper(), "openai/")



def _calculate_effective_max_tokens(
    model_key: str,
    configured_max_tokens: Optional[int],
    estimated_input_tokens: int,
    default_output_ratio: float = 0.8,
    min_output_tokens: int = 8192,
) -> int:
    """
    计算有效的 max_tokens。

    优先使用模型管理页面配置的 max_tokens，未配置时根据输入长度动态估算。
    不再使用硬编码的上下文/输出上限 —— 模型管理配置是唯一权威来源，
    若配置值超过 API 实际能力，由 LLM API 返回错误。
    """
    # 确定基准值：模型管理配置优先
    if configured_max_tokens is not None:
        base_max_tokens = configured_max_tokens
        logger.info(f"模型配置 max_tokens: {configured_max_tokens}")
    else:
        # 未配置时，按输入长度的比例估算（给 80% 的输出空间）
        base_max_tokens = max(min_output_tokens, int(estimated_input_tokens * default_output_ratio))
        logger.info(f"模型未配置 max_tokens，动态估算: {base_max_tokens} (输入约 {estimated_input_tokens} tokens)")

    return base_max_tokens


async def _resolve_llm_params(provider_id: str, model_id: str, client: ServerApiClient) -> dict:
    """根据 provider_id + model_id 解析 LLM 调用参数 (model, api_key, api_base, max_tokens, temperature)"""
    config = get_settings()

    if provider_id and model_id:
        try:
            provider = await client.get_model_provider(provider_id)
            provider_type = provider.get("type", "CUSTOM")
            api_url = provider.get("apiUrl", "").rstrip("/")
            api_key = provider.get("apiKey", "")

            # 调试日志：打印获取到的 provider 配置
            logger.info(f"获取到 provider 配置: id={provider_id}, type={provider_type}, apiUrl={api_url}, apiKey={'***' + api_key[-4:] if len(api_key) > 4 else '(empty)'}")

            # 智能处理 api_url：去掉末尾的 /chat/completions 或 /responses，保留版本号
            api_url_cleaned = api_url.rstrip("/")
            for _suffix in ("/chat/completions", "/responses", "/embeddings"):
                if api_url_cleaned.endswith(_suffix):
                    api_url_cleaned = api_url_cleaned[:-len(_suffix)]
                    break
            api_base = api_url_cleaned if api_url_cleaned else None

            litellm_model = _provider_type_to_litellm_prefix(provider_type) + model_id

            # 从模型配置中读取 max_tokens / temperature / 思考开关 / 思考强度（始终以模型管理页面配置为准）
            max_tokens = None
            temperature = None
            thinking_enabled = None
            reasoning_effort = None
            model_config = await client.get_model_config(provider_id, model_id)
            if model_config:
                if model_config.get("maxTokens"):
                    max_tokens = int(model_config["maxTokens"])
                    logger.info(f"从模型配置读取 max_tokens={max_tokens}: provider={provider.get('name')}, model={model_id}")
                if model_config.get("temperature") is not None:
                    temperature = float(model_config["temperature"])
                    logger.info(f"从模型配置读取 temperature={temperature}: provider={provider.get('name')}, model={model_id}")
                if model_config.get("thinkingEnabled") is not None:
                    thinking_enabled = bool(model_config["thinkingEnabled"])
                if model_config.get("reasoningEffort"):
                    reasoning_effort = str(model_config["reasoningEffort"]).strip()
                    logger.info(f"从模型配置读取 reasoning_effort={reasoning_effort}: provider={provider.get('name')}, model={model_id}")

            logger.info(f"解析模型: provider={provider.get('name')}, type={provider_type}, model={litellm_model}, base={api_base}, max_tokens={max_tokens}, temperature={temperature}, thinking={thinking_enabled}, effort={reasoning_effort}")
            return {"model": litellm_model, "api_key": api_key, "api_base": api_base, "max_tokens": max_tokens, "temperature": temperature,
                    "thinking_enabled": thinking_enabled, "reasoning_effort": reasoning_effort,
                    "provider_type": provider_type,
                    "auth_scheme": provider.get("authScheme", "BEARER"),
                    "ssl_verify": not bool(provider.get("ignoreSslErrors", False))}
        except Exception as e:
            logger.error(f"获取 provider 配置失败: provider_id={provider_id}, model_id={model_id}, error={e}", exc_info=True)
            # 回退到默认配置，但记录详细错误日志便于排查
            logger.warning(f"回退到默认模型配置(deepseek)，原因: {str(e)}")

    # 回退到默认配置
    if not provider_id or not model_id:
        logger.warning(f"provider_id={provider_id} 或 model_id={model_id} 为空，回退到默认模型配置(deepseek)")
    default_api_key = config.deepseek_api_key
    if not default_api_key:
        logger.error("默认模型 API Key (DEEPSEEK_API_KEY) 未配置，LLM调用将失败")
    return {"model": config.deepseek_model, "api_key": default_api_key, "api_base": None, "max_tokens": None, "temperature": None,
            "thinking_enabled": None, "reasoning_effort": None,
            "provider_type": "DEEPSEEK",
            "auth_scheme": "BEARER", "ssl_verify": True}


def _build_thinking_kwargs(provider_type: Optional[str], thinking_enabled: Optional[bool],
                           reasoning_effort: Optional[str]) -> dict:
    """按供应商最新能力构建思考开关/强度透传参数。

    DeepSeek：thinking:{type:disabled/enabled} + reasoning_effort；
    Qwen：enable_thinking:false + reasoning_effort；
    GLM/Kimi：思考常开无法关闭，仅 reasoning_effort；
    OPENAI：仅 reasoning_effort；
    CUSTOM/其他：OpenAI 兼容透传（thinking + reasoning_effort）。
    compat 层会把未识别参数并入 extra_body 平铺到请求体顶层。
    """
    ptype = (provider_type or "CUSTOM").upper()
    enabled = thinking_enabled is not False
    has_effort = bool(reasoning_effort and reasoning_effort.strip())
    kwargs = {}
    if ptype == "DEEPSEEK":
        if not enabled:
            kwargs["thinking"] = {"type": "disabled"}
        elif has_effort:
            kwargs["thinking"] = {"type": "enabled"}
            kwargs["reasoning_effort"] = reasoning_effort.strip()
    elif ptype == "QWEN":
        if not enabled:
            kwargs["enable_thinking"] = False
        elif has_effort:
            kwargs["reasoning_effort"] = reasoning_effort.strip()
    elif ptype in ("ZHIPU", "KIMI"):
        if has_effort:
            kwargs["reasoning_effort"] = reasoning_effort.strip()
    elif ptype == "OPENAI":
        if has_effort:
            kwargs["reasoning_effort"] = reasoning_effort.strip()
    else:  # CUSTOM / OLLAMA / 未识别
        if not enabled:
            kwargs["thinking"] = {"type": "disabled"}
        elif has_effort:
            kwargs["thinking"] = {"type": "enabled"}
            kwargs["reasoning_effort"] = reasoning_effort.strip()
    return kwargs


# ============================================================
# 直接 LLM 对话端点（绕过 LangGraph KBQA agent，适用于 SOP 生成、Skill 编译等纯 LLM 任务）
# ============================================================


@router.post("/chat/stream")
async def chat_stream(request: Request):
    """
    直接 LLM 流式对话端点（SSE）
    不经过 LangGraph KBQA agent，适用于：
    - SOP 业务流程生成
    - SKILL.md 编译
    - 其他不需要知识库的纯 LLM 任务

    请求体: { "query": "prompt...", "model": "providerId::modelId" }
    SSE 事件: token → 流式内容, done → 完成
    """
    try:
        raw_body = await request.body()
        if not raw_body:
            raise HTTPException(status_code=400, detail="请求 body 为空")
        body_data = json.loads(raw_body)
    except json.JSONDecodeError as e:
        raise HTTPException(status_code=400, detail=f"JSON 解析失败: {str(e)}")

    query = body_data.get("query", "").strip()
    model_key = body_data.get("model", "").strip()

    if not query:
        raise HTTPException(status_code=400, detail="query 参数不能为空")

    logger.info(f"直接对话流式请求: model_key={model_key}, query_len={len(query)}")

    # 解析模型参数
    provider_id = ""
    model_id = ""
    if "::" in model_key:
        provider_id, model_id = model_key.split("::", 1)

    settings = get_settings()
    client = ServerApiClient(settings)

    try:
        llm_params = await _resolve_llm_params(provider_id, model_id, client)
    except Exception as e:
        logger.error(f"解析 LLM 参数失败: {e}", exc_info=True)
        raise HTTPException(status_code=500, detail=f"获取AI模型配置失败: {str(e)}")

    model_name = llm_params["model"]
    api_key = llm_params.get("api_key", "")
    if not api_key:
        raise HTTPException(status_code=500, detail="AI模型API Key未配置")

    configured_max_tokens = llm_params.get("max_tokens")
    temperature = llm_params.get("temperature")

    # 当模型管理页面未配置 maxTokens 时，根据输入长度动态计算合理的输出空间
    # 避免模型 API 默认值过小（如 4096）导致长规则列表被截断
    estimated_input_tokens = len(query) // 2  # 粗略估算：中文约 2 字符/token
    max_tokens = _calculate_effective_max_tokens(
        model_key,
        configured_max_tokens=configured_max_tokens,
        estimated_input_tokens=estimated_input_tokens,
        min_output_tokens=16384,  # SOP/SKILL 生成可能包含大量规则，需要较大输出空间
    )

    logger.info(f"直接对话流式调用: model={model_name}, api_base={llm_params.get('api_base')}, max_tokens={max_tokens} (configured={configured_max_tokens}, estimated_input={estimated_input_tokens})")

    async def generate():
        full_text = ""
        try:
            from src.ontomind_agent.llm.gateway import stream_with_heartbeat
            llm = _get_llm()
            raw_stream = llm.chat_stream(
                model=model_name,
                prompt=query,
                temperature=temperature,
                max_tokens=max_tokens,
                api_key=api_key,
                api_base=llm_params.get("api_base"),
                auth_scheme=llm_params.get("auth_scheme"),
                ssl_verify=llm_params.get("ssl_verify", True),
                **_build_thinking_kwargs(llm_params.get("provider_type"), llm_params.get("thinking_enabled"), llm_params.get("reasoning_effort")),
            )
            async for content in stream_with_heartbeat(raw_stream):
                if content.startswith(": "):
                    yield content  # SSE 心跳注释
                else:
                    full_text += content
                    yield f"data: {json.dumps({'type': 'token', 'content': content}, ensure_ascii=False)}\n\n"

            logger.info(f"直接对话流式完成: total_len={len(full_text)}")
            yield f"data: {json.dumps({'type': 'done', 'length': len(full_text)}, ensure_ascii=False)}\n\n"

        except Exception as e:
            logger.error(f"直接对话流式调用失败: model={model_name}, error={e}", exc_info=True)
            error_msg = str(e)
            if "timeout" in error_msg.lower():
                error_msg = f"大模型响应超时: {error_msg}"
            elif "api_key" in error_msg.lower() or "auth" in error_msg.lower():
                error_msg = "AI模型API密钥无效，请检查模型配置"
            yield f"data: {json.dumps({'type': 'error', 'message': error_msg}, ensure_ascii=False)}\n\n"

    return StreamingResponse(
        generate(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
        },
    )


@router.post("/chat")
async def chat(request: Request):
    """
    直接 LLM 非流式对话端点
    不经过 LangGraph KBQA agent，适用于不需要知识库的纯 LLM 任务

    请求体: { "query": "prompt...", "model": "providerId::modelId" }
    返回: { "answer": "...", "success": true }
    """
    try:
        raw_body = await request.body()
        if not raw_body:
            raise HTTPException(status_code=400, detail="请求 body 为空")
        body_data = json.loads(raw_body)
    except json.JSONDecodeError as e:
        raise HTTPException(status_code=400, detail=f"JSON 解析失败: {str(e)}")

    query = body_data.get("query", "").strip()
    model_key = body_data.get("model", "").strip()

    if not query:
        raise HTTPException(status_code=400, detail="query 参数不能为空")

    logger.info(f"直接对话请求: model_key={model_key}, query_len={len(query)}")

    provider_id = ""
    model_id = ""
    if "::" in model_key:
        provider_id, model_id = model_key.split("::", 1)

    settings = get_settings()
    client = ServerApiClient(settings)

    try:
        llm_params = await _resolve_llm_params(provider_id, model_id, client)
    except Exception as e:
        logger.error(f"解析 LLM 参数失败: {e}", exc_info=True)
        raise HTTPException(status_code=500, detail=f"获取AI模型配置失败: {str(e)}")

    model_name = llm_params["model"]
    api_key = llm_params.get("api_key", "")
    if not api_key:
        raise HTTPException(status_code=500, detail="AI模型API Key未配置")

    configured_max_tokens = llm_params.get("max_tokens")
    temperature = llm_params.get("temperature")

    # 当模型管理页面未配置 maxTokens 时，根据输入长度动态计算合理的输出空间
    estimated_input_tokens = len(query) // 2
    max_tokens = _calculate_effective_max_tokens(
        model_key,
        configured_max_tokens=configured_max_tokens,
        estimated_input_tokens=estimated_input_tokens,
        min_output_tokens=16384,
    )

    try:
        llm = _get_llm()
        answer = await llm.chat(
            model=model_name,
            prompt=query,
            temperature=temperature,
            max_tokens=max_tokens,
            api_key=api_key,
            api_base=llm_params.get("api_base"),
            auth_scheme=llm_params.get("auth_scheme"),
            ssl_verify=llm_params.get("ssl_verify", True),
            **_build_thinking_kwargs(llm_params.get("provider_type"), llm_params.get("thinking_enabled"), llm_params.get("reasoning_effort")),
        )
        logger.info(f"直接对话完成: answer_len={len(answer) if answer else 0}, max_tokens={max_tokens}")
        return {"answer": answer or "", "success": True}
    except Exception as e:
        logger.error(f"直接对话调用失败: model={model_name}, error={e}", exc_info=True)
        raise HTTPException(status_code=502, detail=f"大模型调用失败: {str(e)[:200]}")


