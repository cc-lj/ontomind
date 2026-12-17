#!/usr/bin/env python3
"""Patch jupyter_ai_router + jupyter_ai_persona_manager：修复休眠后 chat 重连失效。

根因（从镜像内源码逐行确认，pycrdt_websocket 0.16.5 / jupyter_server_ydoc 3.0.2 /
jupyter_ai_router 0.0.7 / jupyter_ai_persona_manager 0.1.3）：

  电脑休眠 → 浏览器 /api/collaboration/room/text:chat:<id> 的 WebSocket 断掉。
  服务端 YDocWebSocketHandler.on_close 触发，房间无客户端后走 _clean_room()
  （默认 60s 后 delete_room → YRoom.stop()，把 _task_group 置 None），并 emit
  action="clean"/"Room deleted"。但 jupyter-ai-router 的 _on_chat_event 只认
  action=="initialize" 的 "Room initialized"，没有 stop 回调（jupyter_server_documents
  已被卸载，JSD_PRESENT=False，路由无房间 stop/reset 事件）。

  于是：
  1) router.active_chats[room_id] 仍指向旧的（已 stop 的）ychat；
  2) persona-managers[room_id] 仍是旧的 PersonaManager，它的
     PersonaManagerAwareness（manager 槽位）+ 每个 persona 的 PersonaAwareness
     心跳/重发照常 set_local_state → 触发 YRoom.send_server_awareness，发现
     _task_group 是 None，每 12~15s 刷一条
     "Cannot broadcast server awareness: YRoom not started"（日志里成簇出现）。

  用户重开 .chat：YDocWebSocketHandler 新建一个 DocumentRoom（内容从 YStore 恢复，
  日志 "previously indexed"），再 emit 一次 "Room initialized"。路由 _on_chat_event
  → connect_chat(room_id, 新ychat)，但 connect_chat 命中 active_chats 的陈旧条目
  提前 return：
    - message_observers[room_id] 还绑在旧 ychat.ymessages 上，新房间的新消息
      永远不被路由 → 提交了没反应；
    - _notify_chat_init_observers 不执行 → 不重建 PersonaManager → 新房间
      awareness 里没有 persona 列表 → 底部 persona 选择器（ontomind）出不来。

修复（三处包内打补丁）：

  A) router.connect_chat：检测「同 room_id 但 ychat 对象变了」= 房间被清理后又
     重建的重连。先 disconnect_chat 摘掉旧观察者 + 通知 stop 观察者关掉旧
     persona manager，再落回下方正常 connect 分支，用新 ychat 重接、重建
     PersonaManager。

  B) persona_manager extension：_on_router_chat_stop 在派发任务时同步捕获要关的
     PersonaManager 实例（而不是异步任务里再按 room_id 现查），_stop_persona_manager
     只在 settings 仍指向该实例时才 pop。否则 A 里「先派 stop 任务、随后同步重建
     新 manager」会让异步 stop 任务稍后现查到新 manager 并把新建的误杀；同时
     顺带关掉 manager 自己的 awareness 心跳，彻底停掉 "YRoom not started" 刷屏。

  C) router extension：_on_chat_event 处理 "clean"/"Room deleted." 事件。
     A/B 只覆盖「同 room_id 重连」；JSD 未装（JSD_PRESENT=False）时 jcollab 路径
     不注册 yroom stop 回调，房间被清理（客户端离开 + 清理延迟后 delete_room →
     YRoom.stop()）时无任何 stop 信号，router.active_chats 与 persona-managers 里
     残留旧条目永不清除，其 awareness 心跳继续对已 stop 房间广播 → "YRoom not
     started" 刷屏（且是别的 room_id、永不重连）。这里监听同一事件流的
     "clean/Room deleted."（jupyter_server_ydoc _clean_room 里 delete_room 后 emit），
     据此 disconnect_chat + 通知 stop 观察者，让 persona manager 主动关停 stale
     manager/awareness——不再依赖重连才触发。
"""
import os
import sys

BASE = "/usr/local/lib/python3.11/site-packages"

# (目标文件, 原串, 新串, 说明)
PATCHES = [
    # ---- A) jupyter_ai_router/router.py：connect_chat 重连检测 ----
    (
        "jupyter_ai_router/router.py",
        """        if room_id in self.active_chats:
            self.log.warning(f"Chat {room_id} already connected to router")
            return

        self.active_chats[room_id] = ychat""",
        """        if room_id in self.active_chats:
            if self.active_chats[room_id] is ychat:
                self.log.warning(f"Chat {room_id} already connected to router")
                return
            # Same room_id but a *different* YChat object: the YRoom was cleaned
            # up (client disconnected and the room was freed after the cleanup
            # delay) and then recreated on reconnect. The stale `active_chats`
            # entry still points at the old, stopped room's YChat, whose
            # `ymessages` we are observing, so new messages in the recreated
            # room would never be routed and no new PersonaManager would be
            # created (the persona picker disappears). Detach the old chat and
            # notify stop observers so the stale persona manager is shut down,
            # then fall through to reconnect with the new YChat below.
            self.log.warning(
                f"Chat {room_id} reconnected with a new YChat; rewiring router"
            )
            self.disconnect_chat(room_id)
            self._notify_chat_stop_observers(room_id)

        self.active_chats[room_id] = ychat""",
        "connect_chat 检测重连并重接新 ychat",
    ),
    # ---- B1) extension.py：_on_router_chat_stop 捕获实例 ----
    (
        "jupyter_ai_persona_manager/extension.py",
        """        persona_managers = self.serverapp.web_app.settings['jupyter-ai']['persona-managers']
        if room_id not in persona_managers:
            return

        self.log.info(f"Chat room '{room_id}' stopped. Shutting down persona manager.")
        task = self.event_loop.create_task(self._stop_persona_manager(room_id))
        self._stopping_rooms[room_id] = task""",
        """        persona_managers = self.serverapp.web_app.settings['jupyter-ai']['persona-managers']
        persona_manager = persona_managers.get(room_id)
        if persona_manager is None:
            return

        self.log.info(f"Chat room '{room_id}' stopped. Shutting down persona manager.")
        # Capture the instance to stop: `_on_router_chat_init` may install a new
        # PersonaManager for the same room (reconnect) before this async task
        # runs, and the task must not shut down the new instance.
        task = self.event_loop.create_task(
            self._stop_persona_manager(room_id, persona_manager)
        )
        self._stopping_rooms[room_id] = task""",
        "_on_router_chat_stop 捕获要关的实例",
    ),
    # ---- B2) extension.py：_stop_persona_manager 按实例关 + 条件 pop + 停心跳 ----
    (
        "jupyter_ai_persona_manager/extension.py",
        """    async def _stop_persona_manager(self, room_id: str) -> None:
        \"\"\"Shuts down personas for a room and removes it from settings.\"\"\"
        async with self._stop_lock:
            persona_managers = self.serverapp.web_app.settings['jupyter-ai']['persona-managers']
            persona_manager = persona_managers.get(room_id)
            if persona_manager is None:
                return

            try:
                await persona_manager.shutdown_personas()
                self.log.info(f"Shut down persona manager in room '{room_id}'.")
            except Exception as e:
                self.log.exception(f"Error shutting down persona manager in room '{room_id}'.")
            finally:
                persona_managers.pop(room_id, None)
                self._stopping_rooms.pop(room_id, None)""",
        """    async def _stop_persona_manager(
        self, room_id: str, persona_manager: PersonaManager | None = None
    ) -> None:
        \"\"\"Shuts down personas for a room and removes it from settings.

        When `persona_manager` is passed, it is shut down even if a newer
        manager has since replaced it in the settings (e.g. a room was cleaned
        up and reconnected while this stop task was still queued); the settings
        entry is only removed when it still points at this instance.
        \"\"\"
        async with self._stop_lock:
            persona_managers = self.serverapp.web_app.settings['jupyter-ai']['persona-managers']
            if persona_manager is None:
                persona_manager = persona_managers.get(room_id)
            if persona_manager is None:
                return

            try:
                await persona_manager.shutdown_personas()
                self.log.info(f"Shut down persona manager in room '{room_id}'.")
            except Exception as e:
                self.log.exception(f"Error shutting down persona manager in room '{room_id}'.")
            try:
                # Also stop the manager's own awareness heartbeat (the persona
                # list slot), otherwise it keeps rebroadcasting against the now
                # stopped room and logs "Cannot broadcast server awareness:
                # YRoom not started" every few seconds.
                manager_awareness = getattr(persona_manager, "_awareness", None)
                if manager_awareness is not None:
                    manager_awareness.shutdown()
            except Exception as e:
                self.log.exception(
                    f"Error stopping awareness for persona manager in room '{room_id}'."
                )
            finally:
                # Only drop the entry if a newer manager hasn't replaced this one.
                if persona_managers.get(room_id) is persona_manager:
                    persona_managers.pop(room_id, None)
                self._stopping_rooms.pop(room_id, None)""",
        "_stop_persona_manager 按实例关 + 条件 pop + 停 manager 心跳",
    ),
    # ---- C) jupyter_ai_router/extension.py：_on_chat_event 处理 Room deleted ----
    (
        "jupyter_ai_router/extension.py",
        """        # Only handle chat room initialization events
        if not (
            data["room"].startswith("text:chat:")
            and data["action"] == "initialize"
            and data["msg"] == "Room initialized"
        ):
            return

        room_id = data["room"]
        self.log.info(f"New chat room detected: {room_id}")""",
        """        # Ignore events for non-chat rooms (e.g. notebooks, files).
        if not data["room"].startswith("text:chat:"):
            return

        room_id = data["room"]
        action = data.get("action")
        msg = data.get("msg")

        # Handle room deletion. With `jupyter_server_documents` uninstalled
        # (JSD_PRESENT=False) the jcollab path registers no yroom stop callback,
        # so this "clean"/"Room deleted." event is the only signal that a chat
        # room's YRoom was stopped. Disconnect it and notify stop observers so
        # the persona manager shuts down the stale manager/awareness; otherwise
        # its heartbeat keeps broadcasting against the stopped room and logs
        # "Cannot broadcast server awareness: YRoom not started" every few
        # seconds forever.
        if action == "clean" and msg == "Room deleted.":
            self.log.info(f"Chat room deleted: {room_id}")
            self.router.disconnect_chat(room_id)
            self.router._notify_chat_stop_observers(room_id)
            return

        # Only handle chat room initialization events
        if not (action == "initialize" and msg == "Room initialized"):
            return

        self.log.info(f"New chat room detected: {room_id}")""",
        "处理 clean/Room deleted. 事件触发 stop 清理",
    ),
]


def apply_patch(target: str, old: str, new: str, label: str) -> int:
    """Returns 0=ok, 1=already patched, 2=target not found."""
    path = os.path.join(BASE, target)
    if not os.path.isfile(path):
        print(f"[patch-chat-reconnect] ERROR: {path} not found")
        return 1

    with open(path, "r", encoding="utf-8") as f:
        content = f.read()

    if new in content:
        print(f"[patch-chat-reconnect] already patched ({target}): {label}")
        return 1

    if old not in content:
        print(
            f"[patch-chat-reconnect] WARNING ({target}): target block not found for "
            f"'{label}' (version may have changed)"
        )
        return 2

    content = content.replace(old, new, 1)
    with open(path, "w", encoding="utf-8") as f:
        f.write(content)
    print(f"[patch-chat-reconnect] patched ({target}): {label}")
    return 0


def main() -> int:
    failures = 0
    for target, old, new, label in PATCHES:
        rc = apply_patch(target, old, new, label)
        if rc == 2:
            failures += 1

    if failures:
        print(
            f"[patch-chat-reconnect] done with {failures} unapplied patch(es) "
            f"(jupyter-ai version may have drifted; review the WARNING lines above)"
        )
        return 2

    print("[patch-chat-reconnect] all patches applied")
    return 0


if __name__ == "__main__":
    sys.exit(main())
