"""OntoMind 多模知识服务 — FastAPI 应用入口

LangGraph + Jena
启动: uvicorn ontomind_multimodal.main:app --port 8090
"""
import logging
from contextlib import asynccontextmanager

from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware

from .config import get_settings
from .routes import multimodal
from .utils.logger import get_logger, init_logging

logger = get_logger(__name__)
settings = get_settings()


@asynccontextmanager
async def lifespan(app: FastAPI):
    log_level = getattr(logging, settings.log_level, logging.DEBUG)
    init_logging(log_dir=settings.log_dir, level=log_level)
    logger.info(f"OntoMind 多模知识服务启动: port={settings.port}, log_dir={settings.log_dir}")

    # 预热：验证 Jena 后端连通性
    try:
        from .services.jena_client import get_jena_client
        jena = get_jena_client()
        kbs = await jena.list_instantiated_kbs()
        logger.info(f"预热完成: Jena 后端连通, 可用实例 {len(kbs)} 个")
    except Exception as e:
        logger.warning(f"预热 Jena 连接失败（非致命）: {e}")

    yield
    logger.info("OntoMind 多模知识服务关闭")


app = FastAPI(
    title="OntoMind 多模知识服务",
    description="多模态知识库融合查询服务（LangGraph + Jena）",
    version="0.1.0",
    lifespan=lifespan,
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=settings.cors_allowed_origins,
    allow_methods=["*"],
    allow_headers=["*"],
)

app.include_router(multimodal.router)


@app.get("/health")
async def health():
    return {"status": "ok", "service": "ontomind-multimodal", "version": "0.1.0"}
