"""
Notebook 文件增量同步：本地共享卷 → MinIO

补齐「交互式编辑不回写 MinIO」的 gap：JupyterHub/JupyterLab 里用户对
notebook 的实时编辑只落在共享卷上，这里周期扫描本地
/notebooks/{username}/{notebook_id}/，把新增/修改的文件上传到
MinIO 的 notebook/{username}/{safe_name}/ 前缀。

由 main.py 的 lifespan 启动后台任务，按 settings.notebook_sync_interval_seconds
周期执行。增量判断：本地 mtime 比 MinIO 对象 last_modified 更新才上传。

双向同步：
- 新增/修改：本地 mtime 比 MinIO 更新则上传。
- 删除：本地已不存在的文件，同步删除 MinIO 对象（受
  notebook_sync_delete_enabled 开关控制）。仅当本地目录存在时才做删除对比，
  避免 volume 重建时把 MinIO 里的持久副本误删。
  删除整个 notebook 仍由 mcp 的 delete 接口负责。
"""
import os
import re
import asyncio
import logging

from sqlalchemy import select

from src.config import settings
from src.services import minio_client, notebook_registry
from src.storage.database import async_session, MdpNotebook

logger = logging.getLogger(__name__)

# 首次启动全量登记开关：MinIO 已有对象但本地 mtime 不更新时，增量同步不会触发上传，
# 也就不会登记。首次循环额外做一轮全量登记，覆盖「存量对象未登记」的 bootstrap 场景。
_registration_bootstrapped = False


def _safe_name(raw: str) -> str:
    """与 notebook.py 一致的安全名称编码（保留中文）"""
    safe = re.sub(r"[^\w一-鿿\-]", "_", raw)
    return safe.strip("_") or "notebook"


async def _sync_one_notebook(username: str, notebook_id: str, name: str) -> dict:
    """同步单个 notebook 目录，返回 {"uploaded": n, "deleted": m}

    删除同步安全性：仅当本地目录存在时才对比删除。若本地目录整个缺失
    （volume 重建等），MinIO 是唯一持久副本，此时不据此删除任何对象。
    """
    stats = {"uploaded": 0, "deleted": 0}
    local_dir = os.path.join(settings.notebooks_dir, username, notebook_id)
    if not os.path.isdir(local_dir):
        return stats

    prefix = f"{settings.notebook_prefix}/{username}/{_safe_name(name)}"

    # 1) 收集本地文件（相对路径 -> 绝对路径）
    local_files: dict[str, str] = {}
    for root, _dirs, files in os.walk(local_dir):
        for fname in files:
            fpath = os.path.join(root, fname)
            rel = os.path.relpath(fpath, local_dir).replace(os.sep, "/")
            local_files[rel] = fpath

    # 2) 新增/修改：本地比 MinIO 更新则上传
    for rel, fpath in local_files.items():
        try:
            local_mtime = os.path.getmtime(fpath)
        except OSError:
            continue
        object_key = f"{prefix}/{rel}"
        obj_mtime = minio_client.stat_object(object_key)
        if obj_mtime is None or local_mtime > obj_mtime:
            if minio_client.upload_file(fpath, object_key):
                stats["uploaded"] += 1
                # 同步登记到「非结构化数据管理」（幂等，登记失败不影响同步）
                await notebook_registry.register_notebook_file(username, name, rel, fpath)

    # 3) 删除：MinIO 里存在但本地已不存在的文件，删除 MinIO 对象
    if settings.notebook_sync_delete_enabled:
        # 用 prefix + "/" 限定，避免把同用户名下其他 notebook（name 前缀相同）误删
        list_prefix = prefix + "/"
        for obj in minio_client.list_objects(list_prefix):
            rel = obj["path"][len(list_prefix):]
            if rel not in local_files:
                if minio_client.delete_object(obj["path"]):
                    stats["deleted"] += 1
                    # 同步注销「非结构化数据管理」中的登记记录
                    await notebook_registry.unregister_notebook_file(username, name, rel)

    return stats


async def sync_once() -> dict:
    """执行一轮全量增量同步，返回 {uploaded, deleted, skipped}"""
    global _registration_bootstrapped
    stats = {"uploaded": 0, "deleted": 0, "skipped": 0}
    if not minio_client.is_reachable():
        logger.debug("Notebook 同步跳过：MinIO 不可达")
        return stats

    async with async_session() as session:
        result = await session.execute(select(MdpNotebook))
        notebooks = result.scalars().all()

    for nb in notebooks:
        username = nb.created_by or "anonymous"
        try:
            delta = await _sync_one_notebook(username, nb.id, nb.name)
            stats["uploaded"] += delta["uploaded"]
            stats["deleted"] += delta["deleted"]
            # 首次循环：全量登记一次，覆盖 MinIO 已有对象但未登记的存量
            if not _registration_bootstrapped:
                await notebook_registry.register_notebook_dir(
                    username, nb.name, os.path.join(settings.notebooks_dir, username, nb.id)
                )
        except Exception as e:
            logger.warning("同步 notebook %s 失败: %s", nb.id, e)
            stats["skipped"] += 1

    _registration_bootstrapped = True

    if stats["uploaded"] or stats["deleted"]:
        logger.info(
            "Notebook 增量同步：上传 %d 个文件，删除 %d 个文件",
            stats["uploaded"], stats["deleted"],
        )
    return stats


async def sync_loop() -> None:
    """后台同步循环（由 lifespan 启动，永不退出）"""
    interval = settings.notebook_sync_interval_seconds
    logger.info("Notebook 增量同步启动，间隔 %ds", interval)
    while True:
        try:
            await sync_once()
        except Exception as e:
            logger.warning("Notebook 同步循环异常: %s", e)
        await asyncio.sleep(interval)
