"""
MinIO 对象存储客户端（S3 兼容）— Notebook 文件持久化

对象 key 约定：notebook/{username}/{safe_name}/{filename}

作为 notebook 文件的持久副本（源）：mcp 在 create/rename/delete 时写透到 MinIO，
ray 执行时从 MinIO 拉取。所有方法容错：MinIO 不可用时返回空/False，不抛异常打断主流程。
"""
from __future__ import annotations

import os
import logging
from typing import Optional

from minio import Minio
from minio.error import S3Error

from src.config import settings

logger = logging.getLogger(__name__)

_client: Optional[Minio] = None
_bucket_checked = False


def _get_client() -> Optional[Minio]:
    """获取（惰性创建的）MinIO 客户端"""
    global _client
    if _client is None:
        endpoint = settings.minio_endpoint
        # Minio() 构造函数要求不带 scheme 的 host[:port]
        if "://" in endpoint:
            endpoint = endpoint.split("://", 1)[1]
        _client = Minio(
            endpoint,
            access_key=settings.minio_access_key,
            secret_key=settings.minio_secret_key,
            secure=settings.minio_secure,
        )
    return _client


def _ensure_bucket(client: Minio) -> None:
    """确保桶存在（幂等）"""
    global _bucket_checked
    if _bucket_checked:
        return
    try:
        if not client.bucket_exists(settings.minio_bucket):
            client.make_bucket(settings.minio_bucket)
            logger.info("MinIO: 创建 bucket '%s'", settings.minio_bucket)
        _bucket_checked = True
    except S3Error as e:
        logger.warning("MinIO: 检查/创建 bucket '%s' 失败: %s", settings.minio_bucket, e)


def ensure_bucket_named(bucket: str) -> bool:
    """确保任意指定桶存在（幂等），供 Polaris 等其它组件建元数据桶用；失败返回 False 不抛异常。"""
    client = _get_client()
    if client is None:
        return False
    try:
        if not client.bucket_exists(bucket):
            client.make_bucket(bucket)
            logger.info("MinIO: 创建 bucket '%s'", bucket)
        return True
    except S3Error as e:
        logger.warning("MinIO: 检查/创建 bucket '%s' 失败: %s", bucket, e)
        return False


def upload_dir(local_dir: str, object_prefix: str) -> int:
    """上传本地目录下所有文件到 MinIO 指定前缀，返回成功上传文件数"""
    client = _get_client()
    if client is None or not os.path.isdir(local_dir):
        return 0
    count = 0
    try:
        _ensure_bucket(client)
        for root, _dirs, files in os.walk(local_dir):
            for fname in files:
                fpath = os.path.join(root, fname)
                rel = os.path.relpath(fpath, local_dir).replace(os.sep, "/")
                object_key = f"{object_prefix.rstrip('/')}/{rel}"
                client.fput_object(settings.minio_bucket, object_key, fpath)
                count += 1
        if count:
            logger.info("MinIO: 上传 %d 个文件到 %s", count, object_prefix)
    except S3Error as e:
        logger.warning("MinIO: 上传目录 %s 失败: %s", local_dir, e)
    return count


def list_objects(prefix: str) -> list[dict]:
    """列出指定前缀下的对象，返回 [{name, path, size}]，失败返回空列表"""
    client = _get_client()
    if client is None:
        return []
    result: list[dict] = []
    try:
        _ensure_bucket(client)
        for obj in client.list_objects(settings.minio_bucket, prefix=prefix, recursive=True):
            result.append({
                "name": obj.object_name.rsplit("/", 1)[-1],
                "path": obj.object_name,
                "size": obj.size,
            })
    except S3Error as e:
        logger.warning("MinIO: 列举 %s 失败: %s", prefix, e)
    return result


def delete_prefix(prefix: str) -> int:
    """删除指定前缀下的所有对象，返回删除数量"""
    client = _get_client()
    if client is None:
        return 0
    try:
        objects = list(client.list_objects(settings.minio_bucket, prefix=prefix, recursive=True))
        for obj in objects:
            client.remove_object(settings.minio_bucket, obj.object_name)
        if objects:
            logger.info("MinIO: 删除 %s 下 %d 个对象", prefix, len(objects))
        return len(objects)
    except S3Error as e:
        logger.warning("MinIO: 删除 %s 失败: %s", prefix, e)
        return 0


def is_reachable() -> bool:
    """探测 MinIO 是否可达（同步前快速跳过，避免不可达时反复尝试）"""
    client = _get_client()
    if client is None:
        return False
    try:
        return client.bucket_exists(settings.minio_bucket)
    except S3Error as e:
        logger.warning("MinIO: 探测 bucket '%s' 失败: %s", settings.minio_bucket, e)
        return False


def stat_object(object_key: str):
    """获取对象 last_modified 的 Unix 时间戳（UTC 秒），对象不存在或失败返回 None

    minio-py 返回的 last_modified 可能是带 tz 的 datetime（通常 UTC aware），
    也可能是 naive（部分版本），这里统一转成 UTC epoch 秒，避免容器时区影响后续比较。
    """
    client = _get_client()
    if client is None:
        return None
    try:
        _ensure_bucket(client)
        lm = client.stat_object(settings.minio_bucket, object_key).last_modified
        if lm.tzinfo is not None:
            return lm.timestamp()
        import calendar
        return calendar.timegm(lm.timetuple()) + lm.microsecond / 1e6
    except S3Error:
        return None


def upload_file(local_path: str, object_key: str) -> bool:
    """上传单个文件到 MinIO，成功返回 True"""
    client = _get_client()
    if client is None:
        return False
    try:
        _ensure_bucket(client)
        client.fput_object(settings.minio_bucket, object_key, local_path)
        return True
    except S3Error as e:
        logger.warning("MinIO: 上传 %s -> %s 失败: %s", local_path, object_key, e)
        return False


def delete_object(object_key: str) -> bool:
    """删除单个对象，成功返回 True（对象不存在也视为成功）"""
    client = _get_client()
    if client is None:
        return False
    try:
        _ensure_bucket(client)
        client.remove_object(settings.minio_bucket, object_key)
        return True
    except S3Error as e:
        logger.warning("MinIO: 删除 %s 失败: %s", object_key, e)
        return False
