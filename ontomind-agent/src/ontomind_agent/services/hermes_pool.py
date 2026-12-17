"""
Hermes Agent Pool — 持久化 AIAgent 进程池

通过持久化子进程（运行在 Hermes venv 中）复用 AIAgent 实例，
避免每次请求都重新初始化 Hermes CLI，将初始化开销从 ~5.9s 降至 ~2.8s（首次），
后续请求 0ms 初始化开销。

v3: 每个 model 可持有多个 bridge 进程，支持并发对话。
    新请求优先找空闲 bridge，没有则创建新的（不超过 max_bridges），
    全部繁忙时排队等待。

架构:
  ontomind-agent (我们的 Python venv)
    └── HermesAgentPool (本模块)
         └── asyncio.subprocess → hermes_bridge.py (Hermes venv) × N
              └── AIAgent (持久化，可复用)
"""

import asyncio
import hashlib
import json
import os
import time
import uuid
from dataclasses import dataclass, field
from typing import Optional, Dict, List, AsyncGenerator, Callable

from src.ontomind_agent.utils.logger import logger


BRIDGE_SCRIPT = os.path.join(
    os.path.dirname(__file__), "hermes_bridge.py"
)

# 智能体「思考→调工具→观察」循环的最大轮数兜底默认值。
# 运行时由 routes/hermes.py 按 scope 桶从平台「系统配置参数」解析后显式传入
# （agent.chat.max-iterations / agent.dots.max-iterations），此处仅在未传参时兜底。
# Hermes 里同一个语义在两处 API 有不同的名字，务必保持同步：
#   - 进程池路径：AIAgent(max_iterations=...)（本模块 init_params → hermes_bridge.py）
#   - 同步 CLI 路径：config YAML 的 max_turns（routes/hermes.py 的 _write_hermes_config）
# 由 90 下调到 30，配合全局 parallel_tool_calls + 提示词「批量并行查询」，
# 用「少轮 + 每轮并行」替代「多轮串行」以降延迟；强串行依赖链 >30 步的场景会受此上限约束。
MAX_AGENT_ITERATIONS = 30

# Hermes 单次对话执行超时兜底（秒，60 分钟）。运行时由 routes/hermes.py 按 scope 桶
# 从平台「系统配置参数」解析后显式传入 chat()，此处仅作未传入时的硬编码兜底与桥进程
# chat 锁等待兜底（桥进程锁实际由池层 _io_lock 串行化，几乎不会触发等待）。
DEFAULT_CHAT_TIMEOUT_SECONDS = 3600

# 只读工具结果 memoization 的默认配置 (enabled, ttl_seconds)。运行时由 routes/hermes.py 按 scope 桶
# 从平台「系统配置参数 → 结果缓存与工具缓存」（agent.chat/dots.tool-memoization-*）解析后显式传入，
# 此处仅作未传入时的兜底；它构成 bridge 身份的一部分（与 max_iterations 同理，变化时重建 bridge）。
DEFAULT_TOOL_MEMOIZATION = (True, 300, 50000)
# 平台系统配置缺省值（Java SystemConfigService 同口径默认；实际值由 agent.chat/dots.* 下发）
DEFAULT_AGENT_REASONING_EFFORT = "low"
DEFAULT_TOOL_RESULT_MAX_CHARS = 12000

# 桥进程默认禁用的工具集（仅在池未显式传 disabled_toolsets 时兜底）。
# 与平台「系统配置参数 → Hermes 工具集」默认状态一致：可选全集 25 项中仅
# terminal/code_execution/x_search 启用、其余 22 项禁用；核心工具集
# file/memory/skills/clarify/todo 始终开启、不在可选全集内。
# 运行时值由 routes/hermes.py 从后端配置解析后显式传入，此处仅防御性回退。
DEFAULT_DISABLED_TOOLSETS = [
    "bfl", "browser", "browser-cdp", "browser-use", "computer_use", "cronjob",
    "delegation", "desktop_ui", "discord", "discord_admin", "feishu_doc", "feishu_drive",
    "homeassistant", "image_gen", "kanban", "project", "session_search",
    "tts", "video", "video_gen", "vision", "web",
]

# bridge 子进程 stdout/stderr 的 StreamReader 缓冲上限（字节）。
# asyncio.create_subprocess_exec 默认 limit=64KiB（2**16），readline() 底层 readuntil(b'\n')
# 当「单条行」超过该上限时抛 LimitOverrunError("Separator is found, but chunk is longer than limit")。
# bridge 协议是换行分隔的 JSON：最终回答作为一整行 {"type":"result","response":"..."} 写回
# （_json_response 用 ensure_ascii=False，中文每字 3 字节），超长回答（如 6 万+ 字符）极易超 64KiB。
# 此上限与平台「系统配置参数 → 单条回答字符上限」(agent.chat.memory.max-single-chars) 无关——
# 后者只截断写入对话记忆的 assistant 回复，不限制当前回答的完整长度。故需独立放大。
# 16MiB 可覆盖约 500 万中文字符的单行回答，同时对失控流（无换行符无限写）仍是有限护栏。
BRIDGE_IO_LIMIT_BYTES = 16 * 1024 * 1024


def _normalize_max_tokens(value) -> Optional[int]:
    """把模型管理页的「最大输出 Token」归一化为 int（>0）或 None。

    None = 未配置，AIAgent 会退回供应商默认输出上限（自定义端点 65536 / Qwen 131072 等）。
    非法值（<=0 / 非数字）一律回退 None，避免把脏值写进 AIAgent 构造参数。
    """
    if value is None:
        return None
    try:
        v = int(value)
        return v if v > 0 else None
    except (TypeError, ValueError):
        return None


# Hermes 标准 provider 映射：platform provider_type（枚举值）→ Hermes 已注册 provider 名。
# 注意：必须使用 Hermes 认识的标准名（deepseek/kimi-coding/custom 等），不能用自定义名字，
# 否则 auxiliary 调用（上下文压缩、背景 review）按标准注册表解析 provider 会失败。
# 默认思考强度不在模型名上做判断，而是由平台系统配置 agent.chat.default-reasoning-effort /
# agent.dots.default-reasoning-effort 下发（见 routes/hermes.py），避免硬编码模型族清单。
_PROVIDER_TYPE_TO_HERMES = {
    "DEEPSEEK": "deepseek",
    "KIMI": "kimi-coding",
}


def _build_reasoning_config(thinking_enabled, reasoning_effort, default_effort=None) -> Optional[dict]:
    """思考开关/强度 → Hermes AIAgent.reasoning_config。

    - thinking 关闭 → {"enabled": False, "effort": "none"}；
    - 模型显式配置强度 → {"enabled": True, "effort": "<effort>"}；
    - 未配置强度 → 取平台配置的默认强度（default_effort，通常 low；空串/None 表示跟随模型默认）。
    """
    if thinking_enabled is False:
        return {"enabled": False, "effort": "none"}
    effort = str(reasoning_effort or "").strip()
    if effort:
        return {"enabled": True, "effort": effort}
    fallback = str(default_effort or "").strip().lower()
    if fallback in ("none", "off", "false", "disabled"):
        return {"enabled": False, "effort": "none"}
    if fallback and fallback not in ("auto", "default"):
        return {"enabled": True, "effort": fallback}
    return None


def _build_hermes_provider(model_config: dict) -> str:
    """平台模型供应商类型 → Hermes 标准 provider 名（其余走内置 custom）。

    - DEEPSEEK → deepseek（DeepSeekProfile：thinking 开关 + reasoning_effort）
    - KIMI → kimi-coding（KimiProfile：thinking 与 reasoning_effort 二选一）
    - 其他（含 QWEN/ZHIPU/OPENAI/CUSTOM/OLLAMA/未知）→ custom（CustomProfile：通用顶层 reasoning_effort）
    """
    ptype = str(model_config.get("provider_type") or "").strip().upper()
    return _PROVIDER_TYPE_TO_HERMES.get(ptype, "custom")


def _find_hermes_python() -> Optional[str]:
    """查找 Hermes venv 中的 Python 解释器路径"""
    candidates = [
        os.path.expanduser("~/.hermes/hermes-agent/venv/bin/python"),
        os.path.expanduser("~/.hermes/hermes-agent/venv/bin/python3"),
        "/home/ontomind/.hermes/hermes-agent/venv/bin/python",
        "/home/ontomind/.hermes/hermes-agent/venv/bin/python3",
    ]
    for p in candidates:
        if os.path.isfile(p) and os.access(p, os.X_OK):
            return p
    return None


def _model_signature(model_config: dict) -> str:
    """模型身份签名：model + api_base + api_key 的哈希（不落明文）。

    api_key 变化会改变签名，使池层把旧 bridge 视为过期并重建，避免「改密钥后仍用旧 key」。
    """
    raw = "\u0001".join([
        str(model_config.get("model", "")),
        str(model_config.get("api_base", "")),
        str(model_config.get("api_key", "")),
    ])
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:16]


@dataclass
class BridgeProcess:
    """管理一个 Hermes Bridge 子进程"""
    process: asyncio.subprocess.Process
    model_key: str  # "model@base_url"
    created_at: float = field(default_factory=time.monotonic)
    last_used_at: float = field(default_factory=time.monotonic)
    chat_count: int = 0
    init_ms: int = 0
    tool_count: int = 0
    mcp_tool_count: int = 0
    hermes_tool_count: int = 0
    mcp_tools_by_server: list = field(default_factory=list)  # 各 MCP 服务工具数 [{name, count}]
    mcp_signature: str = ""  # 外部 MCP 服务集签名，变化时该 bridge 视为过期
    model_signature: str = ""  # 模型身份签名（model+api_base+api_key 哈希），api_key 变化即过期
    disabled_toolsets: list = field(default_factory=list)  # 该 bridge 禁用的工具集（变化时视为过期）
    disabled_skills: list = field(default_factory=list)  # 该 bridge 禁用的默认技能名单（变化时视为过期）
    max_iterations: int = MAX_AGENT_ITERATIONS  # 该 bridge 的反思执行最大迭代轮数（变化时视为过期）
    tool_memoization: tuple = DEFAULT_TOOL_MEMOIZATION  # (enabled, ttl_seconds, max_result_chars) 只读工具结果缓存（变化时视为过期）
    max_tokens: Optional[int] = None  # 该 bridge 模型最大输出 token（模型管理页配置，变化时视为过期）
    reasoning_config: Optional[dict] = None  # 该 bridge 思考开关/强度映射（AIAgent.reasoning_config，变化时视为过期）
    hermes_home: str = ""  # 该 bridge 独立 HERMES_HOME（per-bridge config.yaml 目录）；目录回收靠启动清空 bridges/，不在此清理
    active_task_id: Optional[str] = None  # 当前正驱动该 bridge 的 task_id（持有 io_lock 期间有效）
    stale_giveup: bool = False  # 该 bridge 的 AIAgent 已触发「Provider has been unresponsive」熔断，须回收重建
    _stderr_lines: list = field(default_factory=list)
    _stderr_task: Optional[asyncio.Task] = None
    _io_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    """序列化对 bridge stdin/stdout 的访问，防止多个协程同时读写同一 StreamReader。

    Python asyncio.StreamReader 不支持并发 readline()：
    两个协程同时调用 readuntil()/readline() 会抛出
    "readuntil() called while another coroutine is already waiting for incoming data"。
    """

    def is_alive(self) -> bool:
        return self.process.returncode is None

    def is_busy(self) -> bool:
        """检查 bridge 是否正在处理请求"""
        return self._io_lock.locked()

    async def terminate(self):
        """Gracefully terminate the bridge process and its stderr reader task.

        获取 _io_lock 防止与正在进行的 chat 冲突：terminate 会向 stdin 写入
        shutdown 命令，若不同步会污染 chat 的协议流。
        """
        # Acquire IO lock to avoid corrupting an active chat's stdin stream
        await self._io_lock.acquire()
        try:
            # Cancel stderr reader task first
            if self._stderr_task and not self._stderr_task.done():
                self._stderr_task.cancel()
                try:
                    await self._stderr_task
                except (asyncio.CancelledError, Exception):
                    pass
                self._stderr_task = None

            # Send shutdown command
            try:
                if self.process.returncode is None and self.process.stdin:
                    cmd = json.dumps({"id": "shutdown", "cmd": "shutdown"}, ensure_ascii=False) + "\n"
                    self.process.stdin.write(cmd.encode())
                    await self.process.stdin.drain()
            except Exception:
                pass

            # Wait for graceful exit
            try:
                await asyncio.wait_for(self.process.wait(), timeout=3)
            except (asyncio.TimeoutError, Exception):
                pass

            # Force kill if still alive
            try:
                if self.process.returncode is None:
                    self.process.kill()
                    await self.process.wait()
            except Exception:
                pass
        finally:
            self._io_lock.release()


class HermesAgentPool:
    """持久化 AIAgent 进程池（v3：支持同 model 多 bridge 并发）

    使用方式:
        pool = HermesAgentPool()

        # 初始化 agent（首次或模型切换时）
        await pool.init_agent(model_key, model_config)

        # 对话（自动找空闲 bridge 或创建新的）
        async for event in pool.chat(model_key, message, session_id):
            yield event

        # 清理
        await pool.cleanup()
    """

    def __init__(self, max_idle_seconds: int = 600, max_bridges: int = 20):
        self._bridges: Dict[str, List[BridgeProcess]] = {}
        self._max_idle_seconds = max_idle_seconds
        self._max_bridges = max_bridges
        self._stale_giveup_cooldown_seconds = 60
        self._stale_giveup_attempts = 1
        self._lock = asyncio.Lock()

    def set_max_bridges(self, n: int):
        """运行时调整进程池 bridge 上限（= 最大同时对话数）。

        立即约束后续新 bridge 的创建；已存在的 bridge 不会立刻回收，
        空闲超时或淘汰时自然释放。非法值被钳制到 [1, 100]。
        """
        try:
            n = int(n)
        except (TypeError, ValueError):
            return
        self._max_bridges = max(1, min(n, 100))

    def set_max_idle(self, n: int):
        """运行时调整 bridge 空闲回收秒数（对应 agent.chat.max-idle-seconds）。

        立即约束后续 cleanup() 的回收判定；已空闲超时的 bridge 在下一轮
        cleanup 时被回收。非法值钳制到 [30, 86400]（低于 30s 会导致频繁
        冷启动，故下限兜底 30）。
        """
        try:
            n = int(n)
        except (TypeError, ValueError):
            return
        self._max_idle_seconds = max(30, min(n, 86400))

    def set_stale_giveup_cooldown(self, n: int):
        """运行时调整熔断（stale-giveup）后的冷却重试秒数（对应 agent.chat.stale-giveup-cooldown-seconds）。

        熔断后回收 bridge 并冷却该秒数，冷却结束后新对话/重试走全新进程真实尝试。
        非法值钳制到 [5, 3600]。
        """
        try:
            n = int(n)
        except (TypeError, ValueError):
            return
        self._stale_giveup_cooldown_seconds = max(5, min(n, 3600))

    def set_stale_giveup_attempts(self, n: int):
        """运行时调整熔断前连续无响应次数（对应 agent.chat.stale-giveup-attempts）。

        值注入到新 bridge 进程的 HERMES_STREAM_STALE_GIVEUP env；配合单次约 180s
        无响应超时，1 = 约 180s 后熔断，5 = 约 15 分钟。非法值钳制到 [1, 10]。
        """
        try:
            n = int(n)
        except (TypeError, ValueError):
            return
        self._stale_giveup_attempts = max(1, min(n, 10))

    def _total_bridges(self) -> int:
        """所有 model 的 bridge 总数"""
        return sum(len(lst) for lst in self._bridges.values())

    def _find_idle_bridge(self, model_key: str, mcp_signature: str = "",
                          model_signature: str = "",
                          disabled_toolsets: Optional[list] = None,
                          disabled_skills: Optional[list] = None,
                          max_iterations: Optional[int] = None,
                          tool_memoization: Optional[tuple] = None,
                          max_tokens: Optional[int] = None,
                          reasoning_config: Optional[dict] = None) -> Optional[BridgeProcess]:
        """在指定 model 的 bridge 列表中找第一个空闲（未锁定、存活且 MCP 签名/工具集/技能名单/迭代上限/工具缓存/输出与思考配置匹配）的"""
        if model_key not in self._bridges:
            return None
        wanted = sorted(disabled_toolsets or DEFAULT_DISABLED_TOOLSETS)
        wanted_skills = sorted(disabled_skills or [])
        wanted_iter = max_iterations if max_iterations is not None else MAX_AGENT_ITERATIONS
        wanted_memo = tool_memoization if tool_memoization is not None else DEFAULT_TOOL_MEMOIZATION
        for bridge in self._bridges[model_key]:
            if (bridge.is_alive() and not bridge.is_busy()
                    and bridge.mcp_signature == mcp_signature
                    and bridge.model_signature == model_signature
                    and bridge.disabled_toolsets == wanted
                    and bridge.disabled_skills == wanted_skills
                    and bridge.max_iterations == wanted_iter
                    and bridge.tool_memoization == wanted_memo
                    and bridge.max_tokens == max_tokens
                    and bridge.reasoning_config == reasoning_config):
                return bridge
        return None

    def _purge_dead_bridges(self, model_key: str):
        """清除已死进程，返回是否还有存活"""
        if model_key not in self._bridges:
            return False
        self._bridges[model_key] = [b for b in self._bridges[model_key] if b.is_alive()]
        if not self._bridges[model_key]:
            del self._bridges[model_key]
            return False
        return True

    async def _get_or_start_bridge(self, model_key: str, model_config: dict,
                                   mcp_signature: str = "",
                                   disabled_toolsets: Optional[list] = None,
                                   disabled_skills: Optional[list] = None,
                                   max_iterations: Optional[int] = None,
                                   tool_memoization: Optional[tuple] = None,
                                   hermes_dir: str = "") -> tuple:
        """获取或创建指定 model_key 对应的空闲 bridge 进程

        策略：
        1. 优先返回已存在的空闲 bridge（instant，且 MCP 签名匹配）
        2. 如果没有空闲且未达到 max_bridges，创建新的（~2-6s init）
        3. 如果达到 max_bridges 且全部繁忙，返回 LRU bridge（调用方会排队等锁）

        mcp_signature 变化时，同 model 下签名不匹配的空闲 bridge 会被淘汰重建，
        确保外部 MCP 服务的增删/启停/配置变更无需重启即可生效。

        Returns:
            (BridgeProcess, is_cached: bool)
        """
        # 模型「最大输出 Token」+ 思考开关/强度也参与 bridge 身份：变化时淘汰重建，
        # 否则编辑模型后旧 bridge 会带旧 max_tokens 复用（最长 10 分钟空闲回收才生效）。
        max_tokens = _normalize_max_tokens(model_config.get("max_tokens"))
        reasoning_config = _build_reasoning_config(
            model_config.get("thinking_enabled"), model_config.get("reasoning_effort"),
            model_config.get("default_reasoning_effort"))
        # 模型身份签名（model+api_base+api_key 哈希）：api_key/base_url 变化即视为过期，重建 bridge，
        # 否则「模型管理改密钥后」旧 bridge 仍带旧 api_key 复用。
        model_signature = _model_signature(model_config)

        # Fast path: find idle bridge
        async with self._lock:
            idle = self._find_idle_bridge(model_key, mcp_signature, model_signature, disabled_toolsets, disabled_skills, max_iterations, tool_memoization, max_tokens, reasoning_config)
            if idle is not None:
                idle.last_used_at = time.monotonic()
                return idle, True

            # Purge dead bridges
            self._purge_dead_bridges(model_key)

            # 淘汰该 model 下签名不匹配的空闲 bridge（外部 MCP 服务集/工具集/技能名单/迭代上限/工具缓存配置已变化）
            wanted = sorted(disabled_toolsets or DEFAULT_DISABLED_TOOLSETS)
            wanted_skills = sorted(disabled_skills or [])
            wanted_iter = max_iterations if max_iterations is not None else MAX_AGENT_ITERATIONS
            wanted_memo = tool_memoization if tool_memoization is not None else DEFAULT_TOOL_MEMOIZATION
            if model_key in self._bridges:
                stale = [b for b in self._bridges[model_key]
                         if b.is_alive() and not b.is_busy()
                         and (b.mcp_signature != mcp_signature
                              or b.model_signature != model_signature
                              or b.disabled_toolsets != wanted
                              or b.disabled_skills != wanted_skills
                              or b.max_iterations != wanted_iter
                              or b.tool_memoization != wanted_memo
                              or b.max_tokens != max_tokens
                              or b.reasoning_config != reasoning_config)]
                if stale:
                    for b in stale:
                        self._bridges[model_key].remove(b)
                        await b.terminate()
                    if not self._bridges[model_key]:
                        del self._bridges[model_key]
                    logger.info("[Pool] 淘汰 {} 个签名过期的 bridge (model={}, MCP 服务集/技能名单已变化)".format(
                        len(stale), model_key))

            # Check if we can create a new bridge
            can_create = self._total_bridges() < self._max_bridges
            if not can_create:
                # All bridges busy and at max — evict oldest idle (if any across all models)
                await self._evict_one_if_idle()

            can_create = self._total_bridges() < self._max_bridges

        if can_create:
            # Create new bridge outside lock
            bridge = await self._create_bridge(model_key, model_config, mcp_signature, model_signature, disabled_toolsets, disabled_skills, max_iterations, tool_memoization, max_tokens, reasoning_config, hermes_dir=hermes_dir)

            async with self._lock:
                # Check if an idle bridge appeared while we were creating
                idle = self._find_idle_bridge(model_key, mcp_signature, model_signature, disabled_toolsets, disabled_skills, max_iterations, tool_memoization, max_tokens, reasoning_config)
                if idle is not None:
                    logger.info("[Pool] Idle bridge appeared during creation, discarding new one")
                    await bridge.terminate()
                    idle.last_used_at = time.monotonic()
                    return idle, True

                if model_key not in self._bridges:
                    self._bridges[model_key] = []
                self._bridges[model_key].append(bridge)
                logger.info("[Pool] New bridge added for {}: total={}/{}, model_bridges={}".format(
                    model_key, self._total_bridges(), self._max_bridges,
                    len(self._bridges[model_key])))
                return bridge, False

        # Cannot create — all bridges busy and at max
        # Return the LRU bridge for this model (caller will queue on its lock)
        async with self._lock:
            if model_key in self._bridges and self._bridges[model_key]:
                bridge = min(self._bridges[model_key], key=lambda b: b.last_used_at)
                bridge.last_used_at = time.monotonic()
                logger.info("[Pool] All {} bridges busy for {}, queuing on LRU".format(
                    len(self._bridges[model_key]), model_key))
                return bridge, True

        # Should not reach here — fallback: create anyway
        bridge = await self._create_bridge(model_key, model_config, mcp_signature, model_signature, disabled_toolsets, disabled_skills, max_iterations, tool_memoization, max_tokens, reasoning_config, hermes_dir=hermes_dir)
        async with self._lock:
            if model_key not in self._bridges:
                self._bridges[model_key] = []
            self._bridges[model_key].append(bridge)
            return bridge, False

    async def _create_bridge(self, model_key: str, model_config: dict,
                             mcp_signature: str = "",
                             model_signature: str = "",
                             disabled_toolsets: Optional[list] = None,
                             disabled_skills: Optional[list] = None,
                             max_iterations: Optional[int] = None,
                             tool_memoization: Optional[tuple] = None,
                             max_tokens: Optional[int] = None,
                             reasoning_config: Optional[dict] = None,
                             hermes_dir: str = "") -> BridgeProcess:
        """创建新的 bridge 子进程并初始化 AIAgent"""
        python_bin = _find_hermes_python()
        if not python_bin:
            raise RuntimeError("Hermes venv Python not found")

        if not os.path.isfile(BRIDGE_SCRIPT):
            raise RuntimeError("Bridge script not found: {}".format(BRIDGE_SCRIPT))

        t0 = time.monotonic()

        # 使用 asyncio 原生子进程。
        # 显式把 bridge/AIAgent 的工作目录设为 $HOME（而非继承服务的 WORKDIR /app）：
        # 文件检测 _resolve_bare_filenames 只遍历 $HOME，若 agent 用相对路径写文件落到 /app，
        # 首轮生成的下载附件会因「文件不在被遍历目录」而漏检。与子进程兜底路径 cwd=$HOME 对齐。
        # 注入 Hermes 熔断阈值 env：桥进程内 AIAgent 的 _check_stale_giveup 每次调用时
        # 读 HERMES_STREAM_STALE_GIVEUP（默认 5），故须在 spawn 时按平台配置注入（默认 1）。
        bridge_env = dict(os.environ)
        bridge_env["HERMES_STREAM_STALE_GIVEUP"] = str(self._stale_giveup_attempts)
        # 剥离平台 JWT 签名密钥：terminal/execute_code 与 bridge 同容器共享进程树，若保留 JWT_SECRET，
        # LLM 生成的代码可自签任意用户 JWT 横向越权。bridge/Hermes CLI/terminal 均不需要 JWT_SECRET。
        bridge_env.pop("JWT_SECRET", None)
        # per-bridge 独立 HERMES_HOME：让 bridge 的 config.yaml（MCP 服务集/模型）与其它 session 物理隔离，
        # 消除全局 ~/.hermes/config.yaml 单文件被并发覆盖导致 bridge 读到别 session 配置的问题。
        if hermes_dir:
            bridge_env["HERMES_HOME"] = hermes_dir

        process = await asyncio.create_subprocess_exec(
            python_bin, "-u", BRIDGE_SCRIPT,
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            limit=BRIDGE_IO_LIMIT_BYTES,
            cwd=os.path.expanduser("~"),
            env=bridge_env,
        )

        bridge = BridgeProcess(process=process, model_key=model_key,
                               mcp_signature=mcp_signature,
                               model_signature=model_signature,
                               disabled_toolsets=sorted(disabled_toolsets or DEFAULT_DISABLED_TOOLSETS),
                               disabled_skills=sorted(disabled_skills or []),
                               max_iterations=max_iterations if max_iterations is not None else MAX_AGENT_ITERATIONS,
                               tool_memoization=tool_memoization if tool_memoization is not None else DEFAULT_TOOL_MEMOIZATION,
                               max_tokens=max_tokens,
                               reasoning_config=reasoning_config,
                               hermes_home=hermes_dir)

        # 启动后台 stderr 消费任务
        async def _read_stderr():
            stderr_lines = bridge._stderr_lines
            try:
                while True:
                    line = await process.stderr.readline()
                    if not line:
                        break
                    decoded = line.decode("utf-8", errors="replace")
                    stderr_lines.append(decoded)
                    if len(stderr_lines) > 200:
                        stderr_lines.pop(0)
                    # 桥进程 tool/trace 日志转发到 agent 日志
                    if "[Bridge]" in decoded:
                        logger.info(f"[Bridge] {decoded.strip()}")
            except Exception:
                pass

        bridge._stderr_task = asyncio.create_task(_read_stderr())

        logger.info("[Pool] Bridge process started, pid={}".format(process.pid))

        # 发送 init 命令
        init_req_id = "init_{}".format(uuid.uuid4().hex[:8])
        init_params = {
            "id": init_req_id,
            "cmd": "init",
            "model": model_config.get("model", ""),
            "base_url": model_config.get("api_base", ""),
            "api_key": model_config.get("api_key", ""),
            # 禁用与本场景无关的工具集（省每轮 schema token）：
            #   tts/图片/视频/视觉/BFL —— 多媒体生成与识别，与本体/Doris 查询无关
            #   computer_use —— 桌面控制，无关且有风险
            #   cronjob —— Hermes 自建 cron（与平台「日程/定时任务」无关，后者走 /agent-schedules）
            #   session_search —— 历史会话搜索
            #   browser/browser-cdp/browser-use/desktop_ui/kanban/homeassistant —— 浏览器/桌面/看板/智能家居
            #   feishu_drive/feishu_doc/discord/discord_admin —— 第三方协作平台集成
            #   video_gen/video —— 视频生成；project —— 项目管理
            # 保留 file、memory、skills、clarify、todo，以及 terminal——技能脚本需运行
            # python/bash，也是 _FILE_GENERATION_INSTRUCTION 落盘文件的执行通道；
            # 另保留 code_execution（execute_code 沙箱）与 x_search（X/站外搜索）。
            # 值来自平台「系统配置参数 → Hermes 工具集」（routes/hermes.py 解析后显式传入），
            # 未传入时回退 DEFAULT_DISABLED_TOOLSETS；排序保证池侧复用比较稳定。
            "disabled_toolsets": sorted(disabled_toolsets or DEFAULT_DISABLED_TOOLSETS),
            "disabled_skills": sorted(disabled_skills or []),
            "max_iterations": max_iterations if max_iterations is not None else MAX_AGENT_ITERATIONS,
            "tool_memoization_enabled": (tool_memoization if tool_memoization is not None else DEFAULT_TOOL_MEMOIZATION)[0],
            "tool_memoization_ttl_seconds": (tool_memoization if tool_memoization is not None else DEFAULT_TOOL_MEMOIZATION)[1],
            "tool_memoization_max_result_chars": (tool_memoization if tool_memoization is not None else DEFAULT_TOOL_MEMOIZATION)[2],
            "chat_lock_timeout": DEFAULT_CHAT_TIMEOUT_SECONDS,
            # 模型「最大输出 Token」+ 思考开关/强度必须透传到桥进程：pool 路径此前漏传，
            # 导致模型管理页配置的 max_tokens/thinking 全部失效，AIAgent 退回供应商默认
            # 输出上限（如 GLM/Qwen 128K），超长回答在 ~13 万字符处被截断。
            # reasoning_config 已在池层解析好（None 或 {"enabled": bool, "effort": str}）。
            "max_tokens": max_tokens,
            "reasoning_config": reasoning_config,
            "provider": _build_hermes_provider(model_config),
            # 原始供应商类型透传：bridge 需据此做供应商专有 wire shape 适配（如 Qwen enable_thinking:false）
            "provider_type": str(model_config.get("provider_type") or "").strip().upper(),
            "mcp_signature": mcp_signature,
        }

        await self._send_cmd(process, init_params)

        # 等待 init 响应（AIAgent 初始化需连接 LLM API，慢网络可能需较长时间）
        resp = await self._read_response(process, init_req_id, timeout=120,
                                         bridge=bridge)
        if resp.get("status") != "ok":
            raise RuntimeError("Bridge init failed: {}".format(resp.get("error", "unknown")))

        bridge.init_ms = resp.get("init_ms", 0)
        bridge.tool_count = resp.get("tool_count", 0)
        bridge.mcp_tool_count = resp.get("mcp_tool_count", 0)
        bridge.hermes_tool_count = resp.get("hermes_tool_count", 0)
        bridge.mcp_tools_by_server = resp.get("mcp_tools_by_server", []) or []
        bridge.last_used_at = time.monotonic()

        t1 = time.monotonic()
        logger.info(
            "[Pool] Bridge ready: model={}, init={}ms, tools={}, total={:.0f}ms".format(
                model_config.get("model"), bridge.init_ms, bridge.tool_count, (t1 - t0) * 1000
            )
        )

        return bridge

    async def _evict_one_if_idle(self):
        """淘汰一个空闲 bridge（跨所有 model 找最久未使用的）。
        只在 _lock 内调用，如果没有空闲 bridge 则不做任何事。
        """
        oldest_key = None
        oldest_bridge = None
        oldest_time = float('inf')
        for key, lst in self._bridges.items():
            for bridge in lst:
                if bridge.is_alive() and not bridge.is_busy() and bridge.last_used_at < oldest_time:
                    oldest_time = bridge.last_used_at
                    oldest_bridge = bridge
                    oldest_key = key

        if oldest_bridge is not None:
            logger.info("[Pool] Evicting idle bridge: {} (model={})".format(
                oldest_bridge.process.pid, oldest_key))
            self._bridges[oldest_key].remove(oldest_bridge)
            if not self._bridges[oldest_key]:
                del self._bridges[oldest_key]
            await oldest_bridge.terminate()

    async def cleanup(self):
        """回收空闲过久（> max_idle_seconds）或已死（exit）的 bridge 进程。

        由 agent_main 的周期后台任务定期调用；此前该方法从未被任何生产路径
        调用，导致 max_idle_seconds 形同虚设——卡死/熔断的 bridge 会一直驻留
        并被后续会话复用。回收条件：
          - 已死进程（returncode 非 None）；
          - 空闲（未被 _io_lock 占用）且 last_used_at 距今超过 max_idle_seconds。
        """
        now = time.monotonic()
        async with self._lock:
            for key in list(self._bridges.keys()):
                kept = []
                recycled = []
                for b in self._bridges[key]:
                    dead = not b.is_alive()
                    idle_expired = (
                        not dead and not b.is_busy()
                        and (now - b.last_used_at) > self._max_idle_seconds
                    )
                    if dead or idle_expired:
                        recycled.append(b)
                    else:
                        kept.append(b)

                if recycled:
                    logger.info(
                        "[Pool] Cleanup: recycling %d bridge(s) for %s (idle>%ss or dead)",
                        len(recycled), key, self._max_idle_seconds,
                    )
                    for b in recycled:
                        await b.terminate()

                if kept:
                    self._bridges[key] = kept
                else:
                    del self._bridges[key]

    async def _recycle_bridge(self, bridge: BridgeProcess):
        """从池中移除并终止一个 bridge（stale-giveup 熔断等需强制重建的场景）。

        与 idle 回收不同：不依赖空闲时长，检测到即回收，避免连续有人问时
        熔断 bridge 因 last_used_at 被不断刷新而永远无法被 idle 回收。
        """
        key = bridge.model_key
        async with self._lock:
            lst = self._bridges.get(key)
            if lst and bridge in lst:
                lst.remove(bridge)
                if not lst:
                    del self._bridges[key]
        await bridge.terminate()
        logger.info(
            "[Pool] Recycle bridge (stale-giveup): model=%s pid=%s",
            key, bridge.process.pid,
        )

    async def close_all(self):
        """关闭所有 bridge 进程"""
        async with self._lock:
            for key, lst in list(self._bridges.items()):
                for bridge in lst:
                    await bridge.terminate()
                lst.clear()
            self._bridges.clear()
            logger.info("[Pool] All bridges closed")

    # ── Public API ──────────────────────────────────────────────────

    async def init_agent(self, model_key: str, model_config: dict,
                         mcp_signature: str = "",
                         disabled_toolsets: Optional[list] = None,
                         disabled_skills: Optional[list] = None,
                         max_iterations: Optional[int] = None,
                         tool_memoization: Optional[tuple] = None,
                         hermes_dir: str = "") -> dict:
        """预初始化指定模型的 agent（可选，不调用也会在首次 chat 时自动初始化）

        mcp_signature: 外部 MCP 服务集签名，变化时强制重建 bridge 以重新发现 MCP 工具。
        hermes_dir: 该 bridge 独立 HERMES_HOME（per-bridge config.yaml 目录），隔离全局 config 并发覆盖。

        Returns:
            dict: {"init_ms": 1234, "tool_count": 28, "cached": False}
        """
        bridge, is_cached = await self._get_or_start_bridge(model_key, model_config, mcp_signature, disabled_toolsets, disabled_skills, max_iterations, tool_memoization, hermes_dir=hermes_dir)
        return {
            "init_ms": 0 if is_cached else bridge.init_ms,
            "tool_count": bridge.tool_count,
            "mcp_tool_count": bridge.mcp_tool_count,
            "hermes_tool_count": bridge.hermes_tool_count,
            "mcp_tools_by_server": bridge.mcp_tools_by_server,
            "cached": is_cached,
        }

    async def chat(
        self,
        model_key: str,
        model_config: dict,
        message: str,
        session_id: str = "",
        conversation_history: Optional[list] = None,
        ephemeral_system_prompt: str = "",
        mcp_signature: str = "",
        disabled_toolsets: Optional[list] = None,
        disabled_skills: Optional[list] = None,
        max_iterations: Optional[int] = None,
        tool_memoization: Optional[tuple] = None,
        tool_trace_max_chars: Optional[int] = None,
        tool_result_max_chars: Optional[int] = None,
        task_id: str = "",
        timeout: int | None = None,
        cancel_check: Optional[Callable[[], bool]] = None,
        on_active: Optional[Callable] = None,
        username: str = "",
        session_token: str = "",
        hermes_dir: str = "",
    ) -> AsyncGenerator[dict, None]:
        """执行对话，返回事件流

        自动选择空闲 bridge 或创建新的，同 model 多请求可并发执行。

        Args:
            model_key: 模型标识
            model_config: 模型配置
            message: 用户消息
            session_id: 会话 ID
            task_id: 任务 ID（用于在 bridge 上标记 active_task_id，供取消时判断能否安全 kill）
            cancel_check: 可选回调，拿到 io_lock 后调用；返回 True 则中止（不发起对话），
                用于排队期间被取消的任务。
            on_active: 可选回调，拿到锁且未取消时以 bridge 为参数调用，供调用方回填 bridge 引用。
            ephemeral_system_prompt: 可选的临时系统提示词（用于注入技能指令），
                通过 agent.ephemeral_system_prompt 机制传递给 Hermes AIAgent，
                仅在本次请求中生效，不会持久化。

        Yields:
            dict: 事件对象，包含 type 字段:
                - {"type": "status", "status": "queued", ...}  排队等待
                - {"type": "status", "status": "ready"}        锁已获取
                - {"type": "tool_start", "name": "...", "message": "..."}
                - {"type": "tool_end", "name": "...", "duration_ms": 1234}
                - {"type": "thinking", "content": "..."}
                - {"type": "result", "status": "ok", "response": "...", "duration_ms": 5678}
                - {"type": "error", "error": "..."}
        """
        # 熔断冷却重试：首次 + 1 次「冷却后重试」。供应商连续无响应触发熔断时，
        # 不向用户抛原始英文错误（_read_event_stream 已吞掉），回收 bridge 后等冷却
        # 结束自动走全新进程真实重试；重试仍熔断则给一句友好提示。
        max_attempts = 2
        for attempt in range(max_attempts):
            bridge, _ = await self._get_or_start_bridge(model_key, model_config, mcp_signature, disabled_toolsets, disabled_skills, max_iterations, tool_memoization, hermes_dir=hermes_dir)
            bridge.last_used_at = time.monotonic()
            bridge.chat_count += 1

            req_id = "chat_{}".format(uuid.uuid4().hex[:8])

            chat_params = {
                "id": req_id,
                "cmd": "chat",
                "message": message,
                "session_id": session_id,
                # uuid task_id（每轮全新）下发给 bridge，用于 MCP 写工具决策回填 taskId，
                # 与 hermes.py 根/步骤决策对齐（session_id 仍只用于多轮会话与 relay）。
                "task_id": task_id,
                # 终端用户 username，下发给 bridge → 经 X-Ontomind-User 头转发给 MCP server，
                # 使 IAM 细粒度授权对「真实用户经智能体调用工具」生效。
                "username": username or "",
                # 短时会话 token，下发给 bridge → 写入 env 供 terminal/execute_code 直连 REST 携带身份。
                "session_token": session_token or "",
                "conversation_history": conversation_history or [],
            }
            if ephemeral_system_prompt:
                chat_params["ephemeral_system_prompt"] = ephemeral_system_prompt
            if tool_trace_max_chars is not None:
                chat_params["tool_trace_max_chars"] = int(tool_trace_max_chars)
            if tool_result_max_chars is not None:
                chat_params["tool_result_max_chars"] = int(tool_result_max_chars)

            # 如果 bridge 正忙（全部 bridge 都在用且达到上限），通知排队
            if bridge.is_busy():
                yield {"type": "status", "status": "queued",
                       "message": "所有引擎正忙，正在排队等待..."}
            await bridge._io_lock.acquire()
            # 锁已获取，通知调用方可以开始
            yield {"type": "status", "status": "ready"}

            # 排队期间任务可能已被取消：拿到锁后立刻检查，避免本已取消的任务再发起对话
            cancelled = cancel_check is not None and cancel_check()
            if not cancelled:
                # 标记当前 bridge 正在驱动哪个 task，供取消时判断能否安全 kill
                bridge.active_task_id = task_id or None
                if on_active is not None:
                    on_active(bridge)

            # 跨副本取消兜底：粘滞失效/重启后 /cancel 可能落到其它 pod，只写 Redis 取消标志，
            # 本 pod 的 bridge 需主动轮询该标志并 kill，才能终止正在流式的对话。
            # cancel_check 内部含同步 Redis 调用，丢 asyncio.to_thread 避免阻塞事件循环。
            cancel_watcher: Optional[asyncio.Task] = None
            if not cancelled and cancel_check is not None and task_id:
                async def _watch_cancel():
                    while True:
                        await asyncio.sleep(0.5)
                        try:
                            should_cancel = await asyncio.to_thread(cancel_check)
                        except Exception:
                            should_cancel = False
                        if should_cancel and bridge.active_task_id == task_id:
                            # 与 /cancel 端点一致的直接 kill（terminate() 会抢 _io_lock 死锁）
                            try:
                                bridge.process.kill()
                            except Exception:
                                pass
                            return
                cancel_watcher = asyncio.create_task(_watch_cancel())

            try:
                if cancelled:
                    yield {"type": "cancelled", "message": "任务已取消"}
                    return
                await self._send_cmd(bridge.process, chat_params)
                async for event in self._read_event_stream(bridge.process, req_id, timeout=timeout, bridge=bridge):
                    yield event
            finally:
                if cancel_watcher is not None:
                    cancel_watcher.cancel()
                bridge.active_task_id = None
                bridge._io_lock.release()

                # stale-giveup 熔断的 bridge 主动回收：不能依赖空闲超时（连续有人问时
                # last_used_at 被不断刷新，永远走不到 idle > max_idle_seconds）。
                if getattr(bridge, "stale_giveup", False):
                    try:
                        await self._recycle_bridge(bridge)
                    except Exception as e:
                        logger.warning(f"[Pool] Recycle stale-giveup bridge failed (non-fatal): {e}")

            # 熔断后冷却重试：_read_event_stream 已吞掉原始错误，只置了 stale_giveup 标记。
            hit_stale_giveup = getattr(bridge, "stale_giveup", False)
            if not hit_stale_giveup:
                return

            if attempt + 1 < max_attempts:
                cooldown = self._stale_giveup_cooldown_seconds
                await asyncio.sleep(cooldown)

        # 重试仍熔断：给一句友好提示，不抛原始英文熔断详情
        yield {"type": "error", "error": "模型暂时无法响应，请稍后再试"}

    async def ping(self, model_key: str) -> bool:
        """检查指定模型的 bridge 是否存活（ping 第一个空闲或任意存活 bridge）"""
        async with self._lock:
            if model_key not in self._bridges:
                return False
            # 找第一个存活 bridge
            for bridge in self._bridges[model_key]:
                if bridge.is_alive():
                    break
            else:
                return False

        req_id = "ping_{}".format(uuid.uuid4().hex[:8])
        await bridge._io_lock.acquire()
        try:
            await self._send_cmd(bridge.process, {"id": req_id, "cmd": "ping"})
            resp = await self._read_response(bridge.process, req_id, timeout=5)
            return resp.get("status") == "ok"
        except Exception:
            return False
        finally:
            bridge._io_lock.release()

    # ── Internal Helpers ────────────────────────────────────────────

    async def _send_cmd(self, process: asyncio.subprocess.Process, cmd: dict):
        """发送 JSON 命令到 bridge 进程"""
        line = json.dumps(cmd, ensure_ascii=False) + "\n"
        try:
            process.stdin.write(line.encode())
            await process.stdin.drain()
        except (BrokenPipeError, ConnectionResetError):
            raise RuntimeError("Bridge process pipe broken")

    @staticmethod
    def _stderr_tail(bridge: BridgeProcess, max_lines: int = 20,
                     max_chars: int = 500) -> str:
        """Return the last few stderr lines of a bridge process, for diagnostics."""
        if bridge is None or not bridge._stderr_lines:
            return ""
        return "".join(bridge._stderr_lines[-max_lines:])[-max_chars:]

    @staticmethod
    def _read_container_memory_limit() -> Optional[str]:
        """读取容器 cgroup 内存上限，返回人类可读字符串（如 "5.0GiB"）；读不到返回 None。"""
        for path in (
            "/sys/fs/cgroup/memory.max",                    # cgroup v2
            "/sys/fs/cgroup/memory/memory.limit_in_bytes",  # cgroup v1
        ):
            try:
                with open(path, "r", encoding="utf-8") as f:
                    raw = f.read().strip()
                val = int(raw)
            except (OSError, ValueError):
                continue
            # "max" / 0 / 接近无限大 = 未设上限
            if val <= 0 or val >= (1 << 60):
                continue
            gib = val / (1024 ** 3)
            return "{:.1f}GiB".format(gib) if gib >= 1 else "{}MiB".format(int(val / (1024 ** 2)))
        return None

    @staticmethod
    def _read_container_memory_usage() -> Optional[str]:
        """读取容器 cgroup 当前内存用量（主进程 + 各 bridge + 页缓存），
        返回人类可读字符串（如 "4.8GiB"）；读不到返回 None。"""
        for path in (
            "/sys/fs/cgroup/memory.current",                # cgroup v2
            "/sys/fs/cgroup/memory/memory.usage_in_bytes",  # cgroup v1
        ):
            try:
                with open(path, "r", encoding="utf-8") as f:
                    val = int(f.read().strip())
            except (OSError, ValueError):
                continue
            if val < 0:
                continue
            gib = val / (1024 ** 3)
            return "{:.1f}GiB".format(gib) if gib >= 1 else "{}MiB".format(int(val / (1024 ** 2)))
        return None

    def _bridge_exit_detail(self, exit_code) -> str:
        """构造 bridge 崩溃的详细说明：退出码 → 原因 + 当前并发/内存 + 处置建议。

        让 "bridge process exited" 这类报错能一眼定位是 cgroup OOM（内存不足）
        还是原生崩溃，并给出可执行的扩容/降并发步骤。
        """
        code = int(exit_code) if exit_code is not None else 0
        if code in (-9, 137):
            cause = "SIGKILL(exit={})：容器内存不足，cgroup OOM killer 杀掉 bridge 子进程".format(code)
            fix = (
                "扩容：改 docker/.env 的 AGENT_MEM_LIMIT（Dots 服务用 DOTS_MEM_LIMIT，默认 5G）调大（如 8G）后 "
                "docker compose up -d --force-recreate ontomind-agent（Dots 为 ontomind-dots）；"
                "或降并发：平台「系统管理→系统配置参数」下调 agent.chat.max-concurrent-chats"
                "（Dots 为 agent.dots.max-concurrent-chats）。确认 OOM：docker inspect <容器> | grep -i oom 看 OOMKilled"
            )
        elif code in (-11, 139):
            cause = "SIGSEGV(exit={})：原生段错误崩溃（arm64 经 QEMU 模拟 x86 镜像或旧版 qemu<8.2 缺 MOPS）".format(code)
            fix = "确认为原生 arm64 镜像 + 新版 qemu(>=8.2)，详见部署指南 §8.14"
        else:
            cause = "exit={}：未知退出码".format(code)
            fix = "见下方 stderr 尾部定位具体原因"

        mem = self._read_container_memory_limit() or "未知(默认 5G)"
        used = self._read_container_memory_usage()
        mem_detail = mem + ("，当前已用≈{}".format(used) if used else "")
        try:
            total = sum(len(lst) for lst in list(self._bridges.values()))
        except Exception:
            total = -1
        return (
            "Bridge 子进程崩溃退出：{cause}。"
            "当前并发上限={max_bridges}，存活 bridge={total}，容器内存上限≈{mem_detail}，"
            "内存估算 ≈ 200MB×并发 + 主进程 213MB + 峰值余量。处置：{fix}"
        ).format(
            cause=cause,
            max_bridges=self._max_bridges,
            total=total,
            mem_detail=mem_detail,
            fix=fix,
        )

    async def _read_response(self, process: asyncio.subprocess.Process, req_id: str,
                             timeout: int = 120, bridge: BridgeProcess = None) -> dict:
        """读取指定 req_id 的结果响应"""
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if process.returncode is not None:
                stderr_tail = self._stderr_tail(bridge)
                detail = self._bridge_exit_detail(process.returncode)
                if stderr_tail:
                    detail += " stderr: {}".format(stderr_tail)
                raise RuntimeError(detail)

            try:
                line_bytes = await asyncio.wait_for(
                    process.stdout.readline(),
                    timeout=min(5, deadline - time.monotonic())
                )
            except asyncio.TimeoutError:
                continue

            if not line_bytes:
                await asyncio.sleep(0.1)
                continue

            line = line_bytes.decode("utf-8", errors="replace")

            try:
                data = json.loads(line.strip())
                if data.get("id") == req_id and data.get("type") == "result":
                    return data
            except json.JSONDecodeError:
                logger.warning("[Pool] Invalid JSON from bridge: {}".format(line[:200]))
                continue

        # 超时：收集 stderr 用于调试
        stderr_tail = self._stderr_tail(bridge, max_lines=30, max_chars=1000)
        raise RuntimeError(
            "Bridge response timeout after {}s for req_id={}. stderr tail: {}".format(
                timeout, req_id, stderr_tail
            )
        )

    async def _read_event_stream(self, process: asyncio.subprocess.Process,
                                  req_id: str,
                                  timeout: int | None = None,
                                  bridge: BridgeProcess = None) -> AsyncGenerator[dict, None]:
        """读取事件流，直到收到 type=result"""
        if timeout is None:
            timeout = DEFAULT_CHAT_TIMEOUT_SECONDS
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if process.returncode is not None:
                stderr_tail = self._stderr_tail(bridge)
                detail = self._bridge_exit_detail(process.returncode)
                if stderr_tail:
                    detail += " stderr: {}".format(stderr_tail)
                logger.error("[Pool] " + detail)
                yield {"type": "error", "error": detail}
                return

            try:
                line_bytes = await asyncio.wait_for(
                    process.stdout.readline(),
                    timeout=min(5, deadline - time.monotonic())
                )
            except asyncio.TimeoutError:
                continue

            if not line_bytes:
                if process.returncode is not None:
                    stderr_tail = self._stderr_tail(bridge)
                    detail = self._bridge_exit_detail(process.returncode)
                    if stderr_tail:
                        detail += " stderr: {}".format(stderr_tail)
                    logger.error("[Pool] " + detail)
                    yield {"type": "error", "error": detail}
                    return
                await asyncio.sleep(0.05)
                continue

            line = line_bytes.decode("utf-8", errors="replace")

            try:
                data = json.loads(line.strip())
            except json.JSONDecodeError:
                continue

            if data.get("id") != req_id:
                continue

            if data.get("type") == "result":
                # 检测 stale-giveup 熔断：AIAgent 连续 N 次（HERMES_STREAM_STALE_GIVEUP，
                # 平台默认 1 = 约 180s）无响应后返回「Provider has been unresponsive…」。
                # 不向调用方抛原始英文错误，仅标记 bridge 须回收，交由 chat() 冷却重试。
                if (data.get("status") == "error"
                        and "has been unresponsive" in str(data.get("error", ""))):
                    if bridge is not None:
                        bridge.stale_giveup = True
                    return
                yield data
                return

            yield data

        yield {"type": "error", "error": "Chat timeout after {}s".format(timeout)}


# 全局单例
_pool: Optional[HermesAgentPool] = None


def get_hermes_pool() -> HermesAgentPool:
    """获取全局 HermesAgentPool 单例"""
    global _pool
    if _pool is None:
        _pool = HermesAgentPool()
    return _pool


async def shutdown_hermes_pool():
    """应用关闭时清理所有 bridge 进程"""
    global _pool
    if _pool is not None:
        await _pool.close_all()
        _pool = None
        logger.info("[Pool] Hermes agent pool shut down")
