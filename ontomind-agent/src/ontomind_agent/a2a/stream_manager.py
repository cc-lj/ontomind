"""
SSE Stream Manager — 管理活跃 SSE 连接，支持 resubscribe

每个 A2A Task 对应一条 SSE 流。断线后可通过 taskId 重新附加。
"""
import asyncio
import json
import time
from typing import Optional

from src.ontomind_agent.utils.logger import logger


class StreamManager:
    """SSE 连接池管理器"""

    def __init__(self):
        self._streams: dict[str, "StreamSession"] = {}
        self._cleanup_task: Optional[asyncio.Task] = None

    async def start(self):
        """启动后台清理任务"""
        if self._cleanup_task is None:
            self._cleanup_task = asyncio.create_task(self._cleanup_loop())

    async def stop(self):
        """停止后台清理"""
        if self._cleanup_task:
            self._cleanup_task.cancel()
            self._cleanup_task = None
        # 关闭所有活跃流
        for sid in list(self._streams.keys()):
            await self.close(sid)

    async def _cleanup_loop(self):
        """定期清理过期流"""
        while True:
            try:
                await asyncio.sleep(60)
                now = time.monotonic()
                expired = []
                for task_id, session in self._streams.items():
                    if now - session.last_activity > 3600:  # 1 小时无活动
                        expired.append(task_id)
                for task_id in expired:
                    await self.close(task_id)
                    logger.info(f"[StreamManager] 清理过期流: {task_id}")
            except asyncio.CancelledError:
                break
            except Exception:
                pass

    async def create(self, task_id: str) -> asyncio.Queue:
        """为 task 创建新的 SSE 消息队列"""
        queue: asyncio.Queue = asyncio.Queue()
        self._streams[task_id] = StreamSession(
            task_id=task_id,
            queue=queue,
        )
        logger.debug(f"[StreamManager] 创建流: {task_id}")
        return queue

    async def resubscribe(self, task_id: str) -> Optional[asyncio.Queue]:
        """重新附加到已有流的队列"""
        session = self._streams.get(task_id)
        if session:
            session.last_activity = time.monotonic()
            logger.info(f"[StreamManager] 重订阅: {task_id}")
            return session.queue
        return None

    async def push(self, task_id: str, event_type: str, data: dict):
        """推送 SSE 事件到指定 task 的流"""
        session = self._streams.get(task_id)
        if session:
            payload = json.dumps(data, ensure_ascii=False)
            sse_message = f"event: {event_type}\ndata: {payload}\n\n"
            await session.queue.put(sse_message)
            session.last_activity = time.monotonic()

    async def push_raw(self, task_id: str, message: str):
        """推送原始 SSE 消息"""
        session = self._streams.get(task_id)
        if session:
            await session.queue.put(message)
            session.last_activity = time.monotonic()

    async def close(self, task_id: str):
        """关闭并移除流"""
        session = self._streams.pop(task_id, None)
        if session:
            await session.queue.put(None)  # sentinel — 通知消费者结束
            logger.debug(f"[StreamManager] 关闭流: {task_id}")

    def is_active(self, task_id: str) -> bool:
        return task_id in self._streams


class StreamSession:
    """单个 SSE 流会话"""

    def __init__(self, task_id: str, queue: asyncio.Queue):
        self.task_id = task_id
        self.queue = queue
        self.created_at = time.monotonic()
        self.last_activity = time.monotonic()


# 全局单例
_stream_manager: Optional[StreamManager] = None


def get_stream_manager() -> StreamManager:
    global _stream_manager
    if _stream_manager is None:
        _stream_manager = StreamManager()
    return _stream_manager
