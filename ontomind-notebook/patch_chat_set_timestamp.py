#!/usr/bin/env python3
"""Patch jupyterlab_chat.ychat：修复升级后历史 .chat 打开即被清空的 bug。

根因（从镜像内 jupyterlab_chat==0.23.2 源码逐行确认，并用 pycrdt 复现）：

  `YChat._set_timestamp()` 把一条消息重新打上服务器时间戳后，要把它移到按
  时间排序的正确位置。它先 `pop(msg_idx)` 再 `insert(new_idx, message)`，
  但 `new_idx` 是用 **pop 之前** 的数组长度算出来的：

      new_idx = len(self._ymessages) - next(...)   # 可能 == len（应移到末尾）

  当消息需要移到末尾时 `new_idx == old_len`，pop 之后数组只剩 `old_len-1`
  个元素，此时 `insert(old_len)` 触发 pycrdt：

      RuntimeError: Index out of range

  更致命的是 pycrdt 的 `Transaction.__exit__` **无论是否抛异常都 commit**，
  没有 rollback：`pop` 已经执行、`insert` 崩了 → 这条消息被 **永久删除**。
  复现：3 条消息 pop+insert 崩溃后只剩 2 条。

  为什么升级后才触发：`_on_messages_change()` 里
  `message_dict.get("raw_time", True)` 对**缺少 raw_time 字段**的消息默认判
  为 True（"需要服务器重打时间戳"）。旧版 jupyterlab-chat 落盘的 .chat 消息
  没有 raw_time 字段（新版前端发消息才显式 raw_time:true），于是打开历史
  文件时每条消息都被调度 `_set_timestamp` → 每条都走 "移到末尾" 分支 → 每条
  都崩、都从 YDoc 里 pop 掉 → 整个历史被清空并写回 .chat 文件和 ystore。

修复（两处，都打在 ychat.py）：
  1) 修 `_set_timestamp` 的 off-by-one：pop 之后按 `msg_idx` 与 `new_idx` 的
     相对位置修正插入下标（msg_idx < new_idx 时目标整体左移一位）。
  2) `raw_time` 缺失默认由 True 改为 False：落盘的（已带服务器时间戳的）
     消息不再被二次重打时间戳。这与前端语义一致（前端 raw_time 缺省当作
     "已校验"，显式 true 才显示 "Unverified time"）。
"""
import os
import sys

BASE = "/usr/local/lib/python3.11/site-packages/jupyterlab_chat"

# (目标文件, 原串, 新串, 说明)
PATCHES = [
    (
        "ychat.py",
        """            if message_dict and message_dict.get("raw_time", True):  # type:ignore[attr-defined]
                self.create_task(self._set_timestamp(idx, timestamp))""",
        """            if message_dict and message_dict.get("raw_time", False):  # type:ignore[attr-defined]
                self.create_task(self._set_timestamp(idx, timestamp))""",
        "raw_time 缺失默认 True -> False，落盘消息不再被二次重打时间戳",
    ),
    (
        "ychat.py",
        """            if msg_idx != new_idx:
                message = self._ymessages.pop(msg_idx)
                self._ymessages.insert(new_idx, message)""",
        """            if msg_idx != new_idx:
                message = self._ymessages.pop(msg_idx)
                # new_idx 是基于 pop 之前长度算出的目标下标；pop 掉 msg_idx 后，
                # 位于 msg_idx 右侧的元素整体左移一位，故 msg_idx < new_idx 时
                # 目标下标要 -1（覆盖 new_idx == old_len 的「移到末尾」分支，
                # 修复 insert(old_len) 越界 -> Index out of range -> 消息被删）。
                insert_idx = new_idx if msg_idx > new_idx else new_idx - 1
                self._ymessages.insert(insert_idx, message)""",
        "修 _set_timestamp off-by-one（pop 后插入下标未随左移修正）",
    ),
]


def apply_patch(target: str, old: str, new: str, label: str) -> int:
    """Returns 0=ok, 1=already patched, 2=target not found."""
    path = os.path.join(BASE, target)
    if not os.path.isfile(path):
        print(f"[patch-chat-timestamp] ERROR: {path} not found")
        return 1

    with open(path, "r", encoding="utf-8") as f:
        content = f.read()

    if new in content:
        print(f"[patch-chat-timestamp] already patched ({target}): {label}")
        return 1

    if old not in content:
        print(
            f"[patch-chat-timestamp] WARNING ({target}): target block not found for "
            f"'{label}' (jupyterlab-chat version may have changed)"
        )
        return 2

    content = content.replace(old, new, 1)
    with open(path, "w", encoding="utf-8") as f:
        f.write(content)
    print(f"[patch-chat-timestamp] patched ({target}): {label}")
    return 0


def main() -> int:
    failures = 0
    for target, old, new, label in PATCHES:
        rc = apply_patch(target, old, new, label)
        if rc == 2:
            failures += 1

    if failures:
        print(
            f"[patch-chat-timestamp] done with {failures} unapplied patch(es) "
            f"(jupyterlab-chat version may have drifted; review the WARNING lines above)"
        )
        return 2

    print("[patch-chat-timestamp] all patches applied")
    return 0


if __name__ == "__main__":
    sys.exit(main())
