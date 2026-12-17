#!/usr/bin/env python3
"""
从 MinIO 恢复被误删的 Hermes 技能文件。

背景（根因）：
  agent 会话结束后，_upload_generated_files_to_minio 会把本次会话「生成的文件」
  上传到 agent-chat/{session_id}/ 并删除本地副本。若 agent 在输出文本里报告了
  技能 SKILL.md 的路径（如 "Saved to /home/ontomind/.hermes/skills/<name>/SKILL.md"），
  该 SKILL.md 会被误判为生成文件 → 上传后被本地删除，导致技能目录还在但 SKILL.md 丢失，
  症状即「上传 skill 跑一段时间后找不到，且无手工删除记录」。

恢复来源（按优先级）：
  1. agent-skills/{name}/           —— 通过 /skills/upload 上传时持久化的完整副本（最权威）
  2. agent-chat/{session_id}/SKILL.md —— 会话内误上传的副本（兜底，可能含 agent 修改）

用法：
  # 列出可恢复来源（agent-skills 已持久化技能 + agent-chat 下的 SKILL.md 副本）
  python scripts/restore_skill.py --list

  # 从 agent-skills 恢复整个技能目录（首选）
  python scripts/restore_skill.py <skill_name> [--dry-run]

  # 从指定的 agent-chat 对象恢复（兜底，需同时给出技能名）
  python scripts/restore_skill.py <skill_name> --from agent-chat/<session_id>/SKILL.md [--dry-run]

说明：脚本在 agent 容器内运行，~ 解析为 /home/ontomind。
"""
from __future__ import annotations

import argparse
import os
import sys

# 允许从项目根（ontomind-agent/）import src.ontomind_agent.*
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from src.ontomind_agent.services import minio_client
from src.ontomind_agent.utils.logger import logger

SKILLS_DIR = os.path.join(os.path.expanduser("~"), ".hermes", "skills")


def _ensure_enabled() -> None:
    from src.ontomind_agent.config import get_settings

    if not get_settings().minio_enabled:
        print("✗ MinIO 未启用（agent_minio_endpoint 为空），无法恢复。请确认容器环境变量已配置。")
        sys.exit(1)


def _skill_target_dir(name: str) -> str:
    # 用户技能标识为 {username_key}/{name}，恢复到 user-skills/{username_key}/{name}；
    # 默认技能标识为 {name}，恢复到 skills/{name}。
    if "/" in name:
        return os.path.join(
            os.path.expanduser("~"), ".hermes", "user-skills", name.replace("/", os.sep)
        )
    return os.path.join(SKILLS_DIR, name)


def _list_chat_skill_copies() -> list[dict]:
    """列出 agent-chat/ 前缀下所有 SKILL.md 副本（按时间倒序）"""
    objs = minio_client.list_objects(prefix="agent-chat/")
    copies = [o for o in objs if o["name"] == "SKILL.md"]
    copies.sort(key=lambda o: o["modified"], reverse=True)
    return copies


def cmd_list() -> None:
    _ensure_enabled()
    print("== agent-skills 已持久化的技能 ==")
    names = minio_client.list_persisted_skills()
    if not names:
        print("  （无）")
    for n in names:
        print(f"  - {n}")

    print("\n== agent-chat 下的 SKILL.md 副本（误上传的兜底来源）==")
    copies = _list_chat_skill_copies()
    if not copies:
        print("  （无）")
    for o in copies:
        print(f"  - {o['path']}  ({o['size']} B, {o['modified']})")


def _restore_from_agent_skills(name: str, dry_run: bool) -> bool:
    """从 agent-skills/{name}/ 恢复整个技能目录，成功返回 True"""
    target_dir = _skill_target_dir(name)
    if name not in minio_client.list_persisted_skills():
        print(f"✗ agent-skills 中不存在技能 '{name}'，请用 --list 查看可用来源，或用 --from 指定 agent-chat 副本。")
        return False

    # 列出该技能下将恢复的对象（dry-run 展示用）
    prefix = f"{minio_client.SKILL_PREFIX}/{name}/"
    objs = [o for o in minio_client.list_objects(prefix=prefix) if o["path"].rstrip("/") != prefix.rstrip("/")]
    if not objs:
        print(f"✗ agent-skills/{name}/ 下没有对象，无法恢复。")
        return False

    print(f"目标目录: {target_dir}")
    print(f"将恢复 {len(objs)} 个文件:")
    for o in objs:
        rel = o["path"][len(prefix):]
        print(f"  - {rel}  ({o['size']} B)")

    if dry_run:
        print("（dry-run，未实际写入）")
        return True

    ok = minio_client.restore_skill_dir(name, target_dir)
    if ok:
        print(f"✓ 已从 agent-skills/{name}/ 恢复 {len(objs)} 个文件到 {target_dir}")
    else:
        print(f"✗ 恢复失败，请检查 MinIO 连接与权限。")
    return ok


def _restore_from_object(name: str, object_key: str, dry_run: bool) -> bool:
    """从指定对象（如 agent-chat/<sid>/SKILL.md）恢复单个文件到技能目录"""
    target_dir = _skill_target_dir(name)
    # 若对象是 SKILL.md，落到 {name}/SKILL.md；否则按 basename 落到 {name}/ 下
    rel = "SKILL.md" if object_key.rstrip("/").endswith("SKILL.md") else os.path.basename(object_key.rstrip("/"))
    target_path = os.path.join(target_dir, rel)

    resp = minio_client.get_object(object_key)
    if resp is None:
        print(f"✗ 读取对象失败或不存在: {object_key}")
        return False
    try:
        data = resp.read()
    finally:
        resp.close()

    print(f"目标文件: {target_path}")
    print(f"对象内容 {len(data)} B")
    if dry_run:
        print("（dry-run，未实际写入）")
        return True

    os.makedirs(os.path.dirname(target_path), exist_ok=True)
    with open(target_path, "wb") as f:
        f.write(data)
    print(f"✓ 已恢复 {object_key} -> {target_path}")
    return True


def main() -> int:
    parser = argparse.ArgumentParser(description="从 MinIO 恢复被误删的 Hermes 技能")
    parser.add_argument("skill_name", nargs="?", help="技能名（如 hunan-device-rated-capacity-sq_v1_0_6）")
    parser.add_argument("--from", dest="object_key", metavar="OBJECT_KEY",
                        help="从指定对象恢复（如 agent-chat/<session_id>/SKILL.md）")
    parser.add_argument("--list", action="store_true", help="列出可恢复来源")
    parser.add_argument("--dry-run", action="store_true", help="只展示将恢复的内容，不实际写入")
    args = parser.parse_args()

    if args.list:
        cmd_list()
        return 0

    if not args.skill_name:
        parser.error("请提供技能名，或用 --list 查看可用来源")

    _ensure_enabled()

    if args.object_key:
        ok = _restore_from_object(args.skill_name, args.object_key, args.dry_run)
    else:
        ok = _restore_from_agent_skills(args.skill_name, args.dry_run)

    if ok and not args.dry_run:
        print("\n提示：恢复后请重启 agent 服务（或等待下次请求），使 Hermes CLI 技能缓存重新扫描到该技能。")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
