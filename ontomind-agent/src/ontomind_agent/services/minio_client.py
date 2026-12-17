"""
MinIO 对象存储客户端（S3 兼容）

用于 Agent 对话过程中生成文件的持久化：上传到 ontomind-files 桶的
agent-chat/{username}/{session_id}/{filename} 前缀下，并提供流式下载与列举。

所有方法都做容错处理：MinIO 未启用或调用失败时返回 None / False / 空列表，
由调用方降级为本地文件行为，不抛异常打断主流程。
"""
from __future__ import annotations

import io
import os
from typing import Optional

from minio import Minio
from minio.error import S3Error

from src.ontomind_agent.config import get_settings
from src.ontomind_agent.utils.logger import logger

_client: Optional[Minio] = None
_bucket_checked = False


def _get_client() -> Optional[Minio]:
    """获取（惰性创建的）MinIO 客户端；未启用时返回 None"""
    global _client
    settings = get_settings()
    if not settings.minio_enabled:
        return None
    if _client is None:
        endpoint = settings.agent_minio_endpoint
        # Minio() 构造函数要求不带 scheme 的 host[:port]
        if "://" in endpoint:
            endpoint = endpoint.split("://", 1)[1]
        _client = Minio(
            endpoint,
            access_key=settings.agent_minio_access_key,
            secret_key=settings.agent_minio_secret_key,
            secure=settings.agent_minio_secure,
        )
    return _client


def _ensure_bucket(client: Minio, bucket: str) -> None:
    """确保桶存在（幂等）"""
    global _bucket_checked
    if _bucket_checked:
        return
    try:
        if not client.bucket_exists(bucket):
            client.make_bucket(bucket)
            logger.info(f"MinIO: 创建 bucket '{bucket}'")
        _bucket_checked = True
    except S3Error as e:
        logger.warning(f"MinIO: 检查/创建 bucket '{bucket}' 失败: {e}")


def upload_file(local_path: str, object_key: str) -> bool:
    """上传本地文件到 MinIO，成功返回 True，失败返回 False（不抛异常）"""
    client = _get_client()
    if client is None:
        return False
    settings = get_settings()
    try:
        _ensure_bucket(client, settings.agent_minio_bucket)
        client.fput_object(settings.agent_minio_bucket, object_key, local_path)
        logger.info(f"MinIO: 上传成功 {local_path} -> {settings.agent_minio_bucket}/{object_key}")
        return True
    except S3Error as e:
        logger.warning(f"MinIO: 上传失败 {local_path} -> {object_key}: {e}")
        return False


def download_file(object_key: str, local_path: str) -> bool:
    """从 MinIO 下载对象到本地文件，成功返回 True，失败返回 False（不抛异常）"""
    client = _get_client()
    if client is None:
        return False
    settings = get_settings()
    try:
        _ensure_bucket(client, settings.agent_minio_bucket)
        os.makedirs(os.path.dirname(local_path), exist_ok=True)
        client.fget_object(settings.agent_minio_bucket, object_key, local_path)
        logger.info(f"MinIO: 下载成功 {object_key} -> {local_path}")
        return True
    except S3Error as e:
        logger.warning(f"MinIO: 下载失败 {object_key} -> {local_path}: {e}")
        return False


def stat_object(object_key: str):
    """获取对象元数据（ObjectStat），失败返回 None"""
    client = _get_client()
    if client is None:
        return None
    settings = get_settings()
    try:
        return client.stat_object(settings.agent_minio_bucket, object_key)
    except S3Error as e:
        logger.warning(f"MinIO: stat 失败 {object_key}: {e}")
        return None


def get_object(object_key: str):
    """获取对象响应体（urllib3 响应，含 .stream()/.close()），失败返回 None"""
    client = _get_client()
    if client is None:
        return None
    settings = get_settings()
    try:
        return client.get_object(settings.agent_minio_bucket, object_key)
    except S3Error as e:
        logger.warning(f"MinIO: 读取失败 {object_key}: {e}")
        return None


def list_objects(prefix: str, max_keys: int = 1000) -> list[dict]:
    """列出指定前缀下的对象，返回 [{name, path, size, modified}]，失败返回空列表"""
    client = _get_client()
    if client is None:
        return []
    settings = get_settings()
    result = []
    try:
        for obj in client.list_objects(settings.agent_minio_bucket, prefix=prefix, recursive=True):
            result.append({
                "name": obj.object_name.rsplit("/", 1)[-1],
                "path": obj.object_name,
                "size": obj.size,
                "modified": obj.last_modified.isoformat() if obj.last_modified else "",
            })
            if len(result) >= max_keys:
                break
    except S3Error as e:
        logger.warning(f"MinIO: 列举失败 prefix={prefix}: {e}")
    return result


# ── 技能持久化（对象存储作为上传技能的持久副本，容器重建/卷丢失后仍可恢复）──
# 对象 key 约定: agent-skills/{skill_name}/{skill目录内相对路径}
SKILL_PREFIX = "agent-skills"


def _skill_object_prefix(skill_name: str) -> str:
    return f"{SKILL_PREFIX}/{skill_name}/"


def ensure_skill_prefix() -> bool:
    """确保 agent-skills/ 占位对象存在。

    S3/MinIO 无「目录」概念，用零字节占位对象（key 以 / 结尾）模拟文件夹，
    使控制台在未上传任何技能时也能显示 agent-skills/ 目录。幂等，成功返回 True。
    """
    client = _get_client()
    if client is None:
        return False
    settings = get_settings()
    marker = f"{SKILL_PREFIX}/"
    try:
        _ensure_bucket(client, settings.agent_minio_bucket)
        try:
            client.stat_object(settings.agent_minio_bucket, marker)
            return True  # 已存在，跳过
        except S3Error:
            pass
        client.put_object(settings.agent_minio_bucket, marker, io.BytesIO(b""), length=0)
        logger.info(f"MinIO: 创建技能目录占位对象 {marker}")
        return True
    except S3Error as e:
        logger.warning(f"MinIO: 创建技能目录占位对象失败: {e}")
        return False


def upload_skill_dir(skill_name: str, local_dir: str) -> int:
    """上传技能目录下所有文件到 MinIO，返回成功上传的文件数（失败返回 0）"""
    client = _get_client()
    if client is None:
        return 0
    settings = get_settings()
    count = 0
    try:
        _ensure_bucket(client, settings.agent_minio_bucket)
        for root, _dirs, files in os.walk(local_dir):
            for fname in files:
                fpath = os.path.join(root, fname)
                rel = os.path.relpath(fpath, local_dir).replace(os.sep, "/")
                object_key = f"{_skill_object_prefix(skill_name)}{rel}"
                client.fput_object(settings.agent_minio_bucket, object_key, fpath)
                count += 1
        logger.info(f"MinIO: 技能 '{skill_name}' 已持久化 {count} 个文件")
    except S3Error as e:
        logger.warning(f"MinIO: 持久化技能 '{skill_name}' 失败: {e}")
    return count


def list_persisted_skills() -> list[str]:
    """列出 MinIO 中已持久化的技能标识（去重），失败返回空列表。

    技能标识分两类：
    - 默认技能：{name}（对象键 agent-skills/{name}/SKILL.md）
    - 用户技能：{username_key}/{name}（对象键 agent-skills/{username_key}/{name}/SKILL.md）

    以 SKILL.md 所在目录作为技能标识，避免把用户技能的用户名段误当成默认技能名。
    """
    client = _get_client()
    if client is None:
        return []
    settings = get_settings()
    names: set[str] = set()
    try:
        _ensure_bucket(client, settings.agent_minio_bucket)
        for obj in client.list_objects(
            settings.agent_minio_bucket, prefix=f"{SKILL_PREFIX}/", recursive=True
        ):
            rest = obj.object_name[len(SKILL_PREFIX) + 1:]
            if not rest or not rest.endswith("/SKILL.md"):
                continue
            # 去掉末尾 "/SKILL.md"，得到技能标识：{name} 或 {username_key}/{name}
            ident = rest[: -len("SKILL.md")].rstrip("/")
            if ident:
                names.add(ident)
    except S3Error as e:
        logger.warning(f"MinIO: 列举持久化技能失败: {e}")
    return sorted(names)


def restore_skill_dir(skill_name: str, local_dir: str, overwrite: bool = True) -> bool:
    """从 MinIO 恢复技能目录到本地磁盘，成功返回 True（无对象返回 False）

    overwrite=False 时为增量恢复：本地已存在的文件跳过，只补回缺失的文件。
    启动自愈用增量模式（避免覆盖容器内对脚本等文件的手动改动）；
    手动恢复脚本用全量覆盖模式（恢复成上传时的权威副本）。
    """
    client = _get_client()
    if client is None:
        return False
    settings = get_settings()
    restored = 0
    try:
        _ensure_bucket(client, settings.agent_minio_bucket)
        prefix = _skill_object_prefix(skill_name)
        for obj in client.list_objects(
            settings.agent_minio_bucket, prefix=prefix, recursive=True
        ):
            rel = obj.object_name[len(prefix):]
            if not rel:
                continue
            dest = os.path.join(local_dir, rel.replace("/", os.sep))
            if not overwrite and os.path.exists(dest):
                continue  # 增量模式：只补缺失文件，不覆盖已有文件
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            client.fget_object(settings.agent_minio_bucket, obj.object_name, dest)
            # 保留 SKILL.md 的对象更新时间：卷丢失后恢复时若用当前时间，会让所有用户技能
            # 变成同一 mtime，「技能市场 → 最新上传优先」排序失效。
            if rel == "SKILL.md" and getattr(obj, "last_modified", None):
                try:
                    ts = obj.last_modified.timestamp()
                    os.utime(dest, (ts, ts))
                except (OSError, ValueError, AttributeError, TypeError):
                    pass
            restored += 1
    except S3Error as e:
        logger.warning(f"MinIO: 恢复技能 '{skill_name}' 失败: {e}")
        return False
    if restored:
        logger.info(f"MinIO: 已恢复技能 '{skill_name}' 的 {restored} 个文件到 {local_dir}")
    return restored > 0


def delete_skill_dir(skill_name: str) -> bool:
    """删除 MinIO 中该技能的所有对象，返回是否执行了删除"""
    client = _get_client()
    if client is None:
        return False
    settings = get_settings()
    try:
        prefix = _skill_object_prefix(skill_name)
        objects = list(client.list_objects(
            settings.agent_minio_bucket, prefix=prefix, recursive=True
        ))
        for obj in objects:
            client.remove_object(settings.agent_minio_bucket, obj.object_name)
        if objects:
            logger.info(f"MinIO: 删除技能 '{skill_name}' 对象 {len(objects)} 个")
        return bool(objects)
    except S3Error as e:
        logger.warning(f"MinIO: 删除技能 '{skill_name}' 失败: {e}")
        return False


# ── Agent 配置持久化（a2a_config.yaml，镜像到对象存储，容器重建/卷丢失后自愈恢复）──
# 对象 key 约定: agent-config/a2a_config.yaml
CONFIG_PREFIX = "agent-config"


def upload_a2a_config(local_path: str) -> bool:
    """上传 a2a_config.yaml 到 MinIO（对象键 agent-config/a2a_config.yaml）。

    由 save_a2a_config 在每次保存后调用，作为配置的持久副本；
    容器重建/卷丢失后，启动时用 restore_a2a_config 拉回。
    """
    return upload_file(local_path, f"{CONFIG_PREFIX}/a2a_config.yaml")


def restore_a2a_config(local_path: str) -> bool:
    """从 MinIO 恢复 a2a_config.yaml 到本地磁盘（本地已存在则跳过，不覆盖运行时修改）"""
    if os.path.exists(local_path):
        return False
    return download_file(f"{CONFIG_PREFIX}/a2a_config.yaml", local_path)
