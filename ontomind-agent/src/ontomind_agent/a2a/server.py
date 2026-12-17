"""
A2A Server — FastAPI Router + 服务端暴露端点

端点清单:
  GET  /.well-known/agent-card.json   Agent Card 发布 (RFC 8615)
  GET  /a2a/.well-known/agent-card    兼容路径
  POST /a2a/                          JSON-RPC 2.0 请求入口
  GET  /a2a/health                    健康检查
  GET  /a2a/config                    获取当前配置
  PUT  /a2a/config                    更新配置
  GET  /a2a/tasks                     列出活跃 Tasks
"""
import asyncio
from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import JSONResponse

from src.ontomind_agent.a2a.agent_card import (
    build_agent_card,
    load_a2a_config,
    save_a2a_config,
)
from src.ontomind_agent.a2a.jsonrpc_router import dispatch_jsonrpc
from src.ontomind_agent.a2a.stream_manager import get_stream_manager
from src.ontomind_agent.a2a.task_store import get_task_store
from src.ontomind_agent.utils.logger import logger

# ── A2A Router ───────────────────────────────────────────

a2a_router = APIRouter(prefix="/a2a", tags=["A2A服务"])


# 同时注册 well-known 路径到根层级
wellknown_router = APIRouter(tags=["A2A服务"])


@a2a_router.on_event("startup")
async def startup():
    """启动 StreamManager 后台清理任务"""
    streams = get_stream_manager()
    await streams.start()
    logger.info("[A2A] StreamManager 启动完成")


@a2a_router.on_event("shutdown")
async def shutdown():
    """停止 StreamManager"""
    streams = get_stream_manager()
    await streams.stop()
    logger.info("[A2A] StreamManager 已停止")


# ── Agent Card 端点 ─────────────────────────────────────

@wellknown_router.get("/.well-known/agent-card.json")
@a2a_router.get("/.well-known/agent-card")
async def get_agent_card(preview: bool = False):
    """获取 Agent Card JSON（openJiuwen 兼容格式）

    preview=true: 管理预览，返回全部 Skill 供勾选
    preview=false(默认): 对外发布，只返回已选中的 Skill
    """
    try:
        config = load_a2a_config()
        a2a = config.get("a2a", {})

        if not a2a.get("enabled", False):
            raise HTTPException(status_code=503, detail="A2A 服务未启用")

        card = await build_agent_card(config, for_preview=preview)
        return JSONResponse(content=card)

    except HTTPException:
        raise
    except Exception as e:
        logger.error(f"[A2A] Agent Card 生成失败: {e}")
        raise HTTPException(status_code=500, detail=str(e))


# ── 健康检查 ─────────────────────────────────────────────

@a2a_router.get("/health")
async def health_check():
    """A2A 服务健康检查"""
    config = load_a2a_config()
    enabled = config.get("a2a", {}).get("enabled", False)
    return {
        "status": "UP" if enabled else "DISABLED",
        "service": "ontomind-a2a",
        "version": config.get("a2a", {}).get("server", {}).get("agent", {}).get("version", "1.0.0"),
    }


# ── JSON-RPC 入口 ────────────────────────────────────────

@a2a_router.post("/")
async def a2a_jsonrpc_endpoint(request: Request):
    """A2A JSON-RPC 2.0 请求入口

    POST body:
    {
      "jsonrpc": "2.0",
      "method": "tasks/sendSubscribe",
      "params": { "message": "...", "contextId": "..." },
      "id": "req-001"
    }
    """
    try:
        result = await dispatch_jsonrpc(request)
        # 如果是 StreamingResponse（SSE）直接返回
        if hasattr(result, "media_type"):
            return result
        return JSONResponse(content=result)
    except HTTPException:
        raise
    except Exception as e:
        logger.error(f"[A2A] JSON-RPC 异常: {e}")
        return JSONResponse(
            content={
                "jsonrpc": "2.0",
                "id": None,
                "error": {"code": -32603, "message": str(e)},
            },
            status_code=500,
        )


# ── 配置管理端点 ─────────────────────────────────────────

@a2a_router.get("/config")
async def get_config():
    """获取当前 A2A 配置"""
    try:
        config = load_a2a_config()
        return JSONResponse(content=config)
    except Exception as e:
        raise HTTPException(status_code=500, detail=str(e))


@a2a_router.put("/config")
async def update_config(config: dict):
    """更新 A2A 配置"""
    try:
        save_a2a_config(config)
        return JSONResponse(content={"status": "ok", "message": "配置已保存"})
    except Exception as e:
        raise HTTPException(status_code=500, detail=str(e))


# ── 实例化库端点 ─────────────────────────────────────────

@a2a_router.get("/instances")
async def get_instance_bases():
    """获取所有已加载的本体实例化库（管理界面使用）

    返回实例库列表+当前已发布ID列表，供管理界面渲染勾选表格。
    """
    try:
        from src.ontomind_agent.a2a.agent_card import _get_instance_bases
        config = load_a2a_config()
        a2a = config.get("a2a", {})
        if not a2a.get("enabled", False):
            raise HTTPException(status_code=503, detail="A2A 服务未启用")
        bases = await _get_instance_bases()
        published = a2a.get("server", {}).get("publishedInstanceBases", [])
        return JSONResponse(content={
            "instanceBases": bases,
            "publishedInstanceBases": published,
        })
    except HTTPException:
        raise
    except Exception as e:
        raise HTTPException(status_code=500, detail=str(e))


# ── Task 列表端点 ────────────────────────────────────────

@a2a_router.get("/tasks")
async def list_active_tasks(context_id: str = "", limit: int = 20):
    """列出活跃的 A2A Tasks（管理界面使用）"""
    store = get_task_store()
    tasks = await store.list(context_id=context_id, limit=limit)

    # 补充 SSE 流状态
    streams = get_stream_manager()
    result = []
    for t in tasks:
        result.append({
            "id": t.id,
            "contextId": t.context_id,
            "status": t.status.value,
            "streamActive": streams.is_active(t.id),
            "createdAt": t.created_at,
            "updatedAt": t.updated_at,
            "error": t.error,
        })

    return JSONResponse(content={"tasks": result})


# ── 客户端: 解析远程 Card ────────────────────────────────

@a2a_router.post("/discover")
async def discover_remote_agent(request: dict):
    """解析远程 Agent Card"""
    from src.ontomind_agent.a2a.agent_card import fetch_remote_agent_card, parse_card_skills, parse_card_security

    mode = request.get("mode", "wellknown")
    card = None

    if mode == "paste":
        card = request.get("cardJson")
    elif mode == "registry":
        # TODO: registry 模式
        raise HTTPException(status_code=501, detail="Registry 发现模式暂未实现")
    else:  # wellknown
        card_url = request.get("cardUrl", "")
        if not card_url:
            raise HTTPException(status_code=400, detail="cardUrl is required")
        if not card_url.endswith("/.well-known/agent-card.json"):
            card_url = card_url.rstrip("/") + "/.well-known/agent-card.json"
        card = await fetch_remote_agent_card(card_url)

    if not card:
        raise HTTPException(status_code=404, detail="无法获取 Agent Card")

    return JSONResponse(content={
        "card": card,
        "name": card.get("name", ""),
        "description": card.get("description", ""),
        "version": card.get("version", ""),
        "skills": parse_card_skills(card),
        "securitySchemes": parse_card_security(card),
        "capabilities": card.get("capabilities", {}),
    })
