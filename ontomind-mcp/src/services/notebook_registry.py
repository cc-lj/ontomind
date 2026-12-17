"""
Notebook 文件登记：把 MinIO 中的 notebook 对象登记到「非结构化数据管理」

「非结构化数据管理」读取的是 FileUpload + Folder 两张表（而非直接扫 MinIO）。
notebook 文件由 mcp/ray 直接写 MinIO（不经过平台上传接口），因此不会出现在
文件管理器里。这里在 create/rename/delete 及增量同步时，调用 ontomind-server 的
  POST /file-uploads/register           —— 登记（幂等，按 storagePath 去重）
  DELETE /file-uploads/by-storage-prefix —— 注销（仅删 DB 记录，不删物理对象）
使 notebook 文件出现在「非结构化数据管理」目录树中。

目录映射（每个 notebook 一个文件夹，平铺）：
  MinIO 前缀 notebook/{username}/{safe_name}/  →  目录路径 /notebook/{username}/{safe_name}
  storagePath = notebook/{username}/{safe_name}/{rel_path}
  originalFilename = 文件名（basename）

跳过 Jupyter 内部 .ipynb_checkpoints 目录（崩溃恢复快照，非用户内容）。
所有方法容错：登记失败只记日志，不抛异常打断主流程（登记仅是可见性增强）。
"""
import os
import re
import logging

from src.config import settings
from src.services.server_client import server_client

logger = logging.getLogger(__name__)


def _safe_name(raw: str) -> str:
    """与 notebook.py / notebook_syncer.py 一致的安全名称编码（保留中文）"""
    safe = re.sub(r"[^\w一-鿿\-]", "_", raw)
    return safe.strip("_") or "notebook"


def object_prefix(username: str, name: str) -> str:
    """notebook 在 MinIO 中的对象前缀（不含末尾 /）"""
    return f"{settings.notebook_prefix}/{username}/{_safe_name(name)}"


def tenant_path(username: str, name: str) -> str:
    """「非结构化数据管理」中的目录导航路径"""
    return f"/{object_prefix(username, name)}"


def _is_checkpoint(rel_path: str) -> bool:
    """跳过 Jupyter 内部 .ipynb_checkpoints 目录"""
    return rel_path == ".ipynb_checkpoints" or rel_path.startswith(".ipynb_checkpoints/")


async def register_notebook_file(username: str, name: str, rel_path: str, fpath: str) -> bool:
    """登记单个 notebook 文件，成功返回 True；失败只记日志并返回 False"""
    if not settings.notebook_register_enabled:
        return False
    if _is_checkpoint(rel_path):
        return False
    try:
        size = os.path.getsize(fpath)
        storage_path = f"{object_prefix(username, name)}/{rel_path}"
        await server_client.register_file(
            os.path.basename(rel_path), size, storage_path, tenant_path(username, name)
        )
        return True
    except Exception as e:
        logger.warning("登记 notebook 文件失败 %s: %s", fpath, e)
        return False


async def register_notebook_dir(username: str, name: str, local_dir: str) -> int:
    """登记本地 notebook 目录下所有文件，返回成功登记数（跳过 checkpoints）"""
    if not settings.notebook_register_enabled:
        return 0
    if not os.path.isdir(local_dir):
        return 0
    registered = 0
    for root, _dirs, files in os.walk(local_dir):
        for fname in files:
            fpath = os.path.join(root, fname)
            rel = os.path.relpath(fpath, local_dir).replace(os.sep, "/")
            if await register_notebook_file(username, name, rel, fpath):
                registered += 1
    return registered


async def unregister_notebook_file(username: str, name: str, rel_path: str) -> int:
    """注销单个 notebook 文件的登记记录，返回删除记录数"""
    if not settings.notebook_register_enabled:
        return 0
    try:
        return await server_client.delete_registered_files_by_prefix(
            f"{object_prefix(username, name)}/{rel_path}"
        )
    except Exception as e:
        logger.warning("注销 notebook 文件登记失败 %s: %s", rel_path, e)
        return 0


async def unregister_notebook(username: str, name: str) -> int:
    """注销 notebook 在「非结构化数据管理」中的全部登记记录（仅删 DB 记录）

    同时删除该 notebook 对应的目录占位记录（/notebook/{username}/{safe_name}），
    否则「非结构化数据管理」目录树会残留空文件夹。
    """
    if not settings.notebook_register_enabled:
        return 0
    deleted = 0
    try:
        # 末尾 / 限定，避免误删 safe_name 互为前缀的兄弟 notebook（如 "a" vs "ab"）
        deleted = await server_client.delete_registered_files_by_prefix(
            f"{object_prefix(username, name)}/"
        )
    except Exception as e:
        logger.warning("注销 notebook 登记记录失败 %s/%s: %s", username, name, e)

    # 删除目录占位（幂等；文件记录已删，目录为空，无需迁移）
    try:
        await server_client.delete_folder_by_path(tenant_path(username, name))
    except Exception as e:
        logger.warning("注销 notebook 目录占位失败 %s/%s: %s", username, name, e)
    return deleted
