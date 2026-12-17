"""tornado APIHandler — 暴露 /ontomind-chat/* REST（供外部 API façade 代理）。

与 ontomind_git 一致：@web.authenticated，外部调用经 Hub 签发的用户 token 进门。
请求体 {message, notebook_id?, history?}：
  - message     当前用户消息
  - notebook_id 可选，随请求传入 persona（生成文件落到该 notebook 作业目录），
                不走全局标记文件，多作业并发不串扰
  - history     可选，多轮上下文（[{"role","content"}, ...]），v1 无状态、由客户端管理
"""
import asyncio
import json

from jupyter_server.base.handlers import APIHandler
from tornado import web

from .runner import MinimalMessage, StreamingPersona


def _parse_body(handler) -> dict:
    try:
        data = json.loads(handler.request.body.decode() or "{}")
        return data if isinstance(data, dict) else {}
    except json.JSONDecodeError:
        raise web.HTTPError(400, "请求体不是合法 JSON")


class ChatHandler(APIHandler):
    """非流式：完整执行 process_message 后一次性返回 events + reply。"""

    @web.authenticated
    async def post(self):
        body = _parse_body(self)
        message = str(body.get("message", "")).strip()
        if not message:
            raise web.HTTPError(400, "message 不能为空")

        notebook_id = body.get("notebook_id", "") or None

        history = body.get("history") or []
        persona = StreamingPersona(
            history=history if isinstance(history, list) else [],
            notebook_id=notebook_id,
        )
        await persona.process_message(MinimalMessage(message))

        # 与流式接口一致：显式 ensure_ascii=False 再 finish，
        # 否则 tornado 对 dict 的默认 json 编码会把中文转成 \uXXXX 十六进制。
        self.set_header("Content-Type", "application/json")
        self.finish(json.dumps(
            {"reply": persona.reply, "events": persona.events},
            ensure_ascii=False,
        ))


class ChatStreamHandler(APIHandler):
    """流式：边执行边输出 NDJSON 事件行，末行 {"type":"done"}。"""

    @web.authenticated
    async def post(self):
        body = _parse_body(self)
        message = str(body.get("message", "")).strip()
        if not message:
            raise web.HTTPError(400, "message 不能为空")

        notebook_id = body.get("notebook_id", "") or None

        history = body.get("history") or []
        persona = StreamingPersona(
            history=history if isinstance(history, list) else [],
            notebook_id=notebook_id,
        )

        self.set_header("Content-Type", "application/x-ndjson")
        self.set_header("Cache-Control", "no-cache")

        task = asyncio.ensure_future(persona.process_message(MinimalMessage(message)))
        emitted = 0
        while not task.done() or emitted < len(persona.events):
            while emitted < len(persona.events):
                self.write(json.dumps(persona.events[emitted], ensure_ascii=False) + "\n")
                self.flush()
                emitted += 1
            if not task.done():
                await asyncio.sleep(0.1)
        # process_message 内部已捕获全部异常（错误经 send_message 事件输出），
        # 这里仍调用 result() 兜底，若真抛异常则作为最后一条 error 事件返回。
        try:
            task.result()
        except Exception as e:
            self.write(json.dumps({"type": "error", "detail": str(e)}, ensure_ascii=False) + "\n")
            self.flush()

        self.write(json.dumps({"type": "done", "reply": persona.reply}, ensure_ascii=False) + "\n")
        self.flush()
        self.finish()
