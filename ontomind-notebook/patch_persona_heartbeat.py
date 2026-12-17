#!/usr/bin/env python3
"""Patch jupyter_ai_persona_manager：修复 chat 底部 persona 选择器「ontomind 消失」。

根因（从镜像内源码逐行确认）：

  聊天面板底部 persona 选择器的选项列表，来自 PersonaManager 发布在 Yjs
  awareness 固定槽位（client ID 7133713371337）下的 `personas` 字段。该槽位
  靠 `ScopedAwareness._start_heartbeat()` 每 `0.8 * outdated_timeout` = 24s 心跳
  保活，而 `pycrdt.Awareness._start()` 每 3s 清理一次，把超过 outdated_timeout
  = 30s 未更新的远端客户端删掉——两者只留 6s 余量。事件循环一忙把某次心跳拖慢
  超过 6s，服务端就删掉槽位；原版心跳下一拍 `get_local_state() or {}` 此时返回
  None，把**空的 {}** 重写进去，persona 列表被永久冲掉 → 前端 "No one"。

  关 tab 重开也不恢复：jupyter_server_documents 已卸载（JSD_PRESENT=False），
  路由无房间 stop/reset 回调，connect_chat 有 active_chats 守卫不重建
  PersonaManager；且 YRoom.serve() 连接时只发 YDoc sync、不回发 awareness 全量。
  历史房间各自独立 awareness，不受影响；重启重建 PersonaManager 才恢复。

修复（三层防御，都打在 jupyter_ai_persona_manager 内）：

  1) 心跳间隔 0.8*timeout(24s) → 0.4*timeout(12s)，余量 6s → 18s；且记录上次
     非空状态，槽位被清后恢复完整状态而非写 {}。
  2) personas setter 改为直接 set_local_state 整块状态（pycrdt 的
     set_local_state_field 在槽位被删后会 no-op 无法恢复）；PersonaManager 每
     15s 从内存 self._personas 重发一次，心跳任务万一挂掉也能自愈。
  3) 监听 awareness "join" 事件，客户端（重）连房间时立即重发 persona 列表，
     覆盖「关 tab 重开」这条自愈路径。
"""
import os
import sys

BASE = "/usr/local/lib/python3.11/site-packages/jupyter_ai_persona_manager"

# (目标文件, 原串, 新串, 说明)
PATCHES = [
    # ---- 1) persona_awareness.py：心跳余量 + 冲空修复 ----
    (
        "persona_awareness.py",
        """        while True:
            await asyncio.sleep(0.8 * self.outdated_timeout / 1000)
            local_state = self.get_local_state() or {}
            self.set_local_state(local_state)""",
        """        last_good_state = None
        while True:
            # 原版每 0.8*timeout=24s 心跳一次，距 30s 超时清除只留 6s 余量，事件
            # 循环稍一繁忙就拖过 30s → 槽位被 Awareness._start() 清除 → 下次心跳
            # 用 `get_local_state() or {}` 重发空 {} 把 persona 列表永久冲掉。
            # 这里 1) 缩短到 0.4*timeout=12s（18s 余量）；2) 记住上次非空状态，
            # 槽位被清后恢复完整状态而非写 {}，列表不再永久丢失。
            await asyncio.sleep(0.4 * self.outdated_timeout / 1000)
            local_state = self.get_local_state()
            if local_state is not None:
                last_good_state = local_state
                self.set_local_state(local_state)
            elif last_good_state is not None:
                self.set_local_state(last_good_state)""",
        "heartbeat 0.8->0.4 + 恢复 last_good 而非写 {}",
    ),
    # ---- 2a) persona_awareness.py：personas setter 整块写状态 ----
    (
        "persona_awareness.py",
        """    @personas.setter
    def personas(self, personas: list[PersonaOption]) -> None:
        self.set_local_state_field("personas", [p.model_dump() for p in personas])""",
        """    @personas.setter
    def personas(self, personas: list[PersonaOption]) -> None:
        # 直接 set_local_state 整块状态而非 set_local_state_field：pycrdt 的
        # set_local_state_field 在 get_local_state() 为 None（槽位被超时清理
        # 删除）时会 no-op，导致列表永远无法恢复；set_local_state 总会重建槽位。
        self.set_local_state({"personas": [p.model_dump() for p in personas]})""",
        "personas setter 改为整块 set_local_state",
    ),
    # ---- 2b) persona_manager.py：__init__ 启动定时重发任务 ----
    (
        "persona_manager.py",
        """        self._awareness = PersonaManagerAwareness(ychat=self.ychat, log=self.log)
        self._publish_persona_list()

        if self.default_persona:""",
        """        self._awareness = PersonaManagerAwareness(ychat=self.ychat, log=self.log)
        self._publish_persona_list()

        # 定时从内存里的 self._personas 重发列表：心跳任务万一挂掉，也能在下一
        # 拍（15s < 30s 超时）自愈，槽位不会被 Awareness._start() 清掉。
        self._republish_task = self.event_loop.create_task(
            self._republish_persona_list_loop()
        )

        if self.default_persona:""",
        "PersonaManager.__init__ 启动定时重发任务",
    ),
    # ---- 2b) persona_manager.py：新增 _republish_persona_list_loop 方法 ----
    (
        "persona_manager.py",
        """            for persona in self._personas.values()
        ]

    @property
    def default_persona(self) -> BasePersona | None:""",
        """            for persona in self._personas.values()
        ]

    async def _republish_persona_list_loop(self) -> None:
        \"\"\"
        Periodically republish the persona list from the in-memory
        `self._personas`, independent of the awareness heartbeat. If the
        heartbeat task ever dies (e.g. an exception in the awareness observer
        chain), this loop still keeps the fixed manager slot alive and restores
        the full list, so the frontend selector never permanently loses it.
        \"\"\"
        while True:
            await asyncio.sleep(15)
            try:
                self._publish_persona_list()
            except Exception as e:
                self.log.error(
                    f"Error republishing persona list in chat '{self.room_id}': {e}"
                )

    @property
    def default_persona(self) -> BasePersona | None:""",
        "新增 _republish_persona_list_loop 方法",
    ),
    # ---- 2b) persona_manager.py：refresh_personas 里重启定时任务 ----
    (
        "persona_manager.py",
        """        # Republish the persona list, since reloaded personas have new client
        # IDs and the set of personas may have changed.
        self._publish_persona_list()""",
        """        # Republish the persona list, since reloaded personas have new client
        # IDs and the set of personas may have changed.
        self._publish_persona_list()

        # 重启定时重发任务（上面 shutdown_personas 已 cancel）
        self._republish_task = self.event_loop.create_task(
            self._republish_persona_list_loop()
        )""",
        "refresh_personas 重启定时重发任务",
    ),
    # ---- 2b) persona_manager.py：shutdown_personas 里取消定时任务 ----
    (
        "persona_manager.py",
        """        This method will be called when `/refresh-personas` is run, and may be
        called when the server is shutting down or when a chat session is
        closed.
        \"\"\"
        # First, free all transaction locks on the YDoc by awaiting the YChat""",
        """        This method will be called when `/refresh-personas` is run, and may be
        called when the server is shutting down or when a chat session is
        closed.
        \"\"\"
        # 停止定时重发任务，避免关闭后仍往已失效房间重发
        if getattr(self, "_republish_task", None):
            self._republish_task.cancel()

        # First, free all transaction locks on the YDoc by awaiting the YChat""",
        "shutdown_personas 取消定时重发任务",
    ),
    # ---- 3) extension.py：import awareness 事件 URI ----
    (
        "extension.py",
        """from jupyter_server_fileid.manager import BaseFileIdManager
from traitlets import Type""",
        """from jupyter_server_fileid.manager import BaseFileIdManager
from jupyter_server_ydoc.utils import JUPYTER_COLLABORATION_AWARENESS_EVENTS_URI
from traitlets import Type""",
        "extension.py import awareness 事件 URI",
    ),
    # ---- 3) extension.py：initialize_settings 注册 join 监听 ----
    (
        "extension.py",
        """        page_config = self.serverapp.web_app.settings.setdefault("page_config_data", {})
        page_config["jupyter_ai_default_persona"] = self._default_persona_id()""",
        """        page_config = self.serverapp.web_app.settings.setdefault("page_config_data", {})
        page_config["jupyter_ai_default_persona"] = self._default_persona_id()

        # 监听 awareness "join" 事件：客户端（重）连聊天房间时立即重发 persona
        # 列表，覆盖「关 tab 重开看不到底部 ontomind」的自愈路径。
        try:
            event_logger = self.serverapp.web_app.settings["event_logger"]
            event_logger.add_listener(
                schema_id=JUPYTER_COLLABORATION_AWARENESS_EVENTS_URI,
                listener=self._on_awareness_join,
            )
        except Exception as e:
            self.log.error(f"Unable to register awareness join listener: {e}")""",
        "initialize_settings 注册 join 监听",
    ),
    # ---- 3) extension.py：新增 _on_awareness_join 方法 ----
    (
        "extension.py",
        """        # Log server extension startup time
        self.log.info(f"Registered {self.name} server extension")
        startup_time = round((time.time() - start) * 1000)
        self.log.info(f"Initialized Persona Manager server extension in {startup_time} ms.")

    def _default_persona_id(self) -> str:""",
        """        # Log server extension startup time
        self.log.info(f"Registered {self.name} server extension")
        startup_time = round((time.time() - start) * 1000)
        self.log.info(f"Initialized Persona Manager server extension in {startup_time} ms.")

    async def _on_awareness_join(self, logger, schema_id: str, data: dict) -> None:
        \"\"\"客户端加入聊天房间（含重连）时，立即重发该房间的 persona 列表。

        注意：jupyter_events 的 Logger.emit 用 asyncio.create_task(listener(...))
        调度监听器，监听器必须是 async 协程函数；写成同步 def 会返回 None，
        create_task(None) 抛 "a coroutine was expected, got None"，导致每次打开
        chat 房间（新老皆然）都报 "Failed to initialize the document"。

        修复「关 tab 重开看不到底部 ontomind」：YRoom.serve() 连接时只发 YDoc
        sync、不回发 awareness 全量，前端只能等下一次心跳/重发；这里在 join 事件
        上主动重发一次，把空窗期压到最短。
        \"\"\"
        if data.get("action") != "join":
            return
        room_id = data.get("roomid", "")
        if not room_id.startswith("text:chat:"):
            return

        persona_managers = self.serverapp.web_app.settings.get(
            "jupyter-ai", {}
        ).get("persona-managers", {})
        persona_manager = persona_managers.get(room_id)
        if persona_manager is None:
            return

        try:
            persona_manager._publish_persona_list()
        except Exception as e:
            self.log.error(
                f"Error republishing persona list on join for '{room_id}': {e}"
            )

    def _default_persona_id(self) -> str:""",
        "新增 _on_awareness_join 方法",
    ),
]


def apply_patch(target: str, old: str, new: str, label: str) -> int:
    """Returns 0=ok, 1=already patched, 2=target not found."""
    path = os.path.join(BASE, target)
    if not os.path.isfile(path):
        print(f"[patch-persona] ERROR: {path} not found")
        return 1

    with open(path, "r", encoding="utf-8") as f:
        content = f.read()

    if new in content:
        print(f"[patch-persona] already patched ({target}): {label}")
        return 1

    if old not in content:
        print(
            f"[patch-persona] WARNING ({target}): target block not found for '{label}' "
            f"(version may have changed)"
        )
        return 2

    content = content.replace(old, new, 1)
    with open(path, "w", encoding="utf-8") as f:
        f.write(content)
    print(f"[patch-persona] patched ({target}): {label}")
    return 0


def main() -> int:
    failures = 0
    for target, old, new, label in PATCHES:
        rc = apply_patch(target, old, new, label)
        if rc == 2:
            failures += 1

    if failures:
        print(
            f"[patch-persona] done with {failures} unapplied patch(es) "
            f"(jupyter-ai version may have drifted; review the WARNING lines above)"
        )
        return 2

    print("[patch-persona] all patches applied")
    return 0


if __name__ == "__main__":
    sys.exit(main())
