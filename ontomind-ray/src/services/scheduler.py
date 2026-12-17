"""
APScheduler Cron 调度器 — 定时执行 Ray Job
"""
import asyncio
import httpx
import os
import re
from src.services.time_utils import now_cn
from apscheduler.schedulers.asyncio import AsyncIOScheduler
from apscheduler.triggers.cron import CronTrigger
from loguru import logger
from sqlalchemy import select
from src.config import settings
from src.storage.database import async_session, MdpRayJob, MdpNotebook
from src.services import minio_client

scheduler = AsyncIOScheduler()

# 已加入调度器的 job → cron 表达式映射，供 resync 精确判断「新增/变更/移除」，
# 避免对未变更 job 反复 replace_existing 导致 CronTrigger 下次触发时间漂移。
_scheduled_cron: dict[str, str] = {}


def _safe_name(raw: str) -> str:
    """与 mcp 侧一致的 notebook 名称安全编码（保留中文）"""
    safe = re.sub(r"[^\w一-鿿\-]", "_", raw)
    return safe.strip("_") or "notebook"


def _resolve_notebook_path(username: str, safe_name: str, notebook_id: str, script_path: str, job_id: str) -> str:
    """解析要执行的 notebook/script 路径：本地优先，MinIO 兜底。

    - 本地（共享卷）存在时，返回本地相对路径 {username}/{notebook_id}/{rel}，
      即用户在 JupyterHub 交互式编辑后的最新版本。
    - 本地缺失时（容器重建 / 迁移后），从 MinIO 下载到 _jobs/{job_id}/ 暂存目录，
      返回 _jobs/{job_id}/{rel} 相对路径。
    executor 通过 /home/jovyan/work 映射到共享卷根目录，两种路径都能直接执行。

    script_path 由 list_notebook_files 下发，可能为三种形态：
      a) MinIO 全 key：  notebook/{username}/{safe_name}/{rel...}
      b) 本地相对路径：  {username}/{notebook_id}/{rel...}（MinIO 无数据时的兜底）
      c) 裸文件名：      {rel}
    统一提取「notebook 目录内的相对路径 rel（含子目录）」，避免旧实现只取
    basename 把子目录弄丢，导致 MinIO key 拼错、下载失败。
    """
    if script_path:
        p = script_path.strip("/")
        minio_prefix = f"{settings.notebook_prefix}/{username}/{safe_name}/"
        local_prefix = f"{username}/{notebook_id}/"
        if p.startswith(minio_prefix):
            rel = p[len(minio_prefix):]
        elif p.startswith(local_prefix):
            rel = p[len(local_prefix):]
        else:
            rel = p.rsplit("/", 1)[-1]
        rel = rel.strip("/") or f"{safe_name}.ipynb"
    else:
        rel = f"{safe_name}.ipynb"

    # 防路径穿越：rel 只能是 notebook 目录内的相对路径（拒绝 ".." 组件）。
    # script_path 由前端下拉下发，正常为 MinIO key / 本地相对路径，但 API 层不校验，
    # 直接拼进 os.path.join / fget_object 的本地落盘路径前必须先归一化并拒绝穿越。
    rel_parts = [seg for seg in rel.split("/") if seg and seg != "."]
    if any(seg == ".." for seg in rel_parts):
        raise Exception(f"非法脚本路径（含路径穿越）: {script_path}")
    rel = "/".join(rel_parts) or f"{safe_name}.ipynb"

    # 1) 本地优先
    local_rel = f"{username}/{notebook_id}/{rel}"
    if os.path.isfile(os.path.join(settings.notebooks_dir, local_rel)):
        return local_rel

    # 2) MinIO 兜底
    object_key = f"{settings.notebook_prefix}/{username}/{safe_name}/{rel}"
    job_dir = f"_jobs/{job_id}"
    local_path = os.path.join(settings.notebooks_dir, job_dir, rel)
    if not minio_client.download_to(object_key, local_path):
        raise Exception(f"本地文件缺失且从 MinIO 下载失败: {object_key}")
    return f"{job_dir}/{rel}"


async def execute_job(job_id: str):
    """执行单个 Ray Job — 通过 papermill executor 执行用户卷中的 notebook"""
    import json as _json

    async with async_session() as session:
        result = await session.execute(select(MdpRayJob).where(MdpRayJob.id == job_id))
        job = result.scalar_one_or_none()
        if not job:
            return

        job.status = "running"
        job.started_at = now_cn()
        job.progress = 0
        # 清掉上一次运行的输出/错误/完成时间，避免旧结果残留，导致详情页
        # 出现「已完成 + 旧错误信息 + 旧执行结果」同时展示的矛盾状态
        job.error_message = None
        job.result_json = None
        job.completed_at = None
        await session.commit()

        try:
            # 从数据库获取 notebook（用 username + name 构造 MinIO key）
            nb_result = await session.execute(
                select(MdpNotebook).where(MdpNotebook.id == job.notebook_id)
            )
            nb = nb_result.scalar_one_or_none()
            if not nb:
                raise Exception("notebook not found")

            params = {}
            if job.parameters_json:
                params = _json.loads(job.parameters_json)

            job.progress = 30
            await session.commit()

            # 解析执行路径：本地优先（交互式编辑最新版本），MinIO 兜底
            username = nb.created_by or "anonymous"
            safe = _safe_name(nb.name)
            exec_rel_path = _resolve_notebook_path(username, safe, nb.id, job.script_path, job.id)

            payload = {"path": exec_rel_path, "params": params}
            if job.script_path:
                payload["script_path"] = exec_rel_path
            async with httpx.AsyncClient(timeout=600.0) as client:
                resp = await client.post(
                    f"{settings.notebook_executor_url}/execute",
                    json=payload
                )
                exec_result = resp.json()
                if exec_result.get("ok"):
                    job.status = "completed"
                    job.progress = 100
                    job.result_json = _json.dumps({"output": exec_result.get("stdout", "")}, ensure_ascii=False)
                else:
                    job.status = "failed"
                    job.error_message = exec_result.get("stderr", "Unknown error")

            job.completed_at = now_cn()
        except Exception as e:
            job.status = "failed"
            job.error_message = str(e)
            logger.error(f"Ray job {job_id} failed: {e}")
        finally:
            await session.commit()


async def _load_jobs_from_db() -> dict[str, str]:
    """返回 DB 中所有启用定时任务的 {job_id: cron_expr}"""
    async with async_session() as session:
        result = await session.execute(
            select(MdpRayJob).where(
                MdpRayJob.schedule_enabled == True,
                MdpRayJob.schedule_cron.isnot(None),
            )
        )
        return {job.id: job.schedule_cron for job in result.scalars().all()}


def _apply_job(job_id: str, cron_expr: str):
    """新增/更新单个 job 的调度（幂等，记录 cron 供 resync 比对）"""
    try:
        scheduler.add_job(
            execute_job,
            CronTrigger.from_crontab(cron_expr),
            args=[job_id],
            id=job_id,
            replace_existing=True,
        )
        _scheduled_cron[job_id] = cron_expr
    except Exception as e:
        logger.warning(f"Failed to schedule job {job_id}: {e}")


def _remove_job(job_id: str):
    """从调度器移除 job 并同步记录"""
    try:
        scheduler.remove_job(job_id)
    except Exception:
        pass
    _scheduled_cron.pop(job_id, None)


async def resync_jobs():
    """全量收敛 DB 定时任务到 APScheduler：新增/变更重加，移除停用/删除；未变更不重加（防触发时间漂移）"""
    db_jobs = await _load_jobs_from_db()
    # 移除：DB 已删除/停用的旧 job
    for job_id in list(_scheduled_cron.keys()):
        if job_id not in db_jobs:
            _remove_job(job_id)
    # 新增 / cron 变更
    for job_id, cron_expr in db_jobs.items():
        if _scheduled_cron.get(job_id) != cron_expr:
            _apply_job(job_id, cron_expr)


async def load_and_schedule():
    """启动时从 DB 加载所有启用的定时任务并启动调度器"""
    await resync_jobs()
    scheduler.start()


async def run_resync_loop():
    """周期性从 DB 重载定时任务，收敛 CRUD 副本的改动（多副本下仅 scheduler pod 运行此循环）。

    自愈：若启动时 DB 未就绪导致首次 load 失败、调度器未启动，这里补 start() 后再重载。
    """
    while True:
        await asyncio.sleep(settings.scheduler_resync_seconds)
        try:
            if not scheduler.running:
                scheduler.start()
            await resync_jobs()
        except Exception as e:
            logger.warning(f"Scheduler resync failed: {e}")


async def reschedule_job(job_id: str, cron_expr: str):
    """动态添加/更新定时任务（CRUD 内联调用；多副本 CRUD pod 未启调度器时为无害 no-op）"""
    _apply_job(job_id, cron_expr)


async def remove_job_schedule(job_id: str):
    """移除定时任务"""
    _remove_job(job_id)
