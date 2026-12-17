"""
ontomind-mcp 服务主入口
平台公共 MCP Server + Catalog REST API
"""
import asyncio
from contextlib import asynccontextmanager
from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from src.config import settings
from src.storage.database import init_db
from src.services.polaris_sync import sync_service
from src.services.server_client import (
    reset_forward_headers,
    server_client,
    set_forward_headers,
)
from src.services.polaris_client import polaris_client
from src.services import notebook_syncer
from src.mcp.server import mcp
from src.api.catalog import router as catalog_router
from src.api.notebook import router as notebook_router
from src.api.ai import router as ai_router


# MCP Server 子应用（JSON-RPC，最终 mount 到 /mcp）
# 必须在 FastAPI(lifespan=...) 之前创建：fastmcp 的 StreamableHTTPSessionManager
# 要求把 mcp_app.lifespan 级联进父应用，否则所有 MCP 协议请求 500
# （"StreamableHTTPSessionManager task group was not initialized"）。
# path="/" 表示把 MCP handler 挂到子应用根路径，使最终 URL 为 /mcp（而非 /mcp/mcp）。
# ⚠️ fastmcp>=4.x 会把 path 原样透传给 starlette Route，传 "" 会触发
#    "Routed paths must start with '/'" (AssertionError) 导致容器启动崩溃，
#    因此必须用 "/" 而非 ""。
import logging
try:
    # fastmcp 1.x/2.x/4.x: http_app(path=...) 方法
    mcp_app = mcp.http_app(path="/")
    logging.info("MCP server mounted at /mcp (http_app)")
except AttributeError:
    try:
        # mcp 1.x 自带 FastMCP: 只有 streamable_http_app()，无 path 参数
        mcp_app = mcp.streamable_http_app()
        logging.info("MCP server mounted at /mcp (streamable_http_app)")
    except AttributeError:
        # 兜底: FastMCP 实例本身即是 ASGI app
        mcp_app = mcp
        logging.info("MCP server mounted at /mcp (direct ASGI)")

_mcp_lifespan = getattr(mcp_app, "lifespan", None)


@asynccontextmanager
async def lifespan(app: FastAPI):
    # 启动: 级联 fastmcp 子应用 lifespan（初始化 StreamableHTTPSessionManager）
    #       + 初始化数据库 + 全量同步 + 启动定时任务
    if _mcp_lifespan is not None:
        async with _mcp_lifespan(app):
            await _app_startup()
            yield
            await _app_cleanup()
    else:
        await _app_startup()
        yield
        await _app_cleanup()


async def _app_startup():
    await init_db()
    if settings.polaris_sync_enabled:
        asyncio.create_task(_startup_sync())
    if settings.notebook_sync_enabled:
        asyncio.create_task(notebook_syncer.sync_loop())


async def _app_cleanup():
    # 关闭: 清理 HTTP 客户端
    await server_client.close()
    await polaris_client.close()


async def _startup_sync():
    import logging
    # 等待依赖服务完全就绪（Polaris + ontomind-server 可能还在启动中）
    await asyncio.sleep(5)
    max_retries = 3
    for attempt in range(max_retries):
        try:
            await sync_service.startup_sync()
            await sync_service.start_periodic()
            logging.info(f"Startup sync succeeded on attempt {attempt + 1}")
            return
        except Exception as e:
            logging.warning(f"Startup sync attempt {attempt + 1}/{max_retries} failed: {e}")
            if attempt < max_retries - 1:
                wait_sec = 10 * (attempt + 1)  # 10s, 20s, 30s 递增等待
                logging.info(f"Retrying startup sync in {wait_sec}s...")
                await asyncio.sleep(wait_sec)
    logging.error("Startup sync failed after all retries, will rely on periodic sync")


app = FastAPI(
    title="OntoMind MCP Server",
    description="平台公共 MCP Server — 聚合全平台数据上下文",
    version="1.0.0",
    lifespan=lifespan,
)

app.add_middleware(CORSMiddleware, allow_origins=["*"], allow_methods=["*"], allow_headers=["*"])

# 入站身份头 → 透传给 ontomind-server。后端 IAM 的 checkRead 对「内部服务未转发身份」
# fail-closed 为匿名，不带身份调 /datasources 会 403（元数据工作台因此看不到数据源）。
_FORWARD_IDENTITY_HEADERS = ("Authorization", "X-Ontomind-Session-Token", "X-Ontomind-User")


@app.middleware("http")
async def _forward_identity_to_server(request, call_next):
    """REST 目录接口透传调用方身份；/mcp 子应用跳过（会话任务跨请求复用，避免身份串轮次）。"""
    if request.url.path.startswith("/mcp"):
        return await call_next(request)
    headers = {
        name: request.headers[name]
        for name in _FORWARD_IDENTITY_HEADERS
        if request.headers.get(name)
    }
    token = set_forward_headers(headers)
    try:
        return await call_next(request)
    finally:
        reset_forward_headers(token)


# 挂载路由
app.include_router(catalog_router)
app.include_router(notebook_router)
app.include_router(ai_router)

# 挂载 MCP 子应用（创建逻辑已上移到 lifespan 定义之前）
app.mount("/mcp", mcp_app)
logging.info("MCP server mounted at /mcp")


@app.get("/health")
async def health():
    return {"status": "ok", "service": "ontomind-mcp"}


def main():
    import uvicorn
    uvicorn.run("main:app", host=settings.host, port=settings.port, reload=False)


if __name__ == "__main__":
    main()
