"""
OntoMind Dots Service - 主动值守 / 交互式本体建模 专用 Hermes 对话服务入口

与 ontomind-agent（本体智能体）镜像/容器分开，进程级隔离，避免两处 Hermes 互相影响。
仅挂载 hermes 路由（chat/stream、cancel、sessions、files、profile 等），
不挂推理/查询/notebook 对外服务/a2a，也不做技能恢复（Dots 不管理技能）。
"""
import asyncio
from contextlib import asynccontextmanager
from typing import AsyncGenerator

from fastapi import FastAPI, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse

from src.ontomind_agent.config import get_settings
from src.ontomind_agent.routes import hermes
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


@asynccontextmanager
async def lifespan(app: FastAPI) -> AsyncGenerator:
    """应用生命周期管理：后台预热 Hermes CLI，关闭时清理进程池"""
    logger.info("=" * 60)
    logger.info("OntoMind Dots Service 启动中...")
    logger.info(f"日志级别: {settings.log_level}")
    logger.info(f"后端服务: {settings.server_api_url}")
    logger.info("=" * 60)

    # 后台预热 Hermes，不阻塞服务启动和健康检查
    warmup_task = asyncio.create_task(_warmup_hermes())

    yield  # ── 应用运行中 ──

    logger.info("OntoMind Dots Service 正在关闭...")

    warmup_task.cancel()
    try:
        await warmup_task
    except asyncio.CancelledError:
        pass

    # 清理 Hermes 进程池
    try:
        from src.ontomind_agent.services.hermes_pool import shutdown_hermes_pool
        await shutdown_hermes_pool()
    except Exception as e:
        logger.warning(f"[关闭] Hermes 进程池清理异常（非致命）: {e}")

    logger.info("OntoMind Dots Service 已关闭")


app = FastAPI(
    title="OntoMind Dots Service",
    description="主动值守 / 交互式本体建模 专用 Hermes 对话服务",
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


# 注册 Hermes 对话路由（chat/stream、cancel、sessions、files、profile 等）
app.include_router(hermes.router, prefix="/hermes", tags=["Dots 对话"])


@app.get("/health", tags=["系统"])
async def health_check():
    return {
        "status": "healthy",
        "service": "ontomind-dots",
        "version": "1.0.0",
    }


@app.get("/", tags=["系统"])
async def root():
    return {
        "service": "OntoMind Dots Service",
        "version": "1.0.0",
        "docs": "/docs",
    }
