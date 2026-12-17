"""
存量 Notebook 迁移脚本：本地共享卷 → MinIO

将 /notebooks/{username}/{notebook_id}/ 下的所有文件上传到
MinIO ontomind-files 桶的 notebook/{username}/{safe_name}/ 前缀。

在 ontomind-mcp 容器内执行（工作目录为 app 根目录）：
  python -m src.scripts.migrate_notebooks_to_minio              # 实际迁移
  python -m src.scripts.migrate_notebooks_to_minio --dry-run    # 只预览不写入

幂等：重复执行只会覆盖同名对象，不会删除 MinIO 中多余对象。
name 冲突（同名 notebook）会被检测并告警，但不会阻断迁移。
"""
import os
import re
import sys
import asyncio

from sqlalchemy import select

from src.config import settings
from src.services import minio_client, notebook_registry
from src.storage.database import async_session, MdpNotebook


def _safe_name(raw: str) -> str:
    """与 notebook.py 一致的安全名称编码（保留中文）"""
    safe = re.sub(r"[^\w一-鿿\-]", "_", raw)
    return safe.strip("_") or "notebook"


async def migrate(dry_run: bool = False) -> dict:
    stats = {"total": 0, "uploaded": 0, "registered": 0, "skipped_missing": 0, "collisions": []}

    async with async_session() as session:
        result = await session.execute(select(MdpNotebook).order_by(MdpNotebook.created_at))
        notebooks = result.scalars().all()

    seen_prefixes: set[str] = set()
    for nb in notebooks:
        username = nb.created_by or "anonymous"
        safe = _safe_name(nb.name)
        prefix = f"{settings.notebook_prefix}/{username}/{safe}"
        local_dir = os.path.join(settings.notebooks_dir, username, nb.id)

        if prefix in seen_prefixes:
            stats["collisions"].append({"id": nb.id, "name": nb.name, "prefix": prefix})
        seen_prefixes.add(prefix)

        stats["total"] += 1
        if not os.path.isdir(local_dir):
            stats["skipped_missing"] += 1
            print(f"[skip] 本地目录不存在: {local_dir}")
            continue

        if dry_run:
            print(f"[dry-run] {local_dir} -> {prefix}")
            continue

        count = minio_client.upload_dir(local_dir, prefix)
        stats["uploaded"] += count
        print(f"[ok] {local_dir} -> {prefix} ({count} 文件)")
        # 登记到「非结构化数据管理」（幂等），使其出现在文件管理器目录树中
        registered = await notebook_registry.register_notebook_dir(username, nb.name, local_dir)
        stats["registered"] += registered
        if registered:
            print(f"[ok] 登记 {registered} 个文件到「非结构化数据管理」")

    return stats


def main() -> None:
    dry_run = "--dry-run" in sys.argv
    stats = asyncio.run(migrate(dry_run))
    print("\n=== 迁移完成 ===")
    print(f"notebook 总数: {stats['total']}")
    print(f"上传文件数: {stats['uploaded']}")
    print(f"登记文件数: {stats['registered']}")
    print(f"跳过（本地目录缺失）: {stats['skipped_missing']}")
    if stats["collisions"]:
        print(f"⚠️ name 冲突 {len(stats['collisions'])} 个（同名 notebook 共享同一 MinIO 目录）:")
        for c in stats["collisions"]:
            print(f"  - name={c['name']} id={c['id']} -> {c['prefix']}")


if __name__ == "__main__":
    main()
