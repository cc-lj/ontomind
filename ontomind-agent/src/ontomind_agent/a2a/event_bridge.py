"""
A2A Event Bridge — ACP callback → A2A StreamingEvent 转换

将 Hermes ACP Adapter 的 tool/reasoning/message callbacks
桥接到 A2A 标准的 TaskArtifactUpdateEvent / TaskStatusUpdateEvent。
"""
import asyncio
import time
from typing import Optional

from src.ontomind_agent.a2a.stream_manager import get_stream_manager
from src.ontomind_agent.a2a.task_store import TaskStatus, get_task_store
from src.ontomind_agent.utils.logger import logger


class A2AEventBridge:
    """ACP callback → A2A 流式事件桥接器

    在 HermesACPAgent.prompt() 执行期间，将内部事件转换为
    标准 A2A SSE 事件推送给外部调用方。
    """

    def __init__(self, task_id: str, stream_manager=None, task_store=None):
        self.task_id = task_id
        self._streams = stream_manager or get_stream_manager()
        self._store = task_store or get_task_store()
        self._start_time = time.monotonic()
        self._tool_active: dict[str, float] = {}  # tool_name → start_time

    # ── Public API: 返回 ACP 回调函数字典 ──────────────────────

    def as_acp_callbacks(self) -> dict:
        """返回可注入 HermesACPAgent 的回调字典

        注意: ACP prompt() 在 ThreadPoolExecutor 中同步执行，
        回调通过 asyncio.run_coroutine_threadsafe 安全推送。
        """
        return {
            "tool_progress_cb": self._on_tool_progress,
            "reasoning_cb": self._on_reasoning,
            "message_cb": self._on_message,
        }

    # ── Callback 实现 ──────────────────────────────────────

    def _on_tool_progress(self, tool_name: str = None, status: str = None,
                          display_args: str = None, function_result: str = None,
                          call_id: str = None, **kwargs):
        """工具执行进度回调

        对齐 HermesACPAgent 的 tool_progress_callback 签名：
        - tool_start: display_args 有值
        - tool_end: function_result 有值
        """
        name = tool_name or kwargs.get("name", "unknown")

        if function_result is not None:
            # 工具执行完成
            duration_ms = int((time.monotonic() - self._tool_active.pop(name, time.monotonic())) * 1000)
            self._emit_async("task_artifact_update", {
                "taskId": self.task_id,
                "type": "TaskArtifactUpdateEvent",
                "artifact": {
                    "artifactId": f"tool_{call_id or name}",
                    "name": name,
                    "parts": [{
                        "type": "tool_result",
                        "toolName": name,
                        "status": "completed",
                        "result": str(function_result)[:2000],
                        "durationMs": duration_ms,
                    }],
                },
                "final": False,
            })
        else:
            # 工具开始执行
            self._tool_active[name] = time.monotonic()
            self._emit_async("task_artifact_update", {
                "taskId": self.task_id,
                "type": "TaskArtifactUpdateEvent",
                "artifact": {
                    "artifactId": f"tool_{call_id or name}",
                    "name": name,
                    "parts": [{
                        "type": "tool_start",
                        "toolName": name,
                        "status": "running",
                        "message": str(display_args)[:500] if display_args else f"调用: {name}",
                    }],
                },
                "final": False,
            })

    def _on_reasoning(self, content: str, **kwargs):
        """模型推理/思考内容回调"""
        if not content or not content.strip():
            return
        self._emit_async("task_artifact_update", {
            "taskId": self.task_id,
            "type": "TaskArtifactUpdateEvent",
            "artifact": {
                "artifactId": f"thought_{int(time.monotonic() * 1000)}",
                "name": "reasoning",
                "parts": [{
                    "type": "thought",
                    "content": str(content)[:4000],
                }],
            },
            "final": False,
        })

    def _on_message(self, content: str, **kwargs):
        """回答文本流式回调（delta 增量推送）"""
        if not content:
            return
        self._emit_async("task_artifact_update", {
            "taskId": self.task_id,
            "type": "TaskArtifactUpdateEvent",
            "artifact": {
                "artifactId": f"text_{int(time.monotonic() * 1000)}",
                "name": "response",
                "parts": [{
                    "type": "text",
                    "content": str(content),
                }],
            },
            "final": False,
        })

    # ── 完成通知 ─────────────────────────────────────────

    async def notify_completed(self, response: str = ""):
        """通知调用方 Task 已完成"""
        await self._store.update_status(self.task_id, TaskStatus.COMPLETED)
        duration_ms = int((time.monotonic() - self._start_time) * 1000)
        await self._streams.push(self.task_id, "task_status_update", {
            "taskId": self.task_id,
            "type": "TaskStatusUpdateEvent",
            "status": {"state": "completed"},
            "durationMs": duration_ms,
            "final": True,
        })
        await self._streams.close(self.task_id)

    async def notify_failed(self, error: str = ""):
        """通知调用方 Task 失败"""
        await self._store.update_status(self.task_id, TaskStatus.FAILED, error=error)
        await self._streams.push(self.task_id, "task_status_update", {
            "taskId": self.task_id,
            "type": "TaskStatusUpdateEvent",
            "status": {"state": "failed", "message": error},
            "final": True,
        })
        await self._streams.close(self.task_id)

    async def notify_working(self):
        """通知调用方 Task 开始执行"""
        await self._store.update_status(self.task_id, TaskStatus.WORKING)
        await self._streams.push(self.task_id, "task_status_update", {
            "taskId": self.task_id,
            "type": "TaskStatusUpdateEvent",
            "status": {"state": "working"},
            "final": False,
        })

    # ── Internal ─────────────────────────────────────────

    def _emit_async(self, event_type: str, data: dict):
        """线程安全：从同步回调推送到异步事件循环"""
        try:
            loop = asyncio.get_running_loop()
            loop.call_soon_threadsafe(
                lambda: asyncio.create_task(
                    self._streams.push(self.task_id, event_type, data)
                )
            )
        except RuntimeError:
            # 没有运行中的事件循环（测试/同步模式）
            logger.debug(f"[EventBridge] 跳过事件推送 (无事件循环): {event_type}")
