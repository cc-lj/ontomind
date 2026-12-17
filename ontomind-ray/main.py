"""
ontomind-ray 服务主入口
Ray Job 管理 — CRUD / Cron 调度 / 集群监控
"""
import asyncio
from contextlib import asynccontextmanager
from fastapi import FastAPI
from src.config import settings
from src.storage.database import init_db
from src.api.jobs import router as jobs_router
from src.services.scheduler import load_and_schedule, run_resync_loop

@asynccontextmanager
async def lifespan(app: FastAPI):
    await init_db()
    # 仅 scheduler pod（RAY_SCHEDULER_ENABLED=true）启动 APScheduler；CRUD 多副本跳过，
    # 由 scheduler pod 周期重载 DB 收敛改动，避免同一 cron 被多副本重复触发。
    if settings.scheduler_enabled:
        asyncio.create_task(_startup_schedule())
    yield

async def _startup_schedule():
    await asyncio.sleep(5)
    try:
        await load_and_schedule()
    except Exception as e:
        import logging; logging.warning(f"Scheduler init failed: {e}")
    asyncio.create_task(run_resync_loop())

app = FastAPI(title="OntoMind Ray Service", version="1.0.0", lifespan=lifespan)
app.include_router(jobs_router)

@app.get("/health")
async def health():
    return {"status": "ok", "service": "ontomind-ray"}

def main():
    import uvicorn
    uvicorn.run("main:app", host=settings.host, port=settings.port, reload=False)

if __name__ == "__main__":
    main()
