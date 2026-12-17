"""
Notebook CRUD API — MDP Notebook 管理 + Jupyter AI 模型配置
路由前缀: /api/v1/mdp/notebooks

文件隔离方案:
  宿主机目录 /notebooks/{username}/{notebook_id}/{name}.ipynb
  - 每个用户只能看到自己子目录下的 notebook
  - JupyterHub 用户容器只挂载 /notebooks/{username}/ → /home/jovyan/work
  - 删除时精确删除 /notebooks/{username}/{notebook_id}/ 整个目录
"""
import os
import re
import uuid
import json as _json
import shutil
import base64
import logging
import subprocess
from datetime import datetime
from typing import Optional

from fastapi import APIRouter, HTTPException, Request
from sqlalchemy import select, delete as sa_delete
from sqlalchemy.dialects.postgresql import insert as pg_insert
from sqlalchemy.exc import IntegrityError

from src.storage.database import async_session, MdpNotebook, MdpModelConfig
from src.services.server_client import server_client
from src.services import minio_client, notebook_registry
from src.services.time_utils import now_cn
from src.config import settings

logger = logging.getLogger(__name__)

router = APIRouter(prefix="/api/v1/mdp/notebooks", tags=["notebooks"])

# ---------------------------------------------------------------------------
# helpers
# ---------------------------------------------------------------------------

def _parse_model_capabilities(raw) -> list:
    """把模型的 capabilities 字段统一解析为小写字符串列表（可能是 JSON 字符串或数组）。"""
    caps: list = []
    if isinstance(raw, list):
        caps = [str(c).lower() for c in raw]
    elif isinstance(raw, str):
        try:
            parsed = _json.loads(raw)
            if isinstance(parsed, list):
                caps = [str(c).lower() for c in parsed]
            else:
                caps = [raw.strip().lower()]
        except Exception:
            caps = [raw.strip().lower()]
    return caps


def _is_embedding_model(model: dict) -> bool:
    """判断模型是否 embedding：capabilities 含 embedding，或 name/modelId 含 embed。
    与 agent 侧 hermes._is_embedding_model 保持一致，避免 embedding 模型被误当默认对话模型。"""
    if "embedding" in _parse_model_capabilities(model.get("capabilities")):
        return True
    name = " ".join([
        str(model.get("name") or ""),
        str(model.get("modelId") or model.get("model_id") or ""),
    ]).lower()
    return "embed" in name


def _first_chat_model(providers: list) -> tuple:
    """在所有 provider 中找第一个「对话」模型（跳过 embedding 模型），返回 (provider, model)。"""
    for p in providers or []:
        for m in (p.get("models") or []):
            if not _is_embedding_model(m) and m.get("modelId"):
                return p, m
    return None, None


def _decode_jwt_payload(token: str) -> dict:
    """解码 JWT payload（仅提取 claims，不做签名验证）"""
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
    """从请求的 Authorization header 中提取当前用户名（JWT sub 字段）"""
    auth_header = request.headers.get("Authorization", "")
    if not auth_header.startswith("Bearer "):
        return "anonymous"
    token = auth_header[len("Bearer "):]
    payload = _decode_jwt_payload(token)
    username = payload.get("sub", "anonymous")
    # 防止路径穿越
    return re.sub(r"[^\w\-]", "_", str(username)).strip("_") or "anonymous"


def _safe_name(raw: str) -> str:
    """安全的文件名（保留中文）"""
    safe = re.sub(r"[^\w一-鿿\-]", "_", raw)
    return safe.strip("_") or "notebook"


def _to_dict(obj) -> dict:
    """ORM 对象转普通 dict"""
    result = {}
    for c in obj.__table__.columns:
        val = getattr(obj, c.key)
        if isinstance(val, datetime):
            val = val.isoformat()
        result[c.key] = val
    return result


def _notebook_dir(username: str, notebook_id: str) -> str:
    """返回 notebook 文件在宿主机上的绝对路径"""
    return os.path.join(settings.notebooks_dir, username, notebook_id)


def _notebook_ipynb_path(username: str, notebook_id: str, name: str) -> str:
    """返回 .ipynb 文件在宿主机上的绝对路径"""
    return os.path.join(_notebook_dir(username, notebook_id), f"{_safe_name(name)}.ipynb")


def _ensure_dir_owned(directory: str):
    """确保目录及所有父目录（直到 notebooks_dir）属于 jovyan(1000:100)"""
    root = os.path.normpath(settings.notebooks_dir)
    path = os.path.normpath(directory)
    while path and path.startswith(root) and path != root:
        try:
            st = os.stat(path)
            if st.st_uid != 1000 or st.st_gid != 100:
                os.chown(path, 1000, 100)
        except Exception:
            pass
        parent = os.path.dirname(path)
        if parent == path:
            break
        path = parent


def _create_ipynb_file(filepath: str):
    """在宿主机上创建一个空的 .ipynb 文件及父目录，设所有者 jovyan(1000:100)"""
    dirpath = os.path.dirname(filepath)
    os.makedirs(dirpath, exist_ok=True)
    # 确保所有父目录（直到 notebooks_dir）可被 jovyan 写入
    _ensure_dir_owned(dirpath)
    nb = {
        "cells": [],
        "metadata": {},
        "nbformat": 4,
        "nbformat_minor": 5,
    }
    with open(filepath, "w", encoding="utf-8") as f:
        _json.dump(nb, f, ensure_ascii=False)
    try:
        os.chown(filepath, 1000, 100)
    except Exception:
        pass


def _write_project_meta(username: str, notebook_id: str, name: str, created_at: datetime):
    """在工程目录写 project.json + README.md（工程基本信息，首次 push 时随 Git 上源端）"""
    dirpath = _notebook_dir(username, notebook_id)
    os.makedirs(dirpath, exist_ok=True)
    meta = {
        "id": notebook_id,
        "name": name,
        "created_by": username,
        "created_at": created_at.isoformat(),
        "git_path": notebook_id,
    }
    meta_path = os.path.join(dirpath, "project.json")
    with open(meta_path, "w", encoding="utf-8") as f:
        _json.dump(meta, f, ensure_ascii=False, indent=2)
    readme_path = os.path.join(dirpath, "README.md")
    with open(readme_path, "w", encoding="utf-8") as f:
        f.write(f"# {name}\n\n- 创建人: {username}\n- 创建时间: {created_at.strftime('%Y-%m-%d %H:%M:%S')}\n")
    try:
        os.chown(meta_path, 1000, 100)
        os.chown(readme_path, 1000, 100)
    except Exception:
        pass


def _delete_notebook_dir(username: str, notebook_id: str) -> bool:
    """删除宿主机上 notebook 目录（包含 .ipynb 及所有用户开发文件）。

    返回 True 表示删除成功或目录已不存在。
    失败时记录日志但不阻断 API 响应（数据库记录已删除）。
    """
    target = _notebook_dir(username, notebook_id)
    if not os.path.isdir(target):
        logger.info("Notebook directory already gone: %s", target)
        return True

    # 尝试 1：标准 Python 递归删除
    try:
        shutil.rmtree(target)
        logger.info("Deleted notebook directory: %s", target)
        return True
    except Exception as e1:
        logger.warning("shutil.rmtree failed for %s: %s — trying rm -rf", target, e1)

    # 尝试 2：fallback 到系统 rm -rf（处理权限/只读/锁定文件）
    try:
        subprocess.run(["rm", "-rf", target], check=True, timeout=30)
        logger.info("Deleted notebook directory via rm -rf: %s", target)
        return True
    except Exception as e2:
        logger.error("Failed to delete notebook directory %s: %s", target, e2)
        return False


def _notebook_object_prefix(username: str, name: str) -> str:
    """返回 notebook 在 MinIO 中的对象前缀：notebook/{username}/{safe_name}/"""
    return f"{settings.notebook_prefix}/{username}/{_safe_name(name)}"


def _sync_notebook_to_minio(username: str, name: str, notebook_id: str) -> None:
    """把 notebook 本地目录下所有文件写透到 MinIO（create/rename 后调用）"""
    minio_client.upload_dir(_notebook_dir(username, notebook_id), _notebook_object_prefix(username, name))


# ---------------------------------------------------------------------------
# Notebook CRUD
# ---------------------------------------------------------------------------

@router.get("")
async def list_notebooks(
    request: Request,
    tenant_id: Optional[str] = None,
):
    """列出当前用户的所有 Notebook"""
    username = _get_current_user(request)

    async with async_session() as session:
        stmt = select(MdpNotebook).where(
            MdpNotebook.created_by == username
        ).order_by(MdpNotebook.created_at.desc())
        if tenant_id:
            stmt = stmt.where(MdpNotebook.tenant_id == tenant_id)
        result = await session.execute(stmt)
        notebooks = result.scalars().all()
    return {"data": [_to_dict(n) for n in notebooks]}


@router.post("")
async def create_notebook(request: Request, body: dict):
    """创建 Notebook — 在宿主机文件系统创建 .ipynb 文件"""
    username = _get_current_user(request)
    name = body.get("name", "").strip()
    if not name:
        raise HTTPException(status_code=400, detail="name is required")

    # 同名 notebook 唯一约束（DB 层 uq_mdp_notebook_created_by_name），这里提前友好提示
    async with async_session() as session:
        dup = await session.execute(
            select(MdpNotebook.id).where(
                MdpNotebook.created_by == username,
                MdpNotebook.name == name,
            ).limit(1)
        )
        if dup.scalar_one_or_none():
            raise HTTPException(status_code=409, detail="同名 Notebook 已存在，请换个名称")

    notebook_id = uuid.uuid4().hex
    now = now_cn()
    nb_path = _notebook_ipynb_path(username, notebook_id, name)
    # 相对于用户根目录的路径（用于 Ray 调度器定位）
    rel_path = f"{username}/{notebook_id}/{_safe_name(name)}.ipynb"

    # 1) 在宿主机创建 .ipynb 文件
    try:
        _create_ipynb_file(nb_path)
    except Exception as e:
        raise HTTPException(status_code=500, detail=f"无法创建文件: {e}")

    # 1.1) 写工程元信息文件（project.json + README.md，随首次 Git push 上源端）
    try:
        _write_project_meta(username, notebook_id, name, now)
    except Exception as e:
        logger.warning("写工程元信息失败: %s", e)

    # 1.2) 写透到 MinIO（notebook/{username}/{name}/ 前缀）
    try:
        _sync_notebook_to_minio(username, name, notebook_id)
    except Exception as e:
        logger.warning("写透到 MinIO 失败: %s", e)

    # 1.3) 登记到「非结构化数据管理」（幂等，失败不阻断创建）
    try:
        await notebook_registry.register_notebook_dir(username, name, _notebook_dir(username, notebook_id))
    except Exception as e:
        logger.warning("登记到非结构化数据管理失败: %s", e)

    # 2) 写入数据库
    notebook = MdpNotebook(
        id=notebook_id,
        tenant_id=body.get("tenant_id", "default"),
        name=name,
        description=body.get("description", ""),
        jupyter_path=rel_path,
        default_datasource_id=body.get("default_datasource_id"),
        status=body.get("status", "draft"),
        created_by=username,
        created_at=now,
        updated_at=now,
    )

    async with async_session() as session:
        session.add(notebook)
        try:
            await session.commit()
        except IntegrityError:
            await session.rollback()
            raise HTTPException(status_code=409, detail="同名 Notebook 已存在，请换个名称")
        await session.refresh(notebook)

    return {"data": _to_dict(notebook)}


# ⚠️ 静态路由必须在参数化路由 `/{notebook_id}` 之前
@router.get("/default-model-config")
async def get_default_model_config():
    """获取平台默认 LLM 模型配置（无需 notebook_id）"""
    providers = await server_client.get_models()
    active_providers = [p for p in providers if p.get("status", "ACTIVE") == "ACTIVE"]
    if not active_providers:
        raise HTTPException(status_code=500, detail="没有可用的 LLM 模型，请先在平台模型管理中启用模型")

    # 跳过 embedding 模型，选第一个活跃的非 embedding 对话模型（避免 embedding-3 被误当默认对话模型）
    default_provider = None
    default_model = None
    for provider in active_providers:
        for model in (provider.get("models") or []):
            if not _is_embedding_model(model):
                default_provider = provider
                default_model = model
                break
        if default_model is not None:
            break

    if default_model is None:
        raise HTTPException(status_code=500, detail="未找到可用对话模型，请在模型管理中先添加对话模型")

    default_model_id = default_model.get("modelId", "")
    if not default_model_id:
        raise HTTPException(status_code=500, detail="未找到可用模型，请在模型管理中先添加模型")

    return {
        "data": {
            "apiUrl": default_provider.get("apiUrl"),
            "apiKey": default_provider.get("apiKey"),
            "modelId": default_model_id,
            "maxTokens": default_model.get("maxTokens", 65536),
            "ignoreSslErrors": default_provider.get("ignoreSslErrors", False),
        }
    }


@router.get("/{notebook_id}")
async def get_notebook(request: Request, notebook_id: str):
    """获取 Notebook 详情（仅允许创建者查看）"""
    username = _get_current_user(request)

    async with async_session() as session:
        result = await session.execute(
            select(MdpNotebook).where(MdpNotebook.id == notebook_id)
        )
        notebook = result.scalar_one_or_none()
    if not notebook:
        raise HTTPException(status_code=404, detail="notebook not found")
    if notebook.created_by and notebook.created_by != username:
        raise HTTPException(status_code=403, detail="无权访问此 notebook")
    return {"data": _to_dict(notebook)}


@router.put("/{notebook_id}")
async def update_notebook(request: Request, notebook_id: str, body: dict):
    """更新 Notebook name/description/status，name 变更时同步重命名文件"""
    username = _get_current_user(request)

    async with async_session() as session:
        result = await session.execute(
            select(MdpNotebook).where(MdpNotebook.id == notebook_id)
        )
        notebook = result.scalar_one_or_none()
        if not notebook:
            raise HTTPException(status_code=404, detail="notebook not found")
        if notebook.created_by and notebook.created_by != username:
            raise HTTPException(status_code=403, detail="无权修改此 notebook")

        if "name" in body:
            new_name = body["name"].strip()
            if new_name and new_name != notebook.name:
                # 同名 notebook 唯一约束（DB 层 uq_mdp_notebook_created_by_name），这里提前友好提示
                dup = await session.execute(
                    select(MdpNotebook.id).where(
                        MdpNotebook.created_by == username,
                        MdpNotebook.name == new_name,
                        MdpNotebook.id != notebook_id,
                    ).limit(1)
                )
                if dup.scalar_one_or_none():
                    raise HTTPException(status_code=409, detail="同名 Notebook 已存在，请换个名称")
                old_name = notebook.name
                # 重命名文件
                old_path = _notebook_ipynb_path(username, notebook_id, notebook.name)
                new_path = _notebook_ipynb_path(username, notebook_id, new_name)
                try:
                    if os.path.isfile(old_path):
                        os.makedirs(os.path.dirname(new_path), exist_ok=True)
                        os.rename(old_path, new_path)
                except Exception as e:
                    raise HTTPException(status_code=500, detail=f"重命名失败: {e}")
                notebook.name = new_name
                notebook.jupyter_path = f"{username}/{notebook_id}/{_safe_name(new_name)}.ipynb"
                # 同步 MinIO：删除旧前缀，重新上传新前缀
                try:
                    minio_client.delete_prefix(_notebook_object_prefix(username, old_name))
                    _sync_notebook_to_minio(username, new_name, notebook_id)
                except Exception as e:
                    logger.warning("重命名同步 MinIO 失败: %s", e)
                # 同步「非结构化数据管理」登记：注销旧目录、登记新目录
                try:
                    await notebook_registry.unregister_notebook(username, old_name)
                    await notebook_registry.register_notebook_dir(username, new_name, _notebook_dir(username, notebook_id))
                except Exception as e:
                    logger.warning("重命名同步非结构化数据管理失败: %s", e)

        if "description" in body:
            notebook.description = body["description"]
        if "status" in body:
            notebook.status = body["status"]
        if "default_datasource_id" in body:
            notebook.default_datasource_id = body["default_datasource_id"]

        notebook.updated_at = now_cn()
        try:
            await session.commit()
        except IntegrityError:
            await session.rollback()
            raise HTTPException(status_code=409, detail="同名 Notebook 已存在，请换个名称")
        await session.refresh(notebook)

    return {"data": _to_dict(notebook)}


@router.delete("/{notebook_id}")
async def delete_notebook(request: Request, notebook_id: str):
    """删除 Notebook — 数据库记录 + 模型配置 + 宿主机目录"""
    username = _get_current_user(request)

    async with async_session() as session:
        result = await session.execute(
            select(MdpNotebook).where(MdpNotebook.id == notebook_id)
        )
        notebook = result.scalar_one_or_none()
        if not notebook:
            raise HTTPException(status_code=404, detail="notebook not found")
        if notebook.created_by and notebook.created_by != username:
            raise HTTPException(status_code=403, detail="无权删除此 notebook")

        # 删关联的模型配置
        await session.execute(
            sa_delete(MdpModelConfig).where(MdpModelConfig.notebook_id == notebook_id)
        )
        # 删 Notebook 记录
        await session.execute(
            sa_delete(MdpNotebook).where(MdpNotebook.id == notebook_id)
        )
        await session.commit()

    # 同步删除宿主机上的 notebook 目录（包含 .ipynb 及所有用户文件）
    _delete_notebook_dir(username, notebook_id)
    # 同步删除 MinIO 上的对象
    try:
        minio_client.delete_prefix(_notebook_object_prefix(username, notebook.name))
    except Exception as e:
        logger.warning("删除 MinIO 对象失败: %s", e)
    # 同步注销「非结构化数据管理」中的登记记录
    try:
        await notebook_registry.unregister_notebook(username, notebook.name)
    except Exception as e:
        logger.warning("注销非结构化数据管理登记失败: %s", e)

    return {"data": {"deleted": notebook_id}}


@router.post("/batch-delete")
async def batch_delete_notebooks(request: Request, body: dict):
    """批量删除 Notebook — 仅允许删除自己创建的"""
    username = _get_current_user(request)
    ids = body.get("ids", [])
    if not ids:
        raise HTTPException(status_code=400, detail="ids is required")

    deleted = 0
    async with async_session() as session:
        # 先查出所有匹配且属于当前用户的 notebook
        result = await session.execute(
            select(MdpNotebook).where(
                MdpNotebook.id.in_(ids),
                MdpNotebook.created_by == username,
            )
        )
        notebooks = result.scalars().all()

        if notebooks:
            nb_ids = [n.id for n in notebooks]
            # 删关联的模型配置
            await session.execute(
                sa_delete(MdpModelConfig).where(MdpModelConfig.notebook_id.in_(nb_ids))
            )
            # 删 Notebook 记录
            await session.execute(
                sa_delete(MdpNotebook).where(MdpNotebook.id.in_(nb_ids))
            )
            await session.commit()

            # 同步删除宿主机目录 + MinIO 对象
            for nb in notebooks:
                _delete_notebook_dir(username, nb.id)
                try:
                    minio_client.delete_prefix(_notebook_object_prefix(username, nb.name))
                except Exception as e:
                    logger.warning("批量删除 MinIO 对象失败: %s", e)
                try:
                    await notebook_registry.unregister_notebook(username, nb.name)
                except Exception as e:
                    logger.warning("批量注销非结构化数据管理登记失败: %s", e)
            deleted = len(notebooks)

    return {"status": "ok", "deleted": deleted}


@router.get("/{notebook_id}/files")
async def list_notebook_files(request: Request, notebook_id: str):
    """列出 Notebook 工作区中的所有 Python (.py) 文件"""
    username = _get_current_user(request)

    async with async_session() as session:
        result = await session.execute(
            select(MdpNotebook).where(MdpNotebook.id == notebook_id)
        )
        notebook = result.scalar_one_or_none()
    if not notebook:
        raise HTTPException(status_code=404, detail="notebook not found")
    if notebook.created_by and notebook.created_by != username:
        raise HTTPException(status_code=403, detail="无权访问此 notebook")

    files: list[dict] = []
    # 优先从 MinIO 读（notebook/{username}/{name}/ 前缀），name 用子目录相对路径便于区分同名文件
    prefix = _notebook_object_prefix(username, notebook.name)
    try:
        for obj in minio_client.list_objects(prefix):
            key = obj["path"]
            rel = key[len(prefix) + 1:] if key.startswith(prefix + "/") else obj["name"]
            if rel.endswith((".py", ".ipynb")):
                files.append({"name": rel, "path": key})
    except Exception as e:
        logger.warning("从 MinIO 列出文件失败: %s", e)

    # 兜底：MinIO 无数据时回退到本地目录（递归，含子目录 .py，与 MinIO 前缀列举口径一致）
    if not files:
        nb_dir = _notebook_dir(username, notebook_id)
        if os.path.isdir(nb_dir):
            for root, _dirs, fnames in os.walk(nb_dir):
                for f in fnames:
                    if not f.endswith((".py", ".ipynb")):
                        continue
                    fpath = os.path.join(root, f)
                    if not os.path.isfile(fpath):
                        continue
                    rel = os.path.relpath(fpath, nb_dir).replace(os.sep, "/")
                    files.append({"name": rel, "path": f"{username}/{notebook_id}/{rel}"})

    files.sort(key=lambda x: x["name"])
    return {"data": {"files": files}}


# ---------------------------------------------------------------------------
# Notebook 模型配置 (Jupyter AI)
# ---------------------------------------------------------------------------

@router.put("/{notebook_id}/model")
async def set_notebook_model(request: Request, notebook_id: str, body: dict):
    """设置 Notebook 选用的 LLM 模型 (providerId + modelId)"""
    username = _get_current_user(request)
    provider_id = body.get("providerId", "").strip()
    model_id = body.get("modelId", "").strip()
    if not provider_id or not model_id:
        raise HTTPException(status_code=400, detail="providerId and modelId are required")

    async with async_session() as session:
        result = await session.execute(
            select(MdpNotebook).where(MdpNotebook.id == notebook_id)
        )
        notebook = result.scalar_one_or_none()
        if not notebook:
            raise HTTPException(status_code=404, detail="notebook not found")
        if notebook.created_by and notebook.created_by != username:
            raise HTTPException(status_code=403, detail="无权修改此 notebook")

        # upsert: PostgreSQL ON CONFLICT … DO UPDATE
        stmt = (
            pg_insert(MdpModelConfig)
            .values(
                notebook_id=notebook_id,
                provider_id=provider_id,
                model_id=model_id,
                updated_at=now_cn(),
            )
            .on_conflict_do_update(
                index_elements=["notebook_id"],
                set_=dict(
                    provider_id=provider_id,
                    model_id=model_id,
                    updated_at=now_cn(),
                ),
            )
        )
        await session.execute(stmt)
        await session.commit()

    return {"data": {"notebookId": notebook_id, "providerId": provider_id, "modelId": model_id}}


@router.get("/{notebook_id}/model-config")
async def get_notebook_model_config(request: Request, notebook_id: str):
    """获取 Notebook 的 Jupyter AI 模型配置 → { apiUrl, apiKey, modelId, maxTokens }"""
    username = _get_current_user(request)

    # 1) 获取 provider 列表 + 查找 notebook 已配置的 model
    providers = await server_client.get_models()
    providers = [p for p in providers if p.get("status", "ACTIVE") == "ACTIVE"]
    if not providers:
        raise HTTPException(status_code=500, detail="未配置 LLM 模型，请在平台模型管理中先添加模型")

    async with async_session() as session:
        result = await session.execute(
            select(MdpModelConfig).where(MdpModelConfig.notebook_id == notebook_id)
        )
        config = result.scalar_one_or_none()

        if not config:
            # 自动选择第一个可用「对话」模型并持久化（跳过 embedding 模型）
            default_provider, default_model = _first_chat_model(providers)
            if default_provider is None or default_model is None:
                raise HTTPException(status_code=500, detail="未找到可用模型，请在模型管理中先添加模型")
            default_model_id = default_model.get("modelId", "")
            stmt = (
                pg_insert(MdpModelConfig)
                .values(
                    notebook_id=notebook_id,
                    provider_id=default_provider.get("id", ""),
                    model_id=default_model_id,
                    updated_at=now_cn(),
                )
                .on_conflict_do_nothing()
            )
            await session.execute(stmt)
            await session.commit()
            return {
                "data": {
                    "apiUrl": default_provider.get("apiUrl"),
                    "apiKey": default_provider.get("apiKey"),
                    "modelId": default_model_id,
                    "maxTokens": default_model.get("maxTokens", 65536),
                    "ignoreSslErrors": default_provider.get("ignoreSslErrors", False),
                }
            }

    # 2) 在 providers 中找到已配置的 provider
    provider = None
    for p in providers:
        if p.get("id") == config.provider_id:
            provider = p
            break

    if not provider:
        # 已配置的 provider 已删除，回退到第一个「对话」模型
        provider, fallback_model = _first_chat_model(providers)
        fallback_model_id = (fallback_model or {}).get("modelId", "")
        if provider is None or not fallback_model_id:
            raise HTTPException(status_code=500, detail="未找到可用模型，请在模型管理中先添加模型")
        return {
            "data": {
                "apiUrl": provider.get("apiUrl"),
                "apiKey": provider.get("apiKey"),
                "modelId": fallback_model_id,
                "maxTokens": (fallback_model or {}).get("maxTokens", 65536),
                "ignoreSslErrors": provider.get("ignoreSslErrors", False),
            }
        }

    # 3) 在 provider 的 models 列表中找到对应模型，获取 maxTokens
    max_tokens = 65536
    for m in provider.get("models", []):
        if m.get("modelId") == config.model_id:
            max_tokens = m.get("maxTokens") or max_tokens
            break

    return {
        "data": {
            "apiUrl": provider.get("apiUrl"),
            "apiKey": provider.get("apiKey"),
            "modelId": config.model_id,
            "maxTokens": max_tokens,
            "ignoreSslErrors": provider.get("ignoreSslErrors", False),
        }
    }
