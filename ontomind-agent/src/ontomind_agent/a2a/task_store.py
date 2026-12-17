"""
Redis Task Store — A2A Task 状态持久化

复用现有 Redis 连接，提供 Task CRUD 操作。
每个 Task 有唯一 ID、状态、上下文、产物。
TTL 24 小时后自动过期清理。
"""
import json
import time
import uuid
from dataclasses import dataclass, field, asdict
from enum import Enum
from typing import Optional

from src.ontomind_agent.config import get_settings
from src.ontomind_agent.utils.logger import logger
from src.ontomind_agent.utils.time_utils import now_cn


class TaskStatus(str, Enum):
    SUBMITTED = "submitted"
    WORKING = "working"
    COMPLETED = "completed"
    FAILED = "failed"
    CANCELED = "canceled"
    REJECTED = "rejected"
    INPUT_REQUIRED = "input_required"


TERMINAL_STATES = {
    TaskStatus.COMPLETED,
    TaskStatus.FAILED,
    TaskStatus.CANCELED,
    TaskStatus.REJECTED,
}


@dataclass
class Task:
    """A2A Task 数据模型"""
    id: str
    context_id: str = ""
    status: TaskStatus = TaskStatus.SUBMITTED
    created_at: str = ""
    updated_at: str = ""
    history: list[dict] = field(default_factory=list)
    artifacts: list[dict] = field(default_factory=list)
    error: Optional[str] = None

    def __post_init__(self):
        now = now_cn().isoformat()
        if not self.created_at:
            self.created_at = now
        if not self.updated_at:
            self.updated_at = now

    def to_dict(self) -> dict:
        d = asdict(self)
        d["status"] = self.status.value
        return d

    @classmethod
    def from_dict(cls, data: dict) -> "Task":
        status = data.get("status", "submitted")
        if isinstance(status, str):
            status = TaskStatus(status)
        return cls(
            id=data.get("id", ""),
            context_id=data.get("context_id", ""),
            status=status,
            created_at=data.get("created_at", ""),
            updated_at=data.get("updated_at", ""),
            history=data.get("history", []),
            artifacts=data.get("artifacts", []),
            error=data.get("error"),
        )


class TaskStore:
    """Redis 持久化的 Task 状态存储"""

    TASK_KEY_PREFIX = "a2a:task:"
    TASK_LIST_PREFIX = "a2a:task:list:"  # per-context task list

    def __init__(self, ttl: int = 86400):
        config = get_settings()
        self._ttl = ttl
        self._redis = None
        self._init_redis(config)

    def _init_redis(self, config):
        """初始化 Redis 客户端，复用 redis_url 配置（k8s 下走 Sentinel 主从发现）"""
        try:
            from src.ontomind_agent.services.redis_client import get_async_redis

            self._redis = get_async_redis(config)
            logger.info(f"[TaskStore] Redis 连接已建立")
        except Exception as e:
            logger.warning(f"[TaskStore] Redis 不可用，使用内存存储: {e}")
            self._redis = None

    def _task_key(self, task_id: str) -> str:
        return f"{self.TASK_KEY_PREFIX}{task_id}"

    def _list_key(self, context_id: str) -> str:
        return f"{self.TASK_LIST_PREFIX}{context_id}"

    async def create(self, context_id: str = "", history: list[dict] = None) -> Task:
        """创建新 Task"""
        task = Task(
            id=str(uuid.uuid4()),
            context_id=context_id,
            history=history or [],
        )
        await self.save(task)
        logger.info(f"[TaskStore] Task created: {task.id}")
        return task

    async def save(self, task: Task):
        """保存 Task 状态"""
        task.updated_at = now_cn().isoformat()
        data = json.dumps(task.to_dict(), ensure_ascii=False)

        if self._redis:
            await self._redis.set(self._task_key(task.id), data, ex=self._ttl)
            if task.context_id:
                await self._redis.zadd(
                    self._list_key(task.context_id),
                    {task.id: time.time()},
                )
        else:
            logger.debug(f"[TaskStore] Redis unavailable, task {task.id} not persisted")

    async def get(self, task_id: str) -> Optional[Task]:
        """查询单个 Task"""
        if self._redis:
            data = await self._redis.get(self._task_key(task_id))
            if data:
                return Task.from_dict(json.loads(data))
        return None

    async def list(self, context_id: str = "", limit: int = 20) -> list[Task]:
        """列出指定 context 下的 Task（按创建时间倒序）"""
        if not self._redis or not context_id:
            return []

        ids = await self._redis.zrevrange(
            self._list_key(context_id), 0, limit - 1
        )
        tasks = []
        for tid in ids:
            data = await self._redis.get(self._task_key(tid))
            if data:
                tasks.append(Task.from_dict(json.loads(data)))
        return tasks

    async def update_status(self, task_id: str, status: TaskStatus, error: str = None):
        """更新 Task 状态"""
        task = await self.get(task_id)
        if task:
            task.status = status
            if error:
                task.error = error
            await self.save(task)

    async def add_artifact(self, task_id: str, artifact: dict):
        """追加产物"""
        task = await self.get(task_id)
        if task:
            task.artifacts.append(artifact)
            await self.save(task)

    async def add_history(self, task_id: str, message: dict):
        """追加对话历史"""
        task = await self.get(task_id)
        if task:
            task.history.append(message)
            await self.save(task)


# 全局单例
_task_store: Optional[TaskStore] = None


def get_task_store() -> TaskStore:
    global _task_store
    if _task_store is None:
        _task_store = TaskStore()
    return _task_store
