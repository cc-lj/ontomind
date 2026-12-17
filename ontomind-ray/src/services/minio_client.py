"""
MinIO 对象存储客户端（S3 兼容）— Notebook 文件读取

ray 执行作业时从 MinIO 下载 notebook 文件到本地暂存目录，再由 executor 执行。
对象 key 约定：notebook/{username}/{safe_name}/{filename}
"""
from __future__ import annotations

import os
from typing import Optional

from minio import Minio
from minio.error import S3Error
from loguru import logger

from src.config import settings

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
            logger.info(f"MinIO: 创建 bucket '{settings.minio_bucket}'")
        _bucket_checked = True
    except S3Error as e:
        logger.warning(f"MinIO: 检查/创建 bucket '{settings.minio_bucket}' 失败: {e}")


def download_to(object_key: str, local_path: str) -> bool:
    """下载对象到本地路径（含父目录创建），成功返回 True"""
    client = _get_client()
    if client is None:
        return False
    try:
        _ensure_bucket(client)
        os.makedirs(os.path.dirname(local_path), exist_ok=True)
        client.fget_object(settings.minio_bucket, object_key, local_path)
        logger.info(f"MinIO: 下载 {object_key} -> {local_path}")
        return True
    except S3Error as e:
        logger.warning(f"MinIO: 下载 {object_key} 失败: {e}")
        return False
