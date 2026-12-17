#!/usr/bin/env python3
"""
把历史遗留的共享技能迁移到用户隔离目录。

背景（根因）：
  commit 4436eb7（2026-10-09「技能按用户隔离」）之前，/skills/upload 上传的技能统一
  存共享目录 ~/.hermes/skills/，MinIO 对象键为 agent-skills/{name}/（无用户名段）。
  之后改存用户隔离目录 ~/.hermes/user-skills/{username_key}/，对象键为
  agent-skills/{username_key}/{name}/。历史遗留技能仍留在共享目录，会被
  _scan_default_skills_for_config 扫到，出现在「系统配置参数 → 默认技能」清单里
  （用户自建技能本不该在此列）。

迁移内容（对每个 MinIO agent-skills/ 下「无斜杠 {name}」的历史技能）：
  1. 磁盘：~/.hermes/skills/{name}/ → ~/.hermes/user-skills/{username_key}/{name}/
  2. MinIO：agent-skills/{name}/ → agent-skills/{username_key}/{name}/
  3. 后端登记：删除旧 /agent-skills/{name} 文件+文件夹登记，按新标识重新登记

判定口径：以 MinIO agent-skills/ 下无斜杠的 {name} 为准 —— 这些只来自历史上
/skills/upload 的上传（系统默认技能 ontomind-kb / Hermes 官方技能不写该前缀）。

用法：
  # 列出待迁移的历史遗留技能（只读，不改任何东西）
  python scripts/migrate_legacy_skills.py --list

  # 预演：展示将执行的迁移动作，不实际写入（默认迁移到 admin 用户）
  python scripts/migrate_legacy_skills.py --dry-run

  # 实际迁移（默认迁移到 admin 用户；迁到其他用户加 --username <平台用户名>）
  python scripts/migrate_legacy_skills.py

说明：脚本在 agent 容器内运行，~ 解析为 /home/ontomind。
"""
from __future__ import annotations

import argparse
import asyncio
import hashlib
import os
import re
import shutil
import sys

# 允许从项目根（ontomind-agent/）import src.ontomind_agent.*
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from src.ontomind_agent.services import minio_client
from src.ontomind_agent.services.server_client import ServerApiClient
from src.ontomind_agent.config import get_settings

SKILLS_DIR = os.path.join(os.path.expanduser("~"), ".hermes", "skills")
USER_SKILLS_ROOT = os.path.join(os.path.expanduser("~"), ".hermes", "user-skills")


def username_key(username: str) -> str:
    """与 routes/hermes.py 的 _username_key 保持一致的算法（可读前缀 + md5 前 16 位）。"""
    safe = re.sub(r'[^\w一-鿿\-]', '_', username).strip('_') or 'u'
    digest = hashlib.md5(username.encode('utf-8')).hexdigest()
    return f"{safe}_{digest[:16]}"


def classify_persisted_skills() -> tuple[list[str], dict[str, str]]:
    """把 MinIO agent-skills/ 下已持久化的技能按标识分类。

    返回 (历史遗留技能名列表, {技能名: 已占用的用户标识})：
    - 无斜杠 {name} = 历史遗留共享技能（2026-10-09 之前上传，待迁移）
    - 有斜杠 {username_key}/{name} = 已在具体用户名下（不迁移）
    若历史技能名与某用户名下的技能名同名，历史版本视为「已被占用」，迁移时跳过，
    避免覆盖已经在具体用户名下存在的同名技能。
    """
    all_idents = minio_client.list_persisted_skills()
    legacy = [i for i in all_idents if "/" not in i]
    occupied = {i.rsplit("/", 1)[-1]: i for i in all_idents if "/" in i}
    return legacy, occupied


def _ensure_minio() -> bool:
    if not get_settings().minio_enabled:
        print("✗ MinIO 未启用（agent_minio_endpoint 为空），无法迁移。请确认容器环境变量已配置。")
        return False
    return True


def _list_dir_files(dir_path: str) -> list[tuple[str, int]]:
    """返回 [(相对路径, 字节数)]（相对路径用 / 分隔，不含 SKILL.md 外的空目录）。"""
    entries: list[tuple[str, int]] = []
    for root, _dirs, files in os.walk(dir_path):
        for fname in files:
            fpath = os.path.join(root, fname)
            rel = os.path.relpath(fpath, dir_path).replace(os.sep, "/")
            try:
                size = os.path.getsize(fpath)
            except OSError:
                size = 0
            entries.append((rel, size))
    return entries


async def _unregister_skill_files(old_ident: str) -> None:
    """删除旧技能在「非结构化数据管理」的文件记录 + 文件夹记录（幂等，仅删 DB 记录不删对象）。"""
    settings = get_settings()
    client = ServerApiClient(settings)
    try:
        try:
            n = await client.delete_registered_files_by_prefix(
                f"{minio_client.SKILL_PREFIX}/{old_ident}/"
            )
            print(f"    删除旧文件登记 {n} 条（storagePath 前缀 agent-skills/{old_ident}/）")
        except Exception as e:
            print(f"    ! 删除旧文件登记失败（忽略）: {e}")
        try:
            await client.delete_folder_by_path(f"/{minio_client.SKILL_PREFIX}/{old_ident}")
            print(f"    删除旧文件夹登记 /agent-skills/{old_ident}")
        except Exception as e:
            print(f"    ! 删除旧文件夹登记失败（忽略）: {e}")
    finally:
        await client.close()


async def _register_skill_files(new_ident: str, new_dir: str) -> None:
    """按新标识把技能目录下所有文件重新登记到「非结构化数据管理」。"""
    settings = get_settings()
    client = ServerApiClient(settings)
    try:
        files = _list_dir_files(new_dir)
        for rel, size in files:
            object_key = f"{minio_client.SKILL_PREFIX}/{new_ident}/{rel}"
            tenant_id = f"/{minio_client.SKILL_PREFIX}/{new_ident}"
            try:
                await client.register_generated_file(
                    filename=os.path.basename(rel),
                    file_size=size,
                    storage_path=object_key,
                    tenant_id=tenant_id,
                )
            except Exception as e:
                print(f"    ! 登记文件失败 {rel}: {e}")
        print(f"    已重新登记 {len(files)} 个文件 → /agent-skills/{new_ident}")
    finally:
        await client.close()


def migrate_one(name: str, uk: str, dry_run: bool, skip_registration: bool) -> bool:
    """迁移单个历史技能：磁盘 move → MinIO 改键 → 后端登记迁移。成功返回 True。"""
    new_ident = f"{uk}/{name}"
    src_dir = os.path.join(SKILLS_DIR, name)
    dst_dir = os.path.join(USER_SKILLS_ROOT, uk, name)

    # 前置：MinIO 旧键必须有对象，否则这不是一个可迁移的历史技能
    old_objs = minio_client.list_objects(prefix=f"{minio_client.SKILL_PREFIX}/{name}/")
    if not old_objs:
        print(f"✗ 跳过 {name}：MinIO agent-skills/{name}/ 无对象，不视为历史遗留技能")
        return False

    print(f"\n== {name} ==  ({len(old_objs)} 个 MinIO 对象)")
    print(f"  磁盘: {src_dir}")
    print(f"    →  {dst_dir}")

    # 1. 磁盘准备：确保目标目录有文件（优先 move 共享目录；共享目录缺失则从 MinIO 旧键恢复）
    #    dst_dir 已存在且完整（含 SKILL.md）＝上次迁移中断的半成品（main 已按 occupied 过滤，
    #    MinIO 里不存在该用户名下的新键），直接续跑后续 MinIO 改键，不重复磁盘准备。
    if os.path.isdir(dst_dir) and os.path.isfile(os.path.join(dst_dir, "SKILL.md")):
        print(f"  ! 目标目录已存在（含 SKILL.md），视为上次中断的半成品，续跑 MinIO 改键")
    elif os.path.isdir(dst_dir):
        print(f"  ! 目标目录已存在但缺 SKILL.md，无法判定来源，跳过（请手工处理 {dst_dir}）")
        return False
    elif os.path.isdir(src_dir) and os.path.isfile(os.path.join(src_dir, "SKILL.md")):
        if dry_run:
            print(f"  [dry-run] 移动磁盘目录")
        else:
            os.makedirs(os.path.dirname(dst_dir), exist_ok=True)
            shutil.move(src_dir, dst_dir)
            print(f"  已移动磁盘目录")
    else:
        print(f"  共享目录缺失，将从 MinIO 旧键恢复")
        if dry_run:
            print(f"  [dry-run] 从 MinIO 恢复到 {dst_dir}")
        else:
            os.makedirs(os.path.dirname(dst_dir), exist_ok=True)
            if not minio_client.restore_skill_dir(name, dst_dir, overwrite=False):
                print(f"  ✗ 从 MinIO 恢复失败，跳过 {name}")
                return False
            print(f"  已从 MinIO 恢复到目标目录")

    # 2. MinIO 改键：先上传新键，成功后再删旧键（避免上传失败丢数据）
    if dry_run:
        print(f"  [dry-run] 上传新键 agent-skills/{new_ident}/")
    else:
        if not os.path.isdir(dst_dir):
            print(f"  ✗ 目标目录 {dst_dir} 不存在，无法上传，跳过 {name}")
            return False
        expected = len(_list_dir_files(dst_dir))
        uploaded = minio_client.upload_skill_dir(new_ident, dst_dir)
        if uploaded <= 0:
            print(f"  ✗ 上传新键失败，保留旧键，跳过 {name}")
            return False
        if uploaded < expected:
            # 回滚已部分上传的新键对象：否则残留的 {uk}/{name}/SKILL.md 会被下次运行
            # list_persisted_skills 识别为「已有用户技能」→ occupied 过滤误跳过，无法续跑。
            minio_client.delete_skill_dir(new_ident)
            print(f"  ✗ 上传新键不完整（{uploaded}/{expected} 个文件），已回滚新键，保留旧键，跳过 {name}")
            return False
        print(f"  已上传新键 {uploaded} 个文件")

    if dry_run:
        print(f"  [dry-run] 删除旧键 agent-skills/{name}/")
    else:
        minio_client.delete_skill_dir(name)
        # 删除后校验旧键是否真正清空：delete 返回 False 可能是对象本就不存在（幂等），
        # 也可能是 S3 报错导致残留，以实际残留对象数为准，残留则明确告警而非静默忽略。
        leftover = minio_client.list_objects(prefix=f"{minio_client.SKILL_PREFIX}/{name}/")
        if leftover:
            print(f"  ! 旧键删除后仍有 {len(leftover)} 个对象残留，请手工确认 agent-skills/{name}/")
        else:
            print(f"  已删除旧键 agent-skills/{name}/")

    # 3. 后端登记迁移
    if skip_registration:
        print(f"  跳过后端登记迁移（--skip-registration）")
    elif dry_run:
        print(f"  [dry-run] 迁移后端登记 /agent-skills/{name} → /agent-skills/{new_ident}")
    else:
        try:
            asyncio.run(_unregister_skill_files(name))
            asyncio.run(_register_skill_files(new_ident, dst_dir))
        except Exception as e:
            print(f"  ! 后端登记迁移失败（不影响技能本身，可手动补登记）: {e}")

    return True


def cmd_list() -> None:
    if not _ensure_minio():
        sys.exit(1)
    legacy, occupied = classify_persisted_skills()
    user_idents = sorted(occupied.values())

    print(f"== 历史遗留共享技能（无斜杠标识，共 {len(legacy)} 个，迁移到用户目录）==")
    if not legacy:
        print("  （无）")
    for i in legacy:
        objs = minio_client.list_objects(prefix=f"{minio_client.SKILL_PREFIX}/{i}/")
        tag = "  [已在具体用户名下存在同名技能，迁移时将跳过]" if i in occupied else ""
        print(f"  - {i}  ({len(objs)} 个对象){tag}")

    print(f"\n== 已在具体用户名下的技能（有斜杠标识，共 {len(user_idents)} 个，不迁移）==")
    if not user_idents:
        print("  （无）")
    for i in user_idents:
        print(f"  - {i}")

    print("\n提示：确认清单无误后，用 --dry-run 预演、再实际执行迁移。")


def main() -> int:
    parser = argparse.ArgumentParser(description="迁移历史遗留的共享技能到用户隔离目录")
    parser.add_argument("--list", action="store_true", help="列出待迁移的历史遗留技能（只读）")
    parser.add_argument("--username", metavar="NAME", default="admin",
                        help="迁移目标用户的平台登录名（用于 user-skills/{username_key}/），默认 admin")
    parser.add_argument("--dry-run", action="store_true", help="只展示将执行的迁移动作，不实际写入")
    parser.add_argument("--skip-registration", action="store_true",
                        help="跳过「非结构化数据管理」的后端登记迁移（只迁磁盘 + MinIO）")
    args = parser.parse_args()

    if args.list:
        cmd_list()
        return 0

    if not args.username:
        parser.error("请提供 --username <平台用户名>，或用 --list 查看待迁移清单")

    if not _ensure_minio():
        return 1

    uk = username_key(args.username)
    print(f"迁移目标用户: {args.username!r} → username_key={uk!r}")
    if args.dry_run:
        print("（dry-run 模式：只展示，不实际写入）\n")

    legacy, occupied = classify_persisted_skills()
    skipped_occupied = [n for n in legacy if n in occupied]
    idents = [n for n in legacy if n not in occupied]
    if skipped_occupied:
        print(f"以下技能已在具体用户名下存在同名技能，跳过不迁移: {', '.join(skipped_occupied)}")
    if not idents:
        print("没有需要迁移的历史遗留共享技能。")
        return 0

    ok = 0
    failed = 0
    for name in idents:
        try:
            if migrate_one(name, uk, args.dry_run, args.skip_registration):
                ok += 1
            else:
                failed += 1
        except Exception as e:
            print(f"✗ 迁移 {name} 异常: {e}")
            failed += 1

    print(f"\n==== 完成：成功 {ok} 个，跳过/失败 {failed} 个 ====")
    if not args.dry_run and ok:
        print("提示：迁移后请重启 agent 服务（或等待下次请求），使 Hermes CLI 技能缓存重新扫描。")
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
