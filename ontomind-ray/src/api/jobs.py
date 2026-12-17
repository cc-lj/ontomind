"""
Ray Job API — CRUD + 调度 + 集群状态
"""
import uuid
import re
import base64
import json as _json
import httpx
from datetime import datetime
from fastapi import APIRouter, HTTPException, Query, Request
from sqlalchemy import select, update, delete
from src.storage.database import async_session, MdpRayJob
from src.services.time_utils import now_cn
from src.config import settings

router = APIRouter(prefix="/api/v1/mdp/jobs", tags=["jobs"])


# ---------------------------------------------------------------------------
# helpers
# ---------------------------------------------------------------------------

def _decode_jwt_payload(token: str) -> dict:
    """解码 JWT payload（仅提取 claims）"""
    try:
        parts = token.split(".")
        if len(parts) != 3:
            return {}
        payload_b64 = parts[1]
        payload_b64 += "=" * ((4 - len(payload_b64) % 4) % 4)
        decoded = base64.urlsafe_b64decode(payload_b64)
        return _json.loads(decoded)
    except Exception:
        return {}


def _get_current_user(request: Request) -> str:
    """从 Authorization header 提取当前用户名"""
    auth_header = request.headers.get("Authorization", "")
    if not auth_header.startswith("Bearer "):
        return "anonymous"
    token = auth_header[len("Bearer "):]
    payload = _decode_jwt_payload(token)
    username = payload.get("sub", "anonymous")
    return re.sub(r"[^\w\-]", "_", str(username)).strip("_") or "anonymous"


def _job_to_dict(row) -> dict:
    d = {c.name: getattr(row, c.name) for c in row.__table__.columns}
    for k, v in d.items():
        if isinstance(v, datetime):
            d[k] = v.isoformat()
    return d


# ---------------------------------------------------------------------------
# endpoints
# ---------------------------------------------------------------------------

@router.get("")
async def list_jobs(
    request: Request,
    tenant_id: str = Query(default="default"),
    status: str = Query(default=None),
    page: int = Query(default=0),
    size: int = Query(default=20),
):
    """列出当前用户的作业"""
    username = _get_current_user(request)

    async with async_session() as session:
        stmt = select(MdpRayJob).where(
            MdpRayJob.tenant_id == tenant_id,
            MdpRayJob.created_by == username,
        )
        if status:
            stmt = stmt.where(MdpRayJob.status == status)
        stmt = stmt.order_by(MdpRayJob.created_at.desc()).offset(page * size).limit(size)
        result = await session.execute(stmt)
        rows = result.scalars().all()
        jobs = [_job_to_dict(row) for row in rows]
        return {"data": jobs}


@router.post("")
async def create_job(request: Request, body: dict):
    """创建作业"""
    username = _get_current_user(request)
    job_id = str(uuid.uuid4())[:12]
    async with async_session() as session:
        job = MdpRayJob(
            id=job_id,
            tenant_id=body.get("tenantId", "default"),
            name=body["name"],
            notebook_id=body.get("notebookId"),
            script_path=body.get("scriptPath"),
            schedule_cron=body.get("scheduleCron"),
            schedule_enabled=bool(body.get("scheduleCron")),
            created_by=username,
            created_at=now_cn(),
            updated_at=now_cn(),
        )
        session.add(job)
        await session.commit()

    # 如果指定了 cron，立即加入调度器
    if job.schedule_cron:
        from src.services.scheduler import reschedule_job
        await reschedule_job(job_id, job.schedule_cron)

    return {"data": {"id": job_id, "name": body["name"]}}


@router.get("/{job_id}")
async def get_job(request: Request, job_id: str):
    """获取作业详情（仅允许创建者查看）"""
    username = _get_current_user(request)

    async with async_session() as session:
        result = await session.execute(select(MdpRayJob).where(MdpRayJob.id == job_id))
        job = result.scalar_one_or_none()
        if not job:
            raise HTTPException(status_code=404, detail="Job not found")
        if job.created_by and job.created_by != username:
            raise HTTPException(status_code=403, detail="无权查看此任务")
        return {"data": _job_to_dict(job)}


@router.put("/{job_id}")
async def update_job(request: Request, job_id: str, body: dict):
    """更新作业配置（名称 / Notebook / 具体作业）"""
    username = _get_current_user(request)
    async with async_session() as session:
        result = await session.execute(select(MdpRayJob).where(MdpRayJob.id == job_id))
        job = result.scalar_one_or_none()
        if not job:
            raise HTTPException(status_code=404, detail="Job not found")
        if job.created_by and job.created_by != username:
            raise HTTPException(status_code=403, detail="无权修改此任务")

        if "name" in body:
            job.name = body["name"]
        if "notebookId" in body:
            job.notebook_id = body["notebookId"]
        if "scriptPath" in body:
            job.script_path = body["scriptPath"]
        if "scheduleCron" in body:
            job.schedule_cron = body["scheduleCron"]
            job.schedule_enabled = bool(body["scheduleCron"])
        await session.commit()

    # 同步调度器
    if body.get("scheduleCron"):
        from src.services.scheduler import reschedule_job
        await reschedule_job(job_id, body["scheduleCron"])

    return {"status": "ok"}


@router.post("/{job_id}/trigger")
async def trigger_job(request: Request, job_id: str):
    """手动触发任务执行（不等 Cron）"""
    username = _get_current_user(request)
    from src.services.scheduler import execute_job
    import asyncio

    async with async_session() as session:
        result = await session.execute(select(MdpRayJob).where(MdpRayJob.id == job_id))
        job = result.scalar_one_or_none()
        if not job:
            raise HTTPException(status_code=404)
        if job.created_by and job.created_by != username:
            raise HTTPException(status_code=403)
    asyncio.create_task(execute_job(job_id))
    return {"status": "ok", "message": "job triggered"}


@router.post("/{job_id}/cancel")
async def cancel_job(request: Request, job_id: str):
    """取消运行中的作业"""
    username = _get_current_user(request)
    async with async_session() as session:
        result = await session.execute(select(MdpRayJob).where(MdpRayJob.id == job_id))
        job = result.scalar_one_or_none()
        if not job:
            raise HTTPException(status_code=404)
        if job.created_by and job.created_by != username:
            raise HTTPException(status_code=403)
        job.status = "cancelled"
        await session.commit()
        return {"status": "ok"}


@router.delete("/{job_id}")
async def delete_job(request: Request, job_id: str):
    """删除作业（仅允许创建者）"""
    username = _get_current_user(request)
    async with async_session() as session:
        result = await session.execute(select(MdpRayJob).where(MdpRayJob.id == job_id))
        job = result.scalar_one_or_none()
        if not job:
            raise HTTPException(status_code=404, detail="Job not found")
        if job.created_by and job.created_by != username:
            raise HTTPException(status_code=403, detail="无权删除此任务")
        await session.execute(delete(MdpRayJob).where(MdpRayJob.id == job_id))
        await session.commit()
        return {"status": "ok"}


@router.post("/batch-delete")
async def batch_delete_jobs(request: Request, body: dict):
    """批量删除任务（仅允许删除自己创建的）"""
    username = _get_current_user(request)
    ids = body.get("ids", [])
    if not ids:
        raise HTTPException(status_code=400, detail="ids is required")
    async with async_session() as session:
        await session.execute(
            delete(MdpRayJob).where(
                MdpRayJob.id.in_(ids),
                MdpRayJob.created_by == username,
            )
        )
        await session.commit()
        return {"status": "ok", "deleted": len(ids)}


@router.put("/{job_id}/schedule")
async def set_schedule(request: Request, job_id: str, body: dict):
    """设置定时调度"""
    username = _get_current_user(request)
    cron = body.get("scheduleCron", body.get("cron"))
    async with async_session() as session:
        result = await session.execute(select(MdpRayJob).where(MdpRayJob.id == job_id))
        job = result.scalar_one_or_none()
        if not job:
            raise HTTPException(status_code=404)
        if job.created_by and job.created_by != username:
            raise HTTPException(status_code=403)
        job.schedule_cron = cron
        job.schedule_enabled = True
        if body.get("parameters"):
            job.parameters_json = body["parameters"]
        await session.commit()

    # 同步更新 APScheduler，避免重启才生效
    if cron:
        from src.services.scheduler import reschedule_job
        await reschedule_job(job_id, cron)

    return {"status": "ok"}


@router.delete("/{job_id}/schedule")
async def remove_schedule(request: Request, job_id: str):
    """取消定时调度"""
    username = _get_current_user(request)
    async with async_session() as session:
        result = await session.execute(select(MdpRayJob).where(MdpRayJob.id == job_id))
        job = result.scalar_one_or_none()
        if not job:
            raise HTTPException(status_code=404)
        if job.created_by and job.created_by != username:
            raise HTTPException(status_code=403)
        job.schedule_enabled = False
        job.schedule_cron = None
        await session.commit()

    # 从 APScheduler 移除，立即生效
    from src.services.scheduler import remove_job_schedule
    await remove_job_schedule(job_id)

    return {"status": "ok"}


@router.get("/ray/cluster")
async def cluster_status():
    """Ray 集群状态"""
    try:
        async with httpx.AsyncClient(timeout=5.0) as client:
            resp = await client.get(f"{settings.ray_api_url}/api/jobs/")
            return {"status": "connected", "ray_version": "2.55.1"}
    except Exception:
        return {"status": "disconnected", "note": "Ray in Jupyter local mode"}
