"""StreamingPersona — 子类化 OntoMindUnifiedPersona 供 HTTP 导出。

OntoMindUnifiedPersona.process_message() 本身是非流式、自包含的 LLM+工具循环
（openai chat.completions 无 stream=True），唯一耦合聊天 UI 的是 send_message()
（同步写 ychat）。这里覆写 send_message 把每次输出导出为事件，供
/ontomind-chat/chat 与 /ontomind-chat/chat/stream 返回，不碰 jupyterlab-chat 的
YDoc/WebSocket 协议。

关键设计：故意不调用 BasePersona.__init__。process_message 只依赖
  - self.system_prompt（defaults 属性，由 OntoMindUnifiedPersona 提供）
  - self.send_message（本类覆写）
  - self.ychat（_get_chat_history / _get_message_attachments 均用 getattr 兜底）
三者都不需要 BasePersona.__init__ 注入的 config/ctx/send 状态，因此避免在
jupyter-server 扩展里手工构造 jupyter-ai 内部对象（ExtensionContext 等）的脆弱依赖。
"""
import os
import sys

# persona 由 write-jai-config.sh 复制到用户 root_dir/.jupyter/personas/，
# 也可能保留在 skeleton 目录 /home/jovyan/.jupyter/personas。
# 两处都加入 sys.path，确保 import ontomind_persona 成功。
_persona_dirs = []
_root = os.environ.get("JUPYTER_SERVER_ROOT", "")
if _root:
    _persona_dirs.append(os.path.join(_root, ".jupyter", "personas"))
_persona_dirs.append("/home/jovyan/.jupyter/personas")
for _d in _persona_dirs:
    if _d and _d not in sys.path:
        sys.path.insert(0, _d)

from ontomind_persona import OntoMindUnifiedPersona  # noqa: E402


class MinimalMessage:
    """满足 process_message 最小接口的消息对象（.body / .model_dump()）。"""

    def __init__(self, body: str):
        self.body = body or ""

    def model_dump(self):
        return {"body": self.body}


class StreamingPersona(OntoMindUnifiedPersona):
    """驱动 process_message，但把 send_message 输出导出为事件列表。"""

    def __init__(self, history: list | None = None, notebook_id: str | None = None):
        # 不调用 super().__init__（见模块 docstring 说明）。
        self.ychat = None
        self._events: list[dict] = []
        # 最终回答全文（process_message 写入），供 reply 属性返回完整回答
        self._final_reply = ""
        # 外部 API 场景：多轮上下文由客户端显式传入，不走 ychat。
        self._external_history = history or []
        # 外部 API 场景：notebook_id 由客户端随请求传入，生成文件落到该作业目录。
        # 不走全局 .ontomind_notebook_id 标记文件，避免多作业并发互相覆盖。
        self._explicit_notebook_id = notebook_id or None

    def send_message(self, body, *args, **kwargs):
        # process_message 全程同步调用 send_message（无 await），这里保持同步，
        # 把本该写 ychat 的消息累积为事件。handler 侧通过轮询 _events 做流式输出。
        self._events.append({"type": "message", "body": str(body)})

    async def stream_message(self, reply_stream):
        # 覆写基类 stream_message：原生 persona 写 ychat 单条消息，这里没有 ychat，
        # 改为把每个 chunk 追加为 token 事件，供 /chat/stream 逐行 NDJSON 流式输出。
        # 最终回答全文由 process_message 写入 self._final_reply（reply 属性返回）。
        async for chunk in reply_stream:
            if chunk:
                self._events.append({"type": "token", "content": str(chunk)})

    def _get_chat_history(self, max_messages: int = 20) -> list:
        # 覆写基类：优先用客户端传入的历史（{"role","content"} 列表），
        # 最多取最近 max_messages 条。不走 ychat（self.ychat=None）。
        history = list(self._external_history or [])
        history = history[-max_messages:]
        # 与基类一致的中断标记：外部历史由客户端传入、不含当前消息，故无需剥离当前 user。
        # 最近一轮若被中断（末尾是「无 assistant 回应的悬空 user」，或「模型调用失败/超时」
        # 等错误回复），补一条标记，让「继续」准确指向最近被中断的任务，而非续做更早的任务。
        if history and isinstance(history[-1], dict):
            _last_role = history[-1].get("role")
            _last_body = history[-1].get("content", "") or ""
            _interrupted = (_last_role == "user") or (
                _last_role == "assistant" and self._is_interrupted_reply(_last_body)
            )
            if _interrupted:
                history = history + [{
                    "role": "assistant",
                    "content": (
                        "[系统提示] 最近一轮任务此前被中断、尚未完成。"
                        "若用户当前输入是「继续」或类似表达，请接着完成这条被中断的任务，"
                        "不要退回更早的任务。"
                    ),
                }]
        return history

    @property
    def events(self) -> list[dict]:
        return self._events

    @property
    def reply(self) -> str:
        """最终回答全文：process_message 写入的 self._final_reply（流式 token + 代码段拼接）。"""
        if self._final_reply:
            return self._final_reply
        # 兜底：未走到最终回答分支时，取最后一条 message 事件
        for ev in reversed(self._events):
            if ev.get("type") == "message":
                return str(ev.get("body", ""))
        return ""
