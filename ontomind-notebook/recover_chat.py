#!/usr/bin/env python3
"""从 jupyterlab-chat 的 .chat 文件里恢复聊天消息文本。

适用场景：聊天面板打不开（新老版本都报错，如 _set_timestamp 越界），
但 .chat 文件本体还在磁盘上。直接解析文件里的 JSON，把 messages 数组里的
body/time/sender 抠出来，生成可读的 Markdown 聊天记录。

文件格式（来自 jupyterlab_chat/ychat.py 的 YChat.get()）：
    {
      "messages": [ {"body": "...", "time": 1234567890.123, "sender": "...", ...}, ... ],
      "users": {...}, "attachments": {...}, "metadata": {...}
    }

用法:
    python3 recover_chat.py <untitled.chat> [输出文件.md]

    - 输出文件省略时默认写到 <untitled.chat>.recovered.md
    - 脚本只读源文件，不改动源文件，可放心在原件上跑
"""
import json
import sys
from datetime import datetime


def load_chat(path: str):
    """读取并解析 .chat 文件，返回顶层 dict。"""
    with open(path, "r", encoding="utf-8") as f:
        raw = f.read()
    if not raw.strip():
        raise ValueError(f"文件为空：{path}")
    try:
        return json.loads(raw)
    except json.JSONDecodeError as e:
        raise ValueError(
            f"JSON 解析失败：{path} 的第 {e.lineno} 行第 {e.colno} 列附近\n"
            f"原因：{e.msg}\n"
            f"提示：该文件可能已被部分写坏。可先看文件头部/尾部的原始内容，"
            f"确认它是不是一个完整的 JSON。"
        ) from e


def extract_messages(doc) -> list:
    """从顶层结构里取出 messages 数组（兼容 dict/list 两种顶层）。"""
    if isinstance(doc, dict) and "messages" in doc:
        return doc["messages"]
    if isinstance(doc, list):
        return doc
    return []


def message_text(m: dict) -> str:
    """取消息正文；mime_model（富文本/图片）优先，其次 body。"""
    body = m.get("body") or ""
    mm = m.get("mime_model")
    if not body and isinstance(mm, dict):
        data = mm.get("data") or {}
        if isinstance(data, dict):
            body = data.get("text/plain") or data.get("text/markdown") or body
    return body


def fmt_time(t) -> str:
    """时间戳 -> 本地时区可读时间（服务器时区）。"""
    try:
        return datetime.fromtimestamp(float(t)).strftime("%Y-%m-%d %H:%M:%S")
    except Exception:
        return str(t)


def display_name(username: str, users: dict) -> str:
    """优先用 users 里的 display_name/name，找不到就用原始 sender。"""
    if isinstance(users, dict) and username in users:
        u = users[username]
        if isinstance(u, dict):
            return u.get("display_name") or u.get("name") or username
    return username


def main() -> int:
    if len(sys.argv) < 2:
        print("用法: python3 recover_chat.py <untitled.chat> [输出文件.md]")
        return 1

    src = sys.argv[1]
    dst = sys.argv[2] if len(sys.argv) > 2 else src + ".recovered.md"

    doc = load_chat(src)
    messages = extract_messages(doc)
    users = doc.get("users", {}) if isinstance(doc, dict) else {}

    # 按时间排序（保持稳定），跳过已删除/空消息
    items = []
    for m in messages:
        if not isinstance(m, dict):
            continue
        if m.get("deleted"):
            continue
        body = message_text(m)
        if not body.strip():
            continue
        items.append(m)

    def sort_key(m):
        try:
            return float(m.get("time") or 0)
        except (TypeError, ValueError):
            return 0.0

    items.sort(key=sort_key)

    lines = [f"# 聊天记录恢复（共 {len(items)} 条消息）\n"]
    for m in items:
        sender = display_name(m.get("sender", "?"), users)
        edited = "（已编辑）" if m.get("edited") else ""
        lines.append(f"## {fmt_time(m.get('time'))} — {sender}{edited}\n")
        lines.append(message_text(m).rstrip() + "\n")

    out = "\n".join(lines)
    with open(dst, "w", encoding="utf-8") as f:
        f.write(out)

    print(f"恢复完成：{len(items)} 条消息 -> {dst}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
