"""
JSON-RPC 2.0 Method Router — A2A 协议方法路由分发

支持的 A2A JSON-RPC 方法:
  tasks/send          — 同步非流式调用
  tasks/sendSubscribe — SSE 流式调用
  tasks/resubscribe   — 断线重连
  tasks/get           — 查询单个 Task
  tasks/list          — 列出 Tasks
  tasks/cancel        — 取消 Task
"""
import asyncio
import json
import time
import uuid
from typing import Optional

from fastapi import Request
from fastapi.responses import StreamingResponse

from src.ontomind_agent.a2a.task_store import (
    TaskStatus,
    TERMINAL_STATES,
    get_task_store,
)
from src.ontomind_agent.a2a.stream_manager import get_stream_manager
from src.ontomind_agent.a2a.event_bridge import A2AEventBridge
from src.ontomind_agent.utils.logger import logger

# ── JSON-RPC 错误码 ──────────────────────────────────────

JSONRPC_ERRORS = {
    -32700: "Parse error",
    -32600: "Invalid Request",
    -32601: "Method not found",
    -32602: "Invalid params",
    -32603: "Internal error",
    -32001: "Task not found",
    -32002: "Task not cancelable",
    -32003: "Push notification not supported",
    -32004: "Unsupported operation",
}


def jsonrpc_error(request_id, code: int, message: str = None):
    return {
        "jsonrpc": "2.0",
        "id": request_id,
        "error": {
            "code": code,
            "message": message or JSONRPC_ERRORS.get(code, "Unknown error"),
        },
    }


def jsonrpc_result(request_id, result: dict):
    return {
        "jsonrpc": "2.0",
        "id": request_id,
        "result": result,
    }


# ── 消息解析 ────────────────────────────────────────────

def _extract_message(params: dict) -> str:
    """从 A2A 标准消息格式中提取文本内容

    支持两种格式：
    - 标准: {"message": {"parts": [{"type": "text", "text": "..."}]}}
    - 简写: {"message": "纯文本"}
    """
    msg = params.get("message", "")
    if isinstance(msg, str):
        return msg
    if isinstance(msg, dict):
        parts = msg.get("parts", [])
        texts = [p.get("text", "") for p in parts if isinstance(p, dict) and p.get("type") == "text"]
        return "\n".join(texts) if texts else str(msg)
    return str(msg) if msg else ""


# ── A2A 多轮上下文（按 context_id 维护，进程内存）────────────────
# A2A 的 context_id 是跨 task 的会话标识（客户端每次 send 携带同一个 contextId）。
# 与 hermes.py 的 _sessions 独立，避免 A2A 与平台 chat 的会话互相污染。
_a2a_history: dict[str, list[dict]] = {}


def _build_a2a_history(context_id: str, mem_cfg: Optional[dict] = None) -> list[dict]:
    """构建传给 Hermes 的 conversation_history（最近若干轮）。

    与 hermes.py 的 _build_history_for_llm 采用同一套预算制，参数复用 agent.chat.* 配置：
    - max_turns：最多取最近 max_turns 轮（user+assistant 各算一轮，共 2*max_turns 条）
    - max_single_chars：单条 assistant 回答截断，防一条独占全部预算
    - max_total_chars：所有消息 content 合计预算，从最新往回累计，超预算丢弃更老消息
    """
    mem_cfg = mem_cfg or {}
    max_turns = int(mem_cfg.get("max_turns", 5))
    max_total_chars = int(mem_cfg.get("max_total_chars", 96000))
    max_single_chars = int(mem_cfg.get("max_single_chars", 64000))

    history = _a2a_history.get(context_id, [])
    if not history:
        return []
    # 排除最后一条 user 消息（当前轮已在调用前 append）
    if history[-1].get("role") == "user":
        history = history[:-1]

    trimmed = []
    total_chars = 0
    # 从最新往回遍历，保证最新轮次优先保留；超预算时丢弃最老的部分
    for msg in reversed(history[-max_turns * 2:]):
        role = msg.get("role")
        if role not in ("user", "assistant"):
            continue
        content = msg.get("content", "") or ""
        if role == "assistant" and len(content) > max_single_chars:
            content = content[:max_single_chars] + "…(已截断)"

        if not trimmed:
            # 最新一条无论如何保留（截断到总预算），否则「如上报告」那轮会被整个丢掉
            if len(content) > max_total_chars:
                content = content[:max_total_chars] + "…(已截断)"
        elif total_chars + len(content) > max_total_chars:
            break  # 预算已满，丢弃更老的消息

        total_chars += len(content)
        trimmed.append({"role": role, "content": content})

    trimmed.reverse()  # 恢复时间正序
    return trimmed


def _append_a2a_history(context_id: str, role: str, content: str):
    """追加一条 A2A 会话历史。"""
    if not context_id or not content:
        return
    if context_id not in _a2a_history:
        _a2a_history[context_id] = []
    _a2a_history[context_id].append({"role": role, "content": content})


# ── Method Handlers ──────────────────────────────────────


async def handle_tasks_send(params: dict, request_id, http_request: Request = None, session_token: str = None) -> dict:
    """同步调用：发送消息并等待完整结果"""
    message = _extract_message(params)
    context_id = params.get("contextId", str(uuid.uuid4()))
    if not message:
        return jsonrpc_error(request_id, -32602, "message is required")

    store = get_task_store()
    task = await store.create(context_id=context_id)
    await store.update_status(task.id, TaskStatus.WORKING)

    try:
        # 解析运行配置（KB 开关 / 多轮记忆预算 / 超时等），构建 KB 上下文 + 多轮历史
        mem_cfg = await _resolve_a2a_mem_config()
        wrapped_message, system_prompt = await _build_a2a_kb_context(message, mem_cfg, session_token)
        _append_a2a_history(context_id, "user", message)
        response_text = await _invoke_hermes_sync(
            wrapped_message, context_id, ephemeral_system_prompt=system_prompt,
            conversation_history=_build_a2a_history(context_id, mem_cfg),
            session_token=session_token)
        _append_a2a_history(context_id, "assistant", response_text)
        await store.update_status(task.id, TaskStatus.COMPLETED)

        return jsonrpc_result(request_id, {
            "id": task.id,
            "contextId": context_id,
            "status": {"state": "completed"},
            "artifacts": [{
                "artifactId": f"response_{task.id}",
                "name": "response",
                "parts": [{"type": "text", "content": response_text}],
            }],
            "history": task.history,
        })
    except Exception as e:
        logger.error(f"[JSONRPC] tasks/send failed: {e}")
        await store.update_status(task.id, TaskStatus.FAILED, error=str(e))
        return jsonrpc_error(request_id, -32603, str(e))


async def handle_tasks_send_subscribe(params: dict, request_id, http_request: Request = None, session_token: str = None):
    """SSE 流式调用：发送消息并通过 SSE 流式返回事件"""
    message = _extract_message(params)
    context_id = params.get("contextId", str(uuid.uuid4()))
    if not message:
        return jsonrpc_error(request_id, -32602, "message is required")

    store = get_task_store()
    streams = get_stream_manager()

    task = await store.create(context_id=context_id)
    bridge = A2AEventBridge(task.id, stream_manager=streams, task_store=store)

    # 创建 SSE 队列
    queue = await streams.create(task.id)

    async def event_generator():
        """SSE 事件生成器"""
        try:
            # 推送 working 状态
            await bridge.notify_working()

            # 异步执行 Hermes Agent（注入 KB 上下文）
            mem_cfg = await _resolve_a2a_mem_config()
            wrapped_message, system_prompt = await _build_a2a_kb_context(message, mem_cfg, session_token)
            _append_a2a_history(context_id, "user", message)
            loop = asyncio.get_running_loop()
            agent_task = asyncio.create_task(
                _invoke_hermes_streaming(
                    wrapped_message, context_id, bridge, ephemeral_system_prompt=system_prompt,
                    conversation_history=_build_a2a_history(context_id, mem_cfg),
                    session_token=session_token)
            )

            # 从队列消费事件并转发
            while True:
                try:
                    item = await asyncio.wait_for(queue.get(), timeout=0.5)
                except asyncio.TimeoutError:
                    # 检查 agent 是否完成
                    if agent_task.done():
                        # 排空队列
                        while not queue.empty():
                            item = queue.get_nowait()
                            if item is None:
                                break
                            yield item
                        break
                    # 检查客户端是否断开
                    if http_request and await http_request.is_disconnected():
                        agent_task.cancel()
                        break
                    continue

                if item is None:
                    break  # sentinel
                yield item

            # 等待 agent 完成
            if not agent_task.done():
                try:
                    response_text = await agent_task
                    _append_a2a_history(context_id, "assistant", response_text)
                    await bridge.notify_completed(response_text)
                except asyncio.CancelledError:
                    await store.update_status(task.id, TaskStatus.CANCELED)
                except Exception as e:
                    await bridge.notify_failed(str(e))
            else:
                try:
                    exc = agent_task.exception()
                    if exc:
                        await bridge.notify_failed(str(exc))
                except Exception:
                    pass

            # 排空剩余事件
            while not queue.empty():
                item = queue.get_nowait()
                if item:
                    yield item

        except asyncio.CancelledError:
            logger.info(f"[JSONRPC] SSE 流取消: {task.id}")
        except Exception as e:
            logger.error(f"[JSONRPC] SSE 流错误: {e}")
            yield f"event: error\ndata: {json.dumps({'error': str(e)}, ensure_ascii=False)}\n\n"

    return StreamingResponse(
        event_generator(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
            "X-Task-Id": task.id,
        },
    )


async def handle_tasks_resubscribe(params: dict, request_id, http_request: Request = None):
    """断线重连：重新附加到已有 Task 的 SSE 流"""
    task_id = params.get("taskId", "")
    if not task_id:
        return jsonrpc_error(request_id, -32602, "taskId is required")

    store = get_task_store()
    streams = get_stream_manager()

    task = await store.get(task_id)
    if not task:
        return jsonrpc_error(request_id, -32001, "Task not found")

    if task.status in TERMINAL_STATES:
        return jsonrpc_result(request_id, {
            "id": task.id,
            "contextId": task.context_id,
            "status": {"state": task.status.value},
            "artifacts": task.artifacts,
        })

    # 检查流是否还存在
    queue = await streams.resubscribe(task_id)
    if not queue:
        return jsonrpc_error(request_id, -32001, "Task stream no longer available")

    async def event_generator():
        while True:
            try:
                item = await asyncio.wait_for(queue.get(), timeout=0.5)
            except asyncio.TimeoutError:
                if http_request and await http_request.is_disconnected():
                    break
                continue

            if item is None:
                break
            yield item

    return StreamingResponse(
        event_generator(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
        },
    )


async def handle_tasks_get(params: dict, request_id) -> dict:
    """查询单个 Task 状态"""
    task_id = params.get("taskId", "")
    if not task_id:
        return jsonrpc_error(request_id, -32602, "taskId is required")

    store = get_task_store()
    task = await store.get(task_id)
    if not task:
        return jsonrpc_error(request_id, -32001, "Task not found")

    return jsonrpc_result(request_id, {
        "id": task.id,
        "contextId": task.context_id,
        "status": {"state": task.status.value},
        "artifacts": task.artifacts,
        "history": task.history,
        "createdAt": task.created_at,
        "updatedAt": task.updated_at,
    })


async def handle_tasks_list(params: dict, request_id) -> dict:
    """列出 Tasks"""
    context_id = params.get("contextId", "")
    limit = min(params.get("limit", 20), 100)

    store = get_task_store()
    tasks = await store.list(context_id=context_id, limit=limit)

    return jsonrpc_result(request_id, {
        "tasks": [
            {
                "id": t.id,
                "contextId": t.context_id,
                "status": {"state": t.status.value},
                "createdAt": t.created_at,
            }
            for t in tasks
        ],
    })


async def handle_tasks_cancel(params: dict, request_id) -> dict:
    """取消 Task"""
    task_id = params.get("taskId", "")
    if not task_id:
        return jsonrpc_error(request_id, -32602, "taskId is required")

    store = get_task_store()
    task = await store.get(task_id)
    if not task:
        return jsonrpc_error(request_id, -32001, "Task not found")

    if task.status in TERMINAL_STATES:
        return jsonrpc_error(request_id, -32002, "Task already in terminal state")

    # 关闭流并更新状态
    streams = get_stream_manager()
    await streams.close(task_id)
    await store.update_status(task_id, TaskStatus.CANCELED)

    return jsonrpc_result(request_id, {
        "id": task_id,
        "status": {"state": "canceled"},
    })


# ── Method Router ────────────────────────────────────────

METHOD_HANDLERS = {
    "tasks/send": handle_tasks_send,
    "tasks/sendSubscribe": handle_tasks_send_subscribe,
    "tasks/resubscribe": handle_tasks_resubscribe,
    "tasks/get": handle_tasks_get,
    "tasks/list": handle_tasks_list,
    "tasks/cancel": handle_tasks_cancel,
}


# 服务主体会话 token 缓存（A2A 自主任务兜底身份）；后端 TTL 默认 7200s，提前 600s 刷新避免边界过期
_service_token_cache: Optional[tuple] = None
_SERVICE_TOKEN_REFRESH_MARGIN = 600


async def _resolve_a2a_session_token(explicit: Optional[str]) -> Optional[str]:
    """解析 A2A 会话 token：调用方显式下发的优先；否则换取（缓存）固定服务主体 token 兜底。

    换取失败返回 None → 上层按匿名 fail-closed。缓存在进程内存，token 过期前提前刷新。
    """
    if explicit:
        return explicit
    global _service_token_cache
    now = time.monotonic()
    if _service_token_cache is not None and now < _service_token_cache[1]:
        return _service_token_cache[0]
    token = None
    try:
        from src.ontomind_agent.routes.hermes import get_settings
        from src.ontomind_agent.services.server_client import ServerApiClient

        client = ServerApiClient(get_settings())
        token = await client.mint_service_token()
        await client.close()
    except Exception as e:
        logger.warning(f"换取 A2A 服务主体会话 token 失败（回落匿名）: {e}")
        token = None
    if token:
        # 默认 TTL 7200s，提前刷新
        _service_token_cache = (token, now + 7200 - _SERVICE_TOKEN_REFRESH_MARGIN)
    return token


async def dispatch_jsonrpc(request: Request) -> dict:
    """JSON-RPC 2.0 请求入口"""
    try:
        body = await request.json()
    except Exception:
        return jsonrpc_error(None, -32700)

    request_id = body.get("id")
    method = body.get("method", "")
    params = body.get("params", {})

    logger.info(f"[JSONRPC] method={method}, id={request_id}")

    handler = METHOD_HANDLERS.get(method)
    if not handler:
        return jsonrpc_error(request_id, -32601)

    # 需要 http_request 的方法（SSE 流式、resubscribe）；send/sendSubscribe 发起 Hermes 调用需透传会话 token
    if method in ("tasks/send", "tasks/sendSubscribe"):
        # 会话 token：调用方经 X-Ontomind-Session-Token 头下发优先；缺失则换取（缓存）固定
        # svc:internal-service 服务主体 token 兜底；换取失败回落匿名 fail-closed（外部 MCP/KB 不越权）。
        session_token = await _resolve_a2a_session_token(
            request.headers.get("X-Ontomind-Session-Token"))
        return await handler(params, request_id, request, session_token)
    if method == "tasks/resubscribe":
        return await handler(params, request_id, request)

    return await handler(params, request_id)


# ── Hermes Agent 调用 ─────────────────────────────────────

def _published_virtual_lib() -> tuple[list[str], list[str]]:
    """读取 A2A 配置的「已发布虚拟库」：数据库名称 + 外部 MCP 服务名称。失败返回 ([], [])。

    与 chat 的「虚拟库选择」对应：空列表=不限制（保持旧行为挂载全部/不收口），
    非空=只挂载/只收口到列出的数据库与外部 MCP 服务。
    """
    try:
        from src.ontomind_agent.a2a.agent_card import load_a2a_config

        server = load_a2a_config().get("a2a", {}).get("server", {})
        ds = list(server.get("publishedDatasources", []) or [])
        mcp = list(server.get("publishedMcpServers", []) or [])
        return ds, mcp
    except Exception:
        return [], []


async def _build_a2a_kb_context(message: str, mem_cfg: Optional[dict] = None, session_token: Optional[str] = None) -> tuple[str, str]:
    """构建 A2A 的 KB 上下文，复用 hermes.py /chat 的 KB 管线。

    返回 (wrapped_message, ephemeral_system_prompt)：
    - wrapped_message：含 MCP 状态提示 + 本体锁死提示 + 外部 MCP schema 的最终用户消息；
    - ephemeral_system_prompt：KB 稳定规则 + 当前北京时间。

    本体来源是 A2A 配置的 publishedInstanceBases（已发布实例库 ID），对应 chat 的
    effective_ontology_ids；虚拟库来源是 publishedDatasources / publishedMcpServers，
    对应 chat 的 datasource_names / mcp_server_names。MCP 健康检查、本体锁死提示、
    外部 MCP schema 上下文、数据库范围收口均由 _build_mcp_aware_message 统一处理，
    避免 A2A 自己维护一份不一致的提示词。
    """
    mem_cfg = mem_cfg or {}
    # KB 启用状态由后端从工具开关派生（禁用名单覆盖全集=关闭）；关闭时不挂 ontomind-kb。
    kb_enabled = bool(mem_cfg.get("kb_enabled", True))

    date_note = ""
    try:
        from src.ontomind_agent.routes.hermes import _current_time_note
        date_note = _current_time_note()
    except Exception:
        pass

    ontology_ids = []
    published_ds, published_mcp = _published_virtual_lib()
    try:
        from src.ontomind_agent.a2a.agent_card import load_a2a_config

        config = load_a2a_config()
        ontology_ids = list(config.get("a2a", {}).get("server", {}).get("publishedInstanceBases", []) or [])
    except Exception:
        pass

    from src.ontomind_agent.routes.hermes import (
        _build_mcp_aware_message,
        _fetch_external_mcp_servers,
        _filter_external_servers_by_names,
    )

    # 外部 MCP 按「已发布名称」过滤：非空时只挂载列出的服务；空则不传（保持旧行为挂载全部）
    external_servers = None
    if published_mcp:
        all_servers = await _fetch_external_mcp_servers(None, session_token)
        external_servers = _filter_external_servers_by_names(all_servers, published_mcp)
    # 数据库范围：空则不收口（保持旧行为），非空则只收口到列出的数据源
    datasource_names = published_ds or None

    all_skills = ["ontomind-kb"] if (ontology_ids and kb_enabled) else []
    wrapped_message, kb_system_rules = await _build_mcp_aware_message(
        message, all_skills, ontology_ids if kb_enabled else None,
        external_servers=external_servers,
        datasource_names=datasource_names,
        session_token=session_token,
    )

    return wrapped_message, kb_system_rules + date_note


async def _resolve_model_for_hermes() -> tuple:
    """解析 Hermes 模型配置"""
    from src.ontomind_agent.routes.hermes import _resolve_model_config

    model_key = await _get_first_model_key()
    if not model_key:
        return None, None
    try:
        resolved = await _resolve_model_config(model_key)
        if resolved and resolved.get("api_key"):
            return model_key, resolved
    except Exception:
        pass
    return model_key, {"model": model_key.split("::")[-1] if "::" in model_key else model_key, "api_base": "", "api_key": ""}


async def _hermes_mcp_signature(model_config: dict = None, session_token: Optional[str] = None) -> str:
    """确保 config.yaml 包含最新外部 MCP 服务并返回签名，与 /chat 路径共享同一 bridge 池。

    必须写入 config.yaml 再返回签名，否则 bridge 重建时会读到过期的 MCP 配置
    （签名已变但工具未变），导致 /chat 后续错误复用过期 bridge。

    外部 MCP 走平台代理网关，身份随会话 token 下发到 config.yaml（服务主体 svc: 或终端用户），
    使 A2A 自主任务的工具发现/调用按服务主体做 IAM，而非匿名 fail-closed。
    """
    try:
        from src.ontomind_agent.routes.hermes import (
            _external_mcp_signature,
            _fetch_external_mcp_servers,
            _filter_external_servers_by_names,
            _write_hermes_config,
        )
        servers = await _fetch_external_mcp_servers(None, session_token)
        # 虚拟库收口：已发布外部 MCP 非空时只挂载列出的；空则保持全部（or None → None=旧行为）
        _, published_mcp = _published_virtual_lib()
        servers = _filter_external_servers_by_names(servers, published_mcp or None)
        _write_hermes_config(model_config, servers, session_token=session_token)
        return _external_mcp_signature(servers)
    except Exception:
        return ""


async def _resolve_a2a_mem_config() -> dict:
    """解析本体智能体运行配置（KB 开关 / 多轮记忆预算 / 超时等），复用 /chat 的
    agent.chat.* 桶（scope=""），60s 缓存；失败回退空 dict 由各调用点用默认值，不阻断 A2A。"""
    try:
        from src.ontomind_agent.routes.hermes import _resolve_agent_memory_config
        return await _resolve_agent_memory_config("")
    except Exception:
        return {}


async def _agent_runtime_params() -> tuple:
    """解析本体智能体运行参数（禁用工具集 / 反思执行最大迭代轮数 / 只读工具结果缓存配置 /
    禁用默认技能名单 / 单次执行超时 / 默认思考强度 / 工具结果截断），与 /chat 路径共享配置。
    读 agent.chat.* 桶（scope=""），60s 缓存；失败回退 None 由池侧用默认值，不阻断 A2A 调用。"""
    from src.ontomind_agent.services.hermes_pool import (
        DEFAULT_AGENT_REASONING_EFFORT, DEFAULT_TOOL_RESULT_MAX_CHARS,
    )
    try:
        from src.ontomind_agent.routes.hermes import _resolve_agent_memory_config

        mem_cfg = await _resolve_agent_memory_config("")
        tool_memo = (bool(mem_cfg.get("tool_memoization_enabled", True)),
                     int(mem_cfg.get("tool_memoization_ttl_seconds", 300)),
                     int(mem_cfg.get("tool_memoization_max_result_chars", 50000)))
        return (mem_cfg.get("disabled_toolsets"), mem_cfg.get("max_iterations"),
                tool_memo, mem_cfg.get("disabled_skills"),
                int(mem_cfg.get("hermes_timeout_seconds", 3600)),
                int(mem_cfg.get("tool_trace_max_chars", 50000)),
                mem_cfg.get("default_reasoning_effort", DEFAULT_AGENT_REASONING_EFFORT),
                int(mem_cfg.get("tool_result_max_chars", DEFAULT_TOOL_RESULT_MAX_CHARS)))
    except Exception:
        return (None, None, None, None, None, None,
                DEFAULT_AGENT_REASONING_EFFORT, DEFAULT_TOOL_RESULT_MAX_CHARS)


async def _invoke_hermes_sync(message: str, task_id: str, ephemeral_system_prompt: str = "",
                              conversation_history: Optional[list] = None,
                              session_token: Optional[str] = None) -> str:
    """同步调用 Hermes AIAgent"""
    try:
        from src.ontomind_agent.services.hermes_pool import get_hermes_pool

        pool = get_hermes_pool()
        model_key, model_config = await _resolve_model_for_hermes()
        if not model_key:
            return "无法获取模型配置，请检查模型管理中的可用模型。"

        disabled_toolsets, max_iterations, tool_memoization, disabled_skills, hermes_timeout, tool_trace_max_chars, default_reasoning_effort, tool_result_max_chars = await _agent_runtime_params()
        model_config = {**(model_config or {}), "default_reasoning_effort": default_reasoning_effort}

        response_parts = []
        async for event in pool.chat(
            model_key=model_key,
            model_config=model_config,
            message=message,
            session_id=task_id,
            # context_id 兼作 MCP 写工具决策的 taskId，与 A2A 会话对齐（无根/步骤决策，
            # 仅按会话把多次知识写入的决策归组到同一 taskId）。
            task_id=task_id,
            conversation_history=conversation_history or [],
            ephemeral_system_prompt=ephemeral_system_prompt,
            mcp_signature=await _hermes_mcp_signature(model_config, session_token),
            disabled_toolsets=disabled_toolsets,
            disabled_skills=disabled_skills,
            max_iterations=max_iterations,
            tool_memoization=tool_memoization,
            tool_trace_max_chars=tool_trace_max_chars,
            tool_result_max_chars=tool_result_max_chars,
            timeout=hermes_timeout,
            session_token=session_token or "",
        ):
            if event.get("type") == "result":
                response_parts.append(event.get("response", ""))
            elif event.get("type") == "token":
                response_parts.append(event.get("content", ""))

        return "".join(response_parts) or "Hermes 智能体已处理完毕。"
    except Exception as e:
        logger.error(f"[JSONRPC] Hermes sync invoke failed: {e}")
        raise


async def _invoke_hermes_streaming(message: str, task_id: str, bridge: A2AEventBridge, ephemeral_system_prompt: str = "",
                                   conversation_history: Optional[list] = None,
                                   session_token: Optional[str] = None) -> str:
    """流式调用 Hermes AIAgent，通过 bridge 回调推送事件"""
    try:
        from src.ontomind_agent.services.hermes_pool import get_hermes_pool

        pool = get_hermes_pool()
        model_key, model_config = await _resolve_model_for_hermes()
        if not model_key:
            raise RuntimeError("无法获取模型配置")

        disabled_toolsets, max_iterations, tool_memoization, disabled_skills, hermes_timeout, tool_trace_max_chars, default_reasoning_effort, tool_result_max_chars = await _agent_runtime_params()
        model_config = {**(model_config or {}), "default_reasoning_effort": default_reasoning_effort}

        response_parts = []

        async for event in pool.chat(
            model_key=model_key,
            model_config=model_config,
            message=message,
            session_id=task_id,
            # context_id 兼作 MCP 写工具决策的 taskId，与 A2A 会话对齐（无根/步骤决策，
            # 仅按会话把多次知识写入的决策归组到同一 taskId）。
            task_id=task_id,
            conversation_history=conversation_history or [],
            ephemeral_system_prompt=ephemeral_system_prompt,
            mcp_signature=await _hermes_mcp_signature(model_config, session_token),
            disabled_toolsets=disabled_toolsets,
            disabled_skills=disabled_skills,
            max_iterations=max_iterations,
            tool_memoization=tool_memoization,
            tool_trace_max_chars=tool_trace_max_chars,
            tool_result_max_chars=tool_result_max_chars,
            timeout=hermes_timeout,
            session_token=session_token or "",
        ):
            evt_type = event.get("type")

            if evt_type == "tool_start":
                bridge._on_tool_progress(
                    tool_name=event.get("name", "unknown"),
                    display_args=event.get("message", ""),
                    call_id=event.get("call_id"),
                )
            elif evt_type == "tool_end":
                bridge._on_tool_progress(
                    tool_name=event.get("name", "unknown"),
                    function_result=event.get("message", ""),
                    call_id=event.get("call_id"),
                )
            elif evt_type == "thinking":
                bridge._on_reasoning(event.get("content", ""))
            elif evt_type == "token":
                bridge._on_message(event.get("content", ""))
                response_parts.append(event.get("content", ""))
            elif evt_type == "result":
                response_parts.append(event.get("response", ""))

        return "".join(response_parts) or "Hermes 智能体已处理完毕。"

    except Exception as e:
        logger.error(f"[JSONRPC] Hermes streaming invoke failed: {e}")
        raise


def _parse_model_capabilities(raw) -> list:
    caps: list = []
    if isinstance(raw, list):
        caps = [str(c).lower() for c in raw]
    elif isinstance(raw, str):
        try:
            parsed = json.loads(raw)
            if isinstance(parsed, list):
                caps = [str(c).lower() for c in parsed]
            else:
                caps = [raw.strip().lower()]
        except Exception:
            caps = [raw.strip().lower()]
    return caps


def _is_embedding_model(model: dict) -> bool:
    if "embedding" in _parse_model_capabilities(model.get("capabilities")):
        return True
    name = " ".join([
        str(model.get("name") or ""),
        str(model.get("modelId") or model.get("model_id") or ""),
    ]).lower()
    return "embed" in name


async def _get_first_model_key() -> Optional[str]:
    """获取第一个活跃模型 key"""
    try:
        from src.ontomind_agent.services.server_client import ServerApiClient
        from src.ontomind_agent.config import get_settings

        config = get_settings()
        client = ServerApiClient(config)

        result = await client._request("GET", "/model-providers")
        providers = result.get("data", result) if isinstance(result, dict) else result

        if not isinstance(providers, list):
            return None

        for provider in providers:
            if provider.get("status", "").upper() != "ACTIVE":
                continue
            if not provider.get("apiKey"):
                continue

            provider_id = provider.get("id", "")
            models_result = await client._request("GET", f"/model-providers/{provider_id}/models")
            models = models_result.get("data", models_result) if isinstance(models_result, dict) else models_result

            if isinstance(models, list):
                for m in models:
                    if isinstance(m, dict) and not _is_embedding_model(m) and m.get("modelId"):
                        return f"{provider_id}::{m.get('modelId')}"

        return None
    except Exception:
        return None
