"""
OntoMind Agent Service - 本体智能体服务入口
提供：Hermes 自然语言对话、技能管理、文件管理
"""
import asyncio
from contextlib import asynccontextmanager
from typing import AsyncGenerator

from fastapi import FastAPI, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse

from src.ontomind_agent.config import get_settings
from src.ontomind_agent.routes import inference
from src.ontomind_agent.utils.logger import logger

settings = get_settings()


async def _warmup_hermes():
    """后台预热 Hermes CLI（不阻塞服务启动）"""
    if not settings.hermes_enabled:
        return
    try:
        from src.ontomind_agent.routes.hermes import _init_hermes_default_model
        import time
        t0 = time.monotonic()
        await _init_hermes_default_model()
        t1 = time.monotonic()
        logger.info(f"[启动] Hermes 预热完成: {(t1 - t0)*1000:.0f}ms")
    except Exception as e:
        logger.warning(f"[启动] Hermes 预热跳过（非致命）: {e}")


async def _restore_skills():
    """从 MinIO 恢复已持久化的技能（后台，不阻塞服务启动）"""
    try:
        from src.ontomind_agent.routes.hermes import restore_skills_from_minio
        count = await asyncio.to_thread(restore_skills_from_minio)
        if count:
            logger.info(f"[启动] 从 MinIO 恢复技能完成: {count} 个")
    except Exception as e:
        logger.warning(f"[启动] 从 MinIO 恢复技能跳过（非致命）: {e}")


async def _pool_idle_cleanup_loop():
    """周期回收空闲过久的 Hermes bridge 进程。

    使 hermes_pool 的 max_idle_seconds（agent.chat.max-idle-seconds，默认 600）
    真正落地：卡死/熔断（如「Provider has been unresponsive」）的 bridge 空闲
    超时后会被回收，后续会话拿到全新 bridge 而非复用熔断状态。每 60s 跑一次，
    与配置 60s 缓存 TTL 对齐。
    """
    from src.ontomind_agent.services.hermes_pool import get_hermes_pool
    interval = 60
    while True:
        await asyncio.sleep(interval)
        try:
            await get_hermes_pool().cleanup()
        except asyncio.CancelledError:
            raise
        except Exception as e:
            logger.warning(f"[后台] bridge 空闲回收异常（非致命）: {e}")


@asynccontextmanager
async def lifespan(app: FastAPI) -> AsyncGenerator:
    """应用生命周期管理：后台预热 Hermes CLI，关闭时清理进程池"""
    logger.info("=" * 60)
    logger.info("OntoMind Agent Service 启动中...")
    logger.info(f"日志级别: {settings.log_level}")
    logger.info(f"后端服务: {settings.server_api_url}")
    logger.info("=" * 60)

    # 后台预热 Hermes，不阻塞服务启动和健康检查
    warmup_task = asyncio.create_task(_warmup_hermes())
    # 后台从 MinIO 恢复已持久化的技能（兜底：卷丢失后重建磁盘副本）
    restore_task = asyncio.create_task(_restore_skills())
    # 后台周期回收空闲过久的 Hermes bridge（使 agent.chat.max-idle-seconds 真正生效）
    cleanup_task = asyncio.create_task(_pool_idle_cleanup_loop()) if settings.hermes_enabled else None

    yield  # ── 应用运行中 ──

    # 关闭流程
    logger.info("OntoMind Agent Service 正在关闭...")

    # 取消后台任务
    background_tasks = [t for t in (warmup_task, restore_task, cleanup_task) if t is not None]
    for task in background_tasks:
        task.cancel()
    for task in background_tasks:
        try:
            await task
        except asyncio.CancelledError:
            pass

    # 清理 Hermes 进程池
    try:
        from src.ontomind_agent.services.hermes_pool import shutdown_hermes_pool
        await shutdown_hermes_pool()
    except Exception as e:
        logger.warning(f"[关闭] Hermes 进程池清理异常（非致命）: {e}")

    logger.info("OntoMind Agent Service 已关闭")


app = FastAPI(
    title="OntoMind Agent Service",
    description="智能本体构建 Agent 服务 - 基于大模型的自动本体建模平台",
    version="1.0.0",
    lifespan=lifespan,
    docs_url="/docs",
    redoc_url="/redoc",
)

# CORS 中间件
cors_origins = []
if settings.cors_allowed_origins:
    cors_origins = [origin.strip() for origin in settings.cors_allowed_origins.split(",")]
else:
    environment = settings.environment.lower()
    if environment in ["prod", "production"]:
        raise ValueError("生产环境必须配置 CORS_ALLOWED_ORIGINS 环境变量")
    else:
        cors_origins = ["*"]

app.add_middleware(
    CORSMiddleware,
    allow_origins=cors_origins,
    allow_credentials=settings.cors_allow_credentials,
    allow_methods=[method.strip() for method in settings.cors_allowed_methods.split(",")],
    allow_headers=[header.strip() for header in settings.cors_allowed_headers.split(",")],
)


@app.exception_handler(Exception)
async def global_exception_handler(request: Request, exc: Exception):
    logger.error(f"未处理异常: {exc}", exc_info=True)
    return JSONResponse(
        status_code=500,
        content={"detail": "内部服务器错误"},
    )


# 注册智能体路由
if settings.hermes_enabled:
    from src.ontomind_agent.routes import hermes
    app.include_router(hermes.router, prefix="/agent/hermes", tags=["本体智能体"])

# 注册推理路由（文件转Markdown等）
app.include_router(inference.router, prefix="/agent", tags=["智能推理"])

# 注册知识查询路由（KBQA: /agent/query/nl, /agent/query/nl-stream）
from src.ontomind_agent.routes import query
app.include_router(query.router, prefix="/agent", tags=["自然语言查询"])

# 注册 notebook chat/git 对外服务路由（/agent/notebook/*）
# 外部 ontonb_ Token 经 nginx /ontomind/agent/notebook/* 代理到用户单用户容器
from src.ontomind_agent.routes import notebook_external
app.include_router(notebook_external.router, prefix="/agent/notebook", tags=["Notebook 对外服务"])

# A2A 协议路由 (Agent-to-Agent) — 由 agent_main.py 托管，复用 Hermes Pool
from src.ontomind_agent.a2a.server import a2a_router, wellknown_router
app.include_router(wellknown_router)
app.include_router(a2a_router, prefix="/agent")


@app.get("/health", tags=["系统"])
async def health_check():
    return {
        "status": "healthy",
        "service": "ontomind-agent",
        "version": "1.0.0",
    }


@app.get("/", tags=["系统"])
async def root():
    return {
        "service": "OntoMind Agent Service",
        "version": "1.0.0",
        "docs": "/docs",
    }
