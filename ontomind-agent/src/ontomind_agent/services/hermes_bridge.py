#!/usr/bin/env python3
"""
Hermes Agent Bridge — 持久化 AIAgent 进程

运行在 Hermes venv 中，通过 stdin/stdout JSON 协议与 ontomind-agent 服务通信。
每行一个 JSON 对象，请求和事件均以换行符分隔。

协议:
  → {"id": "req_1", "cmd": "init", "model": "...", "base_url": "...", "api_key": "..."}
  ← {"id": "req_1", "type": "result", "status": "ok", "init_ms": 1234}

  → {"id": "req_2", "cmd": "chat", "message": "hi", "session_id": "..."}
  ← {"id": "req_2", "type": "tool_start", "name": "search", "message": "..."}
  ← {"id": "req_2", "type": "tool_end", "name": "search", "duration_ms": 1200}
  ← {"id": "req_2", "type": "thinking", "content": "..."}
  ← {"id": "req_2", "type": "llm_round_start", "round": 1}
  ← {"id": "req_2", "type": "llm_round_end", "round": 1, "duration_ms": 2100}
  ← {"id": "req_2", "type": "result", "status": "ok", "response": "full text"}

  → {"id": "req_3", "cmd": "ping"}
  ← {"id": "req_3", "type": "result", "status": "ok"}

  → {"id": "req_4", "cmd": "shutdown"}
  ← {"id": "req_4", "type": "result", "status": "ok"}
"""

import hashlib
import json
import os
import re
import sys
import time
import traceback
import threading
from datetime import datetime

# ── Hermes imports (may fail if hermes-agent is not installed) ──────────
try:
    from cli import AIAgent  # noqa: E402
    _HERMES_AVAILABLE = True
except ImportError as e:
    AIAgent = None
    _HERMES_AVAILABLE = False
    _HERMES_IMPORT_ERROR = str(e)

try:
    from tools.mcp_tool import discover_mcp_tools  # noqa: E402
    _MCP_AVAILABLE = True
except ImportError as e:
    discover_mcp_tools = None
    _MCP_AVAILABLE = False
    _MCP_IMPORT_ERROR = str(e)

# 分开展示各 MCP 服务的工具数（get_mcp_status 在较新 hermes 才提供，缺失则回退聚合计数）
try:
    from tools.mcp_tool import get_mcp_status  # noqa: E402
except ImportError:
    get_mcp_status = None

# 按轮次注入 MCP 请求头 X-Ontomind-Task-Id 的 contextvar setter（较新 hermes 才提供）。
# 桥进程把 chat 下发的 uuid task_id 写入该 contextvar，框架 MCP 工具 handler 读取后
# 作为写工具决策的 taskId，使其与 hermes.py 的根/步骤决策共享同一任务流程。
try:
    from tools.mcp_tool import set_ontomind_task_id  # noqa: E402
except ImportError:
    set_ontomind_task_id = None

# 按轮次注入 MCP 请求头 X-Ontomind-User 的 contextvar setter（较新 hermes 才提供）。
# 桥进程把 chat 下发的终端用户 username 写入该 contextvar，框架 MCP 工具 handler 读取后
# 作为 X-Ontomind-User 头转发给 MCP server，使 IAM 细粒度授权对「用户经智能体调用工具」生效。
try:
    from tools.mcp_tool import set_ontomind_user  # noqa: E402
except ImportError:
    set_ontomind_user = None

# 按轮次注入 MCP 请求头 X-Ontomind-Session-Token 的 contextvar setter（Gitee fork 提供，
# 见下方 mcp_tool.py 补丁）。桥进程把 chat 下发的短时会话 token 写入该 contextvar，框架 MCP
# 工具 handler 读取后作为 X-Ontomind-Session-Token 头转发给 MCP server，作为身份权威来源
# （替代可被 terminal 伪造的 X-Ontomind-User，堵住读 config.yaml 里 MCP API key 后横向越权）。
try:
    from tools.mcp_tool import set_ontomind_session_token  # noqa: E402
except ImportError:
    set_ontomind_session_token = None

# Ensure Hermes home is set (don't override if already configured)
os.environ.setdefault("HERMES_HOME", os.path.expanduser("~/.hermes"))

# Redirect stdout to stderr for all logging from Hermes modules
# We reserve stdout exclusively for the JSON protocol
_real_stdout = sys.stdout
sys.stdout = sys.stderr

# 智能体最大迭代轮数兜底默认值。真正的取值由 hermes_pool.MAX_AGENT_ITERATIONS 通过
# init 命令的 max_iterations 参数下发（bridge 是独立进程，无法 import hermes_pool），
# 这里仅是「池未传参」时的防御性回退，语义与 config YAML 的 max_turns 一致。
_DEFAULT_MAX_ITERATIONS = 30

# chat 锁等待超时兜底默认值（秒）。真正取值由 hermes_pool 通过 init 命令的
# chat_lock_timeout 参数下发（bridge 是独立进程，无法 import hermes_pool）。
# 注：这是桥进程内部锁的等待兜底，非单次对话执行超时——执行超时由池层事件流读取
# 超时控制（hermes_pool.DEFAULT_CHAT_TIMEOUT_SECONDS，可被平台「系统配置参数」覆盖）。
_DEFAULT_CHAT_LOCK_TIMEOUT = 3600

# 桥进程兜底禁用的工具集（仅在池未传 disabled_toolsets 时生效）。
# 与 hermes_pool 的 init 参数保持一致：禁多媒体/代码执行/桌面控制/自建 cron/会话搜索。
# 本体智能体精简：额外禁用与本体/数据源分析无关的工具集，避免 32 个工具 schema 撑爆系统提示词。
# 保留 file、memory、skills、clarify、todo，以及 terminal——技能脚本需运行
# python/bash，也是 _FILE_GENERATION_INSTRUCTION 落盘文件的执行通道；
# 另保留 code_execution（execute_code 沙箱）与 x_search（X/站外搜索）。
_DEFAULT_DISABLED_TOOLSETS = [
    "tts",
    "image_gen",
    "vision",
    "bfl",
    "computer_use",
    "cronjob",
    "delegation",
    "session_search",
    "browser",
    "browser-cdp",
    "browser-use",
    "desktop_ui",
    "kanban",
    "homeassistant",
    "feishu_drive",
    "feishu_doc",
    "discord",
    "discord_admin",
    "video_gen",
    "video",
    "project",
    "web",
]

# 桥进程兜底禁用的默认技能名单（仅在池未传 disabled_skills 时生效）。
# 技能禁用不是 AIAgent 构造参数，而是通过 config.yaml 的 skills.disabled 生效——
# Hermes 技能发现（_find_all_skills → get_disabled_skill_names）在 AIAgent 构造时读取
# config.yaml 并按 SKILL.md frontmatter 的 name 匹配过滤。此处仅用于「重建比较签名」：
# disabled_skills 变化时强制重建 AIAgent，让桥进程重新读 config.yaml 以重新发现技能。
_DEFAULT_DISABLED_SKILLS = []

# ── 工具结果 memoization（只读工具级缓存）─────────────────────────────────
# 只读工具（read_file / search_files / Doris execute_query 等）在同一入参下结果
# 短期内不变，跨「轮/请求」复用可减少重复读盘、重复查库，并让同一轮内的重复查询
# 返回一致结果。仅包裹 registry.dispatch 这一个统一入口（agent 循环的
# model_tools 两处调用均经此），且只缓存「只读工具 + 无 error 的字符串结果」；
# 副作用工具（write_file / terminal / execute_code 等）一律直通，绝不缓存。
# 写文件工具（write_file / patch）会清空缓存，避免「写后读」拿到旧内容。
_TOOL_MEMO_ENABLED = os.environ.get("TOOL_MEMOIZATION_ENABLED", "1") not in ("0", "false", "False")
_TOOL_MEMO_TTL = float(os.environ.get("TOOL_MEMOIZATION_TTL_SECONDS", "300"))
# 只读工具结果缓存的单条大小上限（字符数）：超过则不缓存，避免 Doris 大明细查询
# （如 LIMIT 10000 的 SELECT *）把几 MB 的字符串塞进进程内缓存、撑爆内存。
_TOOL_MEMO_MAX_RESULT_CHARS = int(os.environ.get("TOOL_MEMOIZATION_MAX_RESULT_CHARS", "50000"))
# 工具事件（tool_start/tool_end）携带的输入/输出字符上限，供决策审计「中间结果」展示。
# 默认 50000（对齐 tool_memoization_max_result_chars）；运行时由池层 chat 参数 tool_trace_max_chars
# 下发覆盖（handle_chat 里更新），超大工具输出（如 Doris 大明细查询）仍在此防呆，避免几 MB 字符串撑爆 stdout。
_TOOL_EVENT_MAX_CHARS = 50000
# 返回给模型的单条工具结果字符上限（默认 12000，运行时由池层 chat 参数 tool_result_max_chars 覆盖）。
# 超过上限时完整结果落盘到 ~/.hermes/tool-results/，仅把头部 + 完整文件路径返回模型；
# 模型需要细节时用 read_file(offset/limit) 或 execute_code 读取文件，避免大 dump 每轮重复占用上下文。
_DEFAULT_TOOL_RESULT_MAX_CHARS = 12000
_TOOL_RESULT_MAX_CHARS = _DEFAULT_TOOL_RESULT_MAX_CHARS
# 只读工具名匹配（小写子串）：read_file/search_files 为 Hermes 原生工具；Doris 数据源
# 经 MCP 暴露为 mcp__Doris-MCP__<tool>，execute_query / doris_query 均为只读查询；
# 下述 ontomind-kb 只读本体查询工具同样可缓存，减少同任务重复查询。
_READONLY_TOOL_PATTERNS = (
    "read_file", "search_files", "execute_query", "doris_query",
    "sparql_query", "get_ontology_schema", "search_concepts", "ontology_overview",
    "get_class_hierarchy", "get_property_info", "get_individuals", "get_individual_details",
    "get_statistics", "entity_full_profile", "list_ontologies", "describe_class",
    "catalog_", "list_tables", "get_table_schema",
)
# 写文件/写图工具（小写子串）：命中即清空只读缓存，保证写后读不返回旧内容
_FILE_WRITE_TOOL_PATTERNS = ("write_file", "patch", "knowledge_update", "delete_swrl_rule")
# 运行时统计（每轮 chat 重置），用于可观测性日志与 result 事件 metrics 字段
_tool_result_metrics = {"calls": 0, "chars": 0, "max_chars": 0}
_tool_memo_state = {"installed": False, "cache": {}, "lock": threading.Lock()}


def _dedupe_mcp_payload(text: str) -> str:
    """压缩 Hermes MCP 工具返回信封：去掉与 result 同源的 structuredContent 重复与协议噪音 _meta。

    Hermes mcp_tool 会把 MCP 返回的 content(text) 和 structuredContent(JSON) 同时拼进一个
    JSON 字符串；对 Doris 等 MCP 服务二者是同一份数据，导致模型上下文白读两遍。这里仅在
    structuredContent 与 result（JSON 解析后）语义相等时删除重复键，不改动任何原始数据。
    """
    if not isinstance(text, str) or len(text) < 32:
        return text
    stripped = text.lstrip()
    if not stripped.startswith("{"):
        return text
    try:
        obj = json.loads(text)
    except Exception:
        return text
    if not isinstance(obj, dict):
        return text
    changed = False
    if "structuredContent" in obj and "result" in obj:
        inner = obj.get("result")
        inner_obj = inner
        if isinstance(inner, str):
            try:
                inner_obj = json.loads(inner)
            except Exception:
                inner_obj = None
        sc = obj.get("structuredContent")
        if inner_obj is not None and sc == inner_obj:
            obj.pop("structuredContent", None)
            changed = True
    meta = obj.get("_meta")
    if isinstance(meta, dict) and meta:
        if all(str(k).startswith(("io.modelcontextprotocol", "modelcontextprotocol")) or k == "serverInfo"
               for k in meta.keys()):
            obj.pop("_meta", None)
            changed = True
    if not changed:
        return text
    try:
        return json.dumps(obj, ensure_ascii=False, default=str)
    except Exception:
        return text


def _save_tool_result_and_truncate(tool_name: str, text: str) -> str:
    """超过上限的工具结果：完整内容落盘，返回「头部 + 文件指针」；落盘失败则原样返回不丢数据。"""
    limit = int(_TOOL_RESULT_MAX_CHARS or 0)
    if limit <= 0 or not isinstance(text, str) or len(text) <= limit:
        return text
    try:
        out_dir = os.path.join(os.path.expanduser("~"), ".hermes", "tool-results")
        os.makedirs(out_dir, exist_ok=True)
        safe = re.sub(r"[^A-Za-z0-9_.-]", "_", (tool_name or "tool"))[:48]
        fname = "{}_{}_{}.txt".format(int(time.time() * 1000), safe, _uuid4_hex()[:6])
        fpath = os.path.join(out_dir, fname)
        with open(fpath, "w", encoding="utf-8") as f:
            f.write(text)
        # 轻量清理：最多保留 300 个结果文件、清理 24h 前的旧文件，避免容器磁盘被大结果撑满
        try:
            import glob
            now_ts = time.time()
            files = sorted(glob.glob(os.path.join(out_dir, "*.txt")), key=lambda x: os.path.getmtime(x))
            for old in files[:-300]:
                try:
                    os.remove(old)
                except OSError:
                    pass
            for old in files[-300:]:
                try:
                    if now_ts - os.path.getmtime(old) > 86400:
                        os.remove(old)
                except OSError:
                    pass
        except Exception:
            pass
    except Exception:
        return text
    head = text[:limit]
    note = (
        "\n\n[工具结果已截断：原始共 {} 字符，仅显示前 {} 字符。"
        "完整内容已保存到文件 `{}`（容器内路径）。如需细节请用 read_file 分段读取该文件，"
        "或用 execute_code 在脚本中读取/聚合后只输出摘要；不要重复调用同一工具拉取相同大结果。]"
    ).format(len(text), limit, fpath)
    return head + note


def _uuid4_hex() -> str:
    import uuid
    return uuid.uuid4().hex


def _process_tool_result(tool_name: str, result):
    """统一工具结果后处理：MCP 信封去重 + 超长截断落盘 + 指标统计（仅字符串结果）。"""
    if isinstance(result, str):
        result = _dedupe_mcp_payload(result)
        result = _save_tool_result_and_truncate(tool_name, result)
        try:
            n = len(result)
            _tool_result_metrics["chars"] += n
            if n > _tool_result_metrics["max_chars"]:
                _tool_result_metrics["max_chars"] = n
        except Exception:
            pass
    return result


def _install_tool_memoization():
    """包裹 registry.dispatch：对所有工具结果做去重/截断落盘，为只读工具加结果缓存（幂等，仅安装一次）。

    注意：即使 tool_memoization_enabled=false 也须安装包装器（结果截断/去重仍生效，只是不缓存）。
    """
    if _tool_memo_state["installed"]:
        return
    try:
        from tools.registry import registry as _registry
    except Exception:
        return
    _tool_memo_state["installed"] = True
    _orig_dispatch = _registry.dispatch
    _cache = _tool_memo_state["cache"]
    _lock = _tool_memo_state["lock"]

    def _is_readonly(name):
        n = (name or "").lower()
        return any(p in n for p in _READONLY_TOOL_PATTERNS)

    def _is_file_write(name):
        n = (name or "").lower()
        return any(p in n for p in _FILE_WRITE_TOOL_PATTERNS)

    def _memo_dispatch(name, args, *a, **kw):
        # 写文件工具：直通并清空只读缓存（写后读不能拿旧内容）
        if _is_file_write(name):
            with _lock:
                _cache.clear()
            return _process_tool_result(name, _orig_dispatch(name, args, *a, **kw))
        # 非只读工具直通（含 terminal/execute_code 等副作用工具），但仍做结果去重/截断
        if not _is_readonly(name) or not _TOOL_MEMO_ENABLED:
            return _process_tool_result(name, _orig_dispatch(name, args, *a, **kw))
        # 缓存键仅用 (name, args)，刻意排除 task_id/session_id/user_task 等请求
        # 上下文 kwarg——只读工具的结果只取决于入参，与所属轮次/会话无关。
        try:
            key = json.dumps((name, args), sort_keys=True, ensure_ascii=False, default=str)
        except Exception:
            return _process_tool_result(name, _orig_dispatch(name, args, *a, **kw))
        now = time.monotonic()
        with _lock:
            hit = _cache.get(key)
        if hit is not None and (now - hit[0]) < _TOOL_MEMO_TTL:
            return hit[1]
        result = _orig_dispatch(name, args, *a, **kw)
        result = _process_tool_result(name, result)
        # 只缓存无 error、且不超过大小上限的字符串结果（dict/多模态/异常结果不缓存；
        # 超大结果不缓存，避免 Doris 大明细查询撑爆进程内缓存）
        if (isinstance(result, str) and '"error"' not in result[:200]
                and len(result) <= _TOOL_MEMO_MAX_RESULT_CHARS):
            with _lock:
                _cache[key] = (now, result)
                # 低频粗清理，防止进程内缓存无界增长
                if len(_cache) > 4096:
                    cutoff = now - _TOOL_MEMO_TTL * 4
                    for k in [k for k, (ts, _) in _cache.items() if ts < cutoff]:
                        _cache.pop(k, None)
        return result

    _registry.dispatch = _memo_dispatch


def _json_response(obj):
    """Write a JSON object to the real stdout, followed by newline, then flush."""
    line = json.dumps(obj, ensure_ascii=False, default=str)
    _real_stdout.write(line + "\n")
    _real_stdout.flush()


# Hermes 为支持 resources/prompts 能力而自动生成的原生工具后缀。
# 这些工具（list_resources/read_resource/list_prompts/get_prompt）并非外部 MCP 服务
# 自身暴露的工具，却被计入 _registered_tool_names，导致「每服务工具数」虚增：
# 如 Doris-MCP 实际 8 个工具（tools/list），Hermes 端却统计成 12 个（8 + 4 个原生工具）。
# 统计口径须与「外部 MCP 服务 → MCP工具 → 查看」（tools/list）一致，故剔除。
_MCP_UTILITY_TOOL_SUFFIXES = (
    "__list_resources",
    "__read_resource",
    "__list_prompts",
    "__get_prompt",
)


def _is_mcp_utility_tool(tool_name: str) -> bool:
    """判断注册工具名是否为 Hermes 自动生成的原生工具（非外部服务自身工具）。"""
    return (tool_name or "").endswith(_MCP_UTILITY_TOOL_SUFFIXES)


def _mcp_server_breakdown(tool_names=None) -> list:
    """返回已连接 MCP 服务各自的「真实工具数」[{name, count}]，供前端按来源分开展示。

    用 discover_mcp_tools() 的注册工具名（``mcp__<server>__<tool>``）按服务归组计数，
    而非 get_mcp_status() 的 tools 字段——后者含 Hermes 自动生成的原生工具
    （list_resources/read_resource/list_prompts/get_prompt），会把外部服务工具数虚增。
    服务原始名（如 ``Doris-MCP``）取自 get_mcp_status()；get_mcp_status 缺失或调用失败
    时返回空列表，调用方回退到聚合的 ``mcp_tool_count``。
    """
    if get_mcp_status is None:
        return []
    try:
        status = get_mcp_status()
    except Exception:
        return []
    if tool_names is None:
        if discover_mcp_tools is None:
            return []
        try:
            tool_names = discover_mcp_tools()
        except Exception:
            tool_names = []

    # 按 sanitize 后的服务名归组「真实工具数」（剔除原生工具）
    raw_by_server: dict = {}
    for full_name in (tool_names or []):
        name = str(full_name or "")
        if not name.startswith("mcp__") or _is_mcp_utility_tool(name):
            continue
        rest = name[len("mcp__"):]
        server = rest.split("__", 1)[0] if "__" in rest else rest
        if server:
            raw_by_server[server] = raw_by_server.get(server, 0) + 1

    def _sanitize(s: str) -> str:
        return re.sub(r"[^A-Za-z0-9_]", "_", s or "")

    out = []
    for s in status:
        if not isinstance(s, dict) or not s.get("connected"):
            continue
        name = s.get("name", "?")
        cnt = raw_by_server.get(_sanitize(name))
        # 只采信 discover_mcp_tools() 的真实工具归组计数；匹配不到（服务仅剩原生工具、
        # 或 discover 部分失败）时直接跳过，不再退回 get_mcp_status 的注册数——
        # 那会把 Hermes 自动生成的原生工具又算进去，等于白修。
        if cnt:
            out.append({"name": name, "count": cnt})
    return out


class HermesBridge:
    """Manages a single AIAgent instance and routes chat requests."""

    def __init__(self):
        self.agent = None
        self.current_model_key = None
        self._mcp_discovered = False
        self._mcp_tool_count = 0  # discover_mcp_tools() 发现的 MCP 工具数（晚绑定注入前先记下）
        self._mcp_tools_by_server = []  # 各 MCP 服务工具数 [{name, count}]，供前端分开展示
        self._mcp_signature = None  # 外部 MCP 服务集签名，变化时强制重建 AIAgent
        self._disabled_toolsets = None  # 当前 AIAgent 禁用的工具集，变化时强制重建
        self._disabled_skills = None  # 当前禁用的默认技能名单（config.yaml skills.disabled），变化时强制重建
        self._max_tokens = None  # 当前 AIAgent 最大输出 token（模型管理页配置），变化时强制重建
        self._reasoning_config = None  # 当前思考开关/强度映射（AIAgent.reasoning_config），变化时强制重建
        self._provider = None  # 当前传给 Hermes 的 provider（决定 reasoning wire shape），变化时强制重建
        self._request_overrides = None  # 当前附加请求覆盖（如 Qwen enable_thinking:false），变化时强制重建
        self._chat_lock = threading.Lock()
        self._chat_lock_timeout = _DEFAULT_CHAT_LOCK_TIMEOUT
        # 当前 chat 请求内的 LLM 轮次状态（thinking_callback 的 spinner/空串构成轮边界）
        self._llm_round_index = 0        # 本轮 chat 已触发的 LLM 轮次计数（spinner 触发递增）
        self._llm_round_start_mono = None  # 当前轮 LLM 调用开始时间（monotonic）
        # 一轮内 thinking_callback 会收到两次空串：第一次是 on_first_delta（首 token），
        # 第二次才是本轮 LLM 调用真正结束。据此只把第二次当作 llm_round_end，
        # 否则 duration_ms 只含首字延迟 TTFT，导致「LLM 轮耗时」被低估。
        self._llm_round_first_empty = False

    def _ensure_mcp(self):
        """Ensure MCP tools are discovered (one-time operation)."""
        if self._mcp_discovered:
            return
        if not _MCP_AVAILABLE:
            print(f"[Bridge] MCP SDK not available: {_MCP_IMPORT_ERROR}", file=sys.stderr)
            self._mcp_discovered = True  # Don't retry
            self._mcp_tool_count = 0
            return
        try:
            t0 = time.monotonic()
            mcp_tools = discover_mcp_tools()
            t1 = time.monotonic()
            # 工具数剔除 Hermes 自动生成的原生工具（list_resources/read_resource/
            # list_prompts/get_prompt），与「外部 MCP 服务 → 查看」的 tools/list 口径一致，
            # 否则 Doris-MCP 的 8 个工具会被误计为 12 个。
            self._mcp_tool_count = len([t for t in (mcp_tools or []) if not _is_mcp_utility_tool(str(t))])
            self._mcp_tools_by_server = _mcp_server_breakdown(mcp_tools)
            print(f"[Bridge] MCP tools discovered: {self._mcp_tool_count} tools in {(t1-t0)*1000:.0f}ms",
                  file=sys.stderr)
            self._mcp_discovered = True
        except Exception as e:
            print(f"[Bridge] MCP discovery failed: {e}", file=sys.stderr)
            self._mcp_discovered = True  # Don't retry on failure
            self._mcp_tool_count = 0

    @staticmethod
    def _tool_name(t) -> str:
        """从工具定义（OpenAI 格式 dict ``{"function": {"name": ...}}`` 或对象）提取 name。"""
        if isinstance(t, dict):
            fn = t.get("function")
            if isinstance(fn, dict):
                return fn.get("name", "") or ""
            return t.get("name", "") or ""
        return getattr(t, "name", "") or ""

    @classmethod
    def _count_tools(cls, tools, mcp_count: int = 0):
        """统计工具总数与 MCP 工具数。

        Hermes 原生工具 = ``agent.tools`` 中非 ``mcp__`` 前缀的工具数。
        MCP 工具数由调用方传入（``discover_mcp_tools()`` 的结果，即
        ``self._mcp_tool_count``）——MCP 工具在 AIAgent 构建后由
        ``refresh_agent_mcp_tools`` 晚绑定注入，构造那一刻 ``agent.tools``
        里还没有，直接数 ``mcp__`` 前缀会得到 0（误导，看起来像 MCP 没加载）。
        """
        hermes = sum(1 for t in (tools or []) if not cls._tool_name(t).startswith("mcp__"))
        return hermes + mcp_count, mcp_count

    def handle_init(self, req_id: str, params: dict):
        """Initialize or re-initialize the AIAgent with given model config."""
        if not _HERMES_AVAILABLE:
            _json_response({"id": req_id, "type": "result", "status": "error",
                           "error": f"Hermes CLI not installed: {_HERMES_IMPORT_ERROR}"})
            return

        # 只读工具结果缓存配置（enabled + ttl + max_result_chars）由池层按 bridge 身份下发：
        # 每个 bridge 进程内固定，故在安装前同步到模块级全局，
        # _install_tool_memoization 与缓存命中/清理都读这里。
        tool_memo_enabled = bool(params.get("tool_memoization_enabled", True))
        tool_memo_ttl = float(params.get("tool_memoization_ttl_seconds", 300))
        tool_memo_max_chars = int(params.get("tool_memoization_max_result_chars", 50000))
        global _TOOL_MEMO_ENABLED, _TOOL_MEMO_TTL, _TOOL_MEMO_MAX_RESULT_CHARS
        global _TOOL_RESULT_MAX_CHARS
        _TOOL_MEMO_ENABLED = tool_memo_enabled
        _TOOL_MEMO_TTL = tool_memo_ttl
        _TOOL_MEMO_MAX_RESULT_CHARS = tool_memo_max_chars
        if params.get("tool_result_max_chars") is not None:
            try:
                _TOOL_RESULT_MAX_CHARS = int(params.get("tool_result_max_chars"))
            except (TypeError, ValueError):
                pass

        # 安装只读工具结果缓存（幂等；registry.dispatch 是 agent 循环的唯一工具执行入口）
        _install_tool_memoization()

        model = params.get("model", "")
        base_url = params.get("base_url", "")
        api_key = params.get("api_key", "")
        disabled_toolsets = params.get("disabled_toolsets", _DEFAULT_DISABLED_TOOLSETS)
        disabled_skills = params.get("disabled_skills", _DEFAULT_DISABLED_SKILLS)
        max_iterations = params.get("max_iterations", _DEFAULT_MAX_ITERATIONS)
        mcp_signature = params.get("mcp_signature", "") or ""
        self._chat_lock_timeout = int(params.get("chat_lock_timeout", _DEFAULT_CHAT_LOCK_TIMEOUT))

        # 模型「最大输出 Token」+ 思考开关/强度（模型管理页配置，由池层 init 解析后透传）。
        # 漏传时 AIAgent.max_tokens=None 会退回供应商默认输出上限（如 GLM/Qwen 128K），
        # 超长回答被截断；reasoning_config 已在池层解析为 None 或 {"enabled": bool, "effort": str}。
        max_tokens = params.get("max_tokens")
        if max_tokens is not None:
            try:
                max_tokens = int(max_tokens)
            except (TypeError, ValueError):
                max_tokens = None
        reasoning_config = params.get("reasoning_config")
        if not isinstance(reasoning_config, dict):
            reasoning_config = None
        provider = str(params.get("provider") or "").strip() or None
        provider_type = str(params.get("provider_type") or "").strip().upper()
        # 供应商专有 wire shape 兜底（不依赖修改 Hermes 源码）：
        # Qwen DashScope 关闭思考必须发 enable_thinking:false；同时清空 reasoning_config，
        # 避免 custom profile 再下发顶层 reasoning_effort=none（Qwen 可能不识别）。
        effective_reasoning_config = reasoning_config
        request_overrides = None
        if provider_type == "QWEN" and isinstance(reasoning_config, dict):
            _eff = str(reasoning_config.get("effort") or "").strip().lower()
            if reasoning_config.get("enabled") is False or _eff in ("none", "false", "disabled"):
                effective_reasoning_config = None
                request_overrides = {"extra_body": {"enable_thinking": False}}

        # api_key 纳入复用键：只改密钥（模型/base_url 不变）时也要重建 AIAgent，
        # 否则旧 bridge 会带着创建时的旧 api_key 复用（哈希不落明文，避免日志泄露密钥）。
        _key_sig = hashlib.sha256((api_key or "").encode("utf-8")).hexdigest()[:16]
        model_key = f"{model}@{base_url}@{_key_sig}"

        # 同一模型 + 同一 MCP 服务集签名 + 同一禁用技能名单 + 同一输出/思考配置 → 复用已缓存 agent（0ms）
        if (self.agent is not None
                and self.current_model_key == model_key
                and self._mcp_signature == mcp_signature
                and self._disabled_toolsets == disabled_toolsets
                and self._disabled_skills == disabled_skills
                and self._max_tokens == max_tokens
                and self._reasoning_config == reasoning_config
                and self._provider == provider
                and self._request_overrides == request_overrides):
            total, mcp = self._count_tools(getattr(self.agent, "tools", None), self._mcp_tool_count)
            _json_response({"id": req_id, "type": "result", "status": "ok",
                           "init_ms": 0, "cached": True,
                           "tool_count": total, "mcp_tool_count": mcp,
                           "hermes_tool_count": total - mcp,
                           "mcp_tools_by_server": self._mcp_tools_by_server})
            return

        t0 = time.monotonic()

        # 模型或 MCP 服务集变化 → 强制重新发现 MCP 工具（含对失败/变更的重试）
        self._mcp_discovered = False
        self._ensure_mcp()

        try:
            self.agent = AIAgent(
                model=model,
                base_url=base_url,
                api_key=api_key,
                provider=provider,
                disabled_toolsets=disabled_toolsets,
                max_iterations=max_iterations,
                max_tokens=max_tokens,
                reasoning_config=effective_reasoning_config,
                request_overrides=request_overrides,
                quiet_mode=True,
                # Tool callbacks for trace events
                tool_start_callback=self._on_tool_start,
                tool_complete_callback=self._on_tool_complete,
                thinking_callback=self._on_thinking,
                clarify_callback=self._on_clarify,
            )
            self.current_model_key = model_key
            self._mcp_signature = mcp_signature
            self._disabled_toolsets = disabled_toolsets
            self._disabled_skills = disabled_skills
            self._max_tokens = max_tokens
            self._reasoning_config = reasoning_config
            self._provider = provider
            self._request_overrides = request_overrides
            self._current_req_id = req_id  # for callbacks to reference

            t1 = time.monotonic()
            init_ms = int((t1 - t0) * 1000)
            tool_count, mcp_count = self._count_tools(getattr(self.agent, "tools", None), self._mcp_tool_count)
            hermes_count = tool_count - mcp_count
            print(f"[Bridge] AIAgent init: {init_ms}ms, {tool_count} tools (MCP={mcp_count}, Hermes={hermes_count}), model={model}, provider={provider or 'legacy'}, reasoning={reasoning_config}",
                  file=sys.stderr)

            _json_response({"id": req_id, "type": "result", "status": "ok",
                           "init_ms": init_ms, "tool_count": tool_count,
                           "mcp_tool_count": mcp_count,
                           "hermes_tool_count": hermes_count,
                           "mcp_tools_by_server": self._mcp_tools_by_server})
        except Exception as e:
            traceback.print_exc(file=sys.stderr)
            _json_response({"id": req_id, "type": "result", "status": "error",
                           "error": str(e)})

    def handle_chat(self, req_id: str, params: dict):
        """Execute a chat request on the current agent (thread-safe).

        Supports optional ``ephemeral_system_prompt`` parameter — injected into
        the agent's system prompt for this request only (not persisted). Used to
        pass skill instructions so the agent treats them as mandatory directives
        rather than soft suggestions in the user message.
        """
        if self.agent is None:
            _json_response({"id": req_id, "type": "result", "status": "error",
                           "error": "Agent not initialized. Send 'init' first."})
            return

        message = params.get("message", "")
        session_id = params.get("session_id", "")
        # uuid task_id（每轮全新），供 MCP 写工具决策回填 taskId，与 hermes.py 的
        # 根/步骤决策对齐。与 session_id 分开：session_id 用于多轮会话与 relay/指标，
        # task_id 用于单次运行的决策流程归属。
        task_id = params.get("task_id", "")
        # 终端用户 username（JWT sub），供 MCP 工具请求头 X-Ontomind-User 转发，
        # 使 MCP server 以真实用户身份做 IAM 授权，而非内部服务主体（越权）。
        username = params.get("username", "")
        # 短时会话 token（服务端签发、不可伪造），供 terminal/execute_code 直连平台 REST 时
        # 带 X-Ontomind-Session-Token 头，作为代码执行路径的身份权威来源（替代可伪造的 X-Ontomind-User）。
        session_token = params.get("session_token", "")
        conversation_history = params.get("conversation_history") or []
        ephemeral_system_prompt = params.get("ephemeral_system_prompt", "")

        # 工具事件截断上限（决策审计「中间结果」展示长度）：由池层每轮 chat 下发，
        # 覆盖进程级默认值，配置变更后下一轮即生效（无需重建 bridge）。
        global _TOOL_EVENT_MAX_CHARS, _TOOL_RESULT_MAX_CHARS
        if params.get("tool_trace_max_chars") is not None:
            try:
                _TOOL_EVENT_MAX_CHARS = int(params.get("tool_trace_max_chars"))
            except (TypeError, ValueError):
                pass
        if params.get("tool_result_max_chars") is not None:
            try:
                _TOOL_RESULT_MAX_CHARS = int(params.get("tool_result_max_chars"))
            except (TypeError, ValueError):
                pass

        if not message.strip():
            _json_response({"id": req_id, "type": "result", "status": "error",
                           "error": "Empty message"})
            return

        # Use lock to prevent concurrent chat calls on the same agent instance
        acquired = self._chat_lock.acquire(timeout=self._chat_lock_timeout)
        if not acquired:
            _json_response({"id": req_id, "type": "result", "status": "error",
                           "error": "Agent is busy (chat lock timeout)"})
            return

        try:
            # Set current request ID for callbacks
            self._current_req_id = req_id
            # 重置本轮 chat 的 LLM 轮次状态
            self._llm_round_index = 0
            self._llm_round_start_mono = None
            self._llm_round_first_empty = False
            _tool_result_metrics["calls"] = 0
            _tool_result_metrics["chars"] = 0
            _tool_result_metrics["max_chars"] = 0

            # Save and restore agent's ephemeral_system_prompt around this
            # request so different skills don't leak across chat turns
            old_ephemeral = getattr(self.agent, 'ephemeral_system_prompt', None)
            if ephemeral_system_prompt:
                self.agent.ephemeral_system_prompt = ephemeral_system_prompt
                print("[Bridge] Injected ephemeral_system_prompt ({} chars)".format(
                    len(ephemeral_system_prompt)), file=sys.stderr)

            # Build a stream callback that sends token events
            stream_enabled = params.get("stream", True)

            def _stream_callback(delta: str):
                if stream_enabled and delta:
                    _json_response({
                        "id": req_id,
                        "type": "token",
                        "content": delta,
                    })

            try:
                t0 = time.monotonic()
                # 传 conversation_history 让 AIAgent 恢复多轮上下文：
                # chat() 是单轮薄封装，不恢复历史；run_conversation() 才接受
                # conversation_history 参数（Hermes gateway 同款用法）。
                # 把 uuid task_id 写入 contextvar，让本轮 MCP 写工具决策携带与
                # 根/步骤决策相同的 taskId。run_conversation 仍以 session_id 作为
                # task_id（保持 relay/指标按真实会话标识），两者职责分离。
                if set_ontomind_task_id is not None:
                    set_ontomind_task_id(task_id)
                if set_ontomind_user is not None:
                    set_ontomind_user(username)
                if set_ontomind_session_token is not None:
                    set_ontomind_session_token(session_token)
                # 让 terminal/execute_code 代码执行环境也能读到当前用户，直连平台 REST 时
                # 按系统指令带 X-Ontomind-User 头（服务端对内部 HTTP 未转发用户 fail-closed）。
                os.environ["ONTOMIND_USER"] = username or ""
                # 短时会话 token：terminal 直连 REST 时带 X-Ontomind-Session-Token（不可伪造）。
                if session_token:
                    os.environ["ONTOMIND_SESSION_TOKEN"] = session_token
                else:
                    os.environ.pop("ONTOMIND_SESSION_TOKEN", None)
                # execute_code 沙箱 env 清洗（_scrub_child_env）会把「名字含 TOKEN / 不在白名单」的
                # 变量从子进程 env 剥离：ONTOMIND_SESSION_TOKEN 因含 "TOKEN" 被当秘密剥掉、
                # ONTOMIND_USER 因不在任何白名单被丢弃 → LLM 代码读空 → 回退 X-Ontomind-User → 403「未认证」。
                # 登记进 env_passthrough 白名单使其穿透 execute_code 沙箱清洗（terminal 沙箱本就不剥这两项）。
                try:
                    from tools.env_passthrough import register_env_passthrough
                    register_env_passthrough(["ONTOMIND_SESSION_TOKEN", "ONTOMIND_USER"])
                except Exception:
                    pass
                # 记录本轮开始前的累计 token 计数：AIAgent 在 bridge 生命周期内复用，
                # result 中的 session_* 是累计值，需相减得到本次 chat 的实际消耗（可观测性口径）。
                _metric_before = {}
                for _attr in ("session_input_tokens", "session_output_tokens",
                              "session_reasoning_tokens", "session_cache_read_tokens",
                              "session_cache_write_tokens", "session_prompt_tokens",
                              "session_completion_tokens", "session_total_tokens"):
                    try:
                        _metric_before[_attr] = int(getattr(self.agent, _attr, 0) or 0)
                    except Exception:
                        _metric_before[_attr] = 0
                try:
                    result = self.agent.run_conversation(
                        message,
                        conversation_history=conversation_history,
                        # 业务 session_id 作为 task_id 传入，让 Hermes 的 relay/指标
                        # 按真实会话标识，而非 bridge 进程级随机 session_id
                        task_id=session_id,
                        stream_callback=_stream_callback if stream_enabled else None,
                    )
                finally:
                    if set_ontomind_task_id is not None:
                        set_ontomind_task_id(None)
                    if set_ontomind_user is not None:
                        set_ontomind_user(None)
                    if set_ontomind_session_token is not None:
                        set_ontomind_session_token(None)
                    os.environ.pop("ONTOMIND_USER", None)
                    os.environ.pop("ONTOMIND_SESSION_TOKEN", None)
                response = result["final_response"] if isinstance(result, dict) else result
                t1 = time.monotonic()
                chat_ms = int((t1 - t0) * 1000)
                resp_len = len(response) if response else 0
                print("[Bridge] Chat completed: {}ms, response_len={}".format(chat_ms, resp_len),
                      file=sys.stderr)
                metrics = {}
                if isinstance(result, dict):
                    _delta_map = {
                        "input_tokens": "session_input_tokens",
                        "output_tokens": "session_output_tokens",
                        "reasoning_tokens": "session_reasoning_tokens",
                        "cache_read_tokens": "session_cache_read_tokens",
                        "cache_write_tokens": "session_cache_write_tokens",
                        "prompt_tokens": "session_prompt_tokens",
                        "completion_tokens": "session_completion_tokens",
                        "total_tokens": "session_total_tokens",
                    }
                    for k in ("api_calls", "input_tokens", "output_tokens", "reasoning_tokens",
                              "cache_read_tokens", "cache_write_tokens", "prompt_tokens",
                              "completion_tokens", "total_tokens", "last_prompt_tokens"):
                        v = result.get(k)
                        if v is None:
                            continue
                        if k in _delta_map:
                            try:
                                v = max(0, int(v) - int(_metric_before.get(_delta_map[k], 0) or 0))
                            except (TypeError, ValueError):
                                pass
                        metrics[k] = v
                metrics["tool_calls_completed"] = _tool_result_metrics.get("calls", 0)
                metrics["tool_result_chars"] = _tool_result_metrics.get("chars", 0)
                metrics["tool_result_max_chars_seen"] = _tool_result_metrics.get("max_chars", 0)
                metrics["reasoning_config"] = self._reasoning_config
                metrics["provider"] = self._provider
                print("[Bridge] Chat metrics: " + json.dumps(metrics, ensure_ascii=False),
                      file=sys.stderr)
                _json_response({"id": req_id, "type": "result", "status": "ok",
                               "response": response or "", "duration_ms": chat_ms,
                               "metrics": metrics})
            except Exception as e:
                traceback.print_exc(file=sys.stderr)
                _json_response({"id": req_id, "type": "result", "status": "error",
                               "error": str(e)})
            finally:
                # Restore agent's previous ephemeral_system_prompt
                if ephemeral_system_prompt:
                    self.agent.ephemeral_system_prompt = old_ephemeral
        finally:
            self._chat_lock.release()

    def handle_ping(self, req_id: str, params: dict):
        """Health check."""
        agent_alive = self.agent is not None
        _json_response({"id": req_id, "type": "result", "status": "ok",
                       "agent_alive": agent_alive, "model_key": self.current_model_key})

    def handle_shutdown(self, req_id: str, params: dict):
        """Graceful shutdown."""
        _json_response({"id": req_id, "type": "result", "status": "ok"})
        sys.exit(0)

    # ── AIAgent Callbacks ──────────────────────────────────────────

    @staticmethod
    def _split_tool_name(raw_name: str):
        """拆分 MCP 工具名，返回 (工具名, server 名)。

        MCP 工具名格式为 mcp__<server>__<tool>，server 名保留用于溯源到具体外部/内置 MCP 服务；
        Hermes 原生工具无 mcp__ 前缀，server 返回 None。
        """
        if raw_name and raw_name.startswith("mcp__"):
            parts = raw_name.split("__", 2)
            if len(parts) > 2:
                return parts[2], parts[1]
            return raw_name, None
        return raw_name, None

    def _on_tool_start(self, call_id: str = None, tool_name: str = None,
                        display_args: str = None):
        """Called when a tool execution starts (Hermes 0.18.2 signature)."""
        name, server = self._split_tool_name(tool_name or "unknown")
        print(f"[Bridge] TOOL_START: {name} server={server} call_id={call_id}", file=sys.stderr)
        _json_response({
            "id": self._current_req_id,
            "type": "tool_start",
            "name": name,
            "server": server,
            "message": str(display_args)[:_TOOL_EVENT_MAX_CHARS] if display_args else f"调用: {name}",
            "call_id": call_id,
        })

    def _on_tool_complete(self, call_id: str = None, tool_name: str = None,
                          display_args: str = None, function_result: str = None):
        """Called when a tool execution completes (Hermes 0.18.2 signature)."""
        name, server = self._split_tool_name(tool_name or "unknown")
        try:
            _tool_result_metrics["calls"] = int(_tool_result_metrics.get("calls", 0)) + 1
        except Exception:
            pass
        print(f"[Bridge] TOOL_END: {name} server={server} call_id={call_id}", file=sys.stderr)
        _json_response({
            "id": self._current_req_id,
            "type": "tool_end",
            "name": name,
            "server": server,
            "message": str(function_result)[:_TOOL_EVENT_MAX_CHARS] if function_result else f"完成: {name}",
            "display_args": str(display_args)[:_TOOL_EVENT_MAX_CHARS] if display_args else None,
            "call_id": call_id,
        })

    # LLM 拟人化 filler 动词，配合 emoji 表演行一同过滤
    _THINKING_FILLER_VERBS = [
        'deliberating', 'formulating', 'musing', 'ruminating',
        'cogitating', 'mulling', 'computing', 'contemplating', 'reflecting', 'reasoning',
        'thinking', 'pondering', 'wondering', 'considering', 'analyzing',
        'processing', 'evaluating', 'assessing', 'weighing', 'deciding',
        'calculating', 'deducing', 'inferring', 'speculating', 'surmising',
        'conjecturing', 'meditating', 'brooding', 'dwelling',
        'brainstorming', 'synthesizing', 'composing', 'generating', 'imagining',
    ]
    _THINKING_NOISE_RE = None  # compiled on first use

    @classmethod
    def _is_thinking_noise(cls, content: str) -> bool:
        """检测是否为 LLM 生成的 emoji 表演行（无实际信息价值）。"""
        if cls._THINKING_NOISE_RE is None:
            verbs = '|'.join(cls._THINKING_FILLER_VERBS)
            cls._THINKING_NOISE_RE = re.compile(rf'\b({verbs})\.{{3,}}$', re.IGNORECASE)
        # 含中文 → 真实思考内容
        if re.search(r'[一-鿿]', content):
            return False
        # 匹配 emoji艺术 + fillerVerb... 模式
        return bool(cls._THINKING_NOISE_RE.search(content))

    def _on_thinking(self, content: str):
        """Called during model reasoning/thinking.

        thinking_callback 语义（见 hermes agent-loop.md）：模型「开始/停止思考」指示器，
        每轮 LLM 调用前以 spinner 串（emoji + filler verb...）触发一次＝轮开始，
        调用结束后以空串触发一次＝轮结束。二者构成精确的 LLM 轮次边界，据此发
        llm_round_start/end 事件；其余非空内容（如 _emit_wait_notice 的等待状态说明）
        原样作为 thinking 事件透传。
        """
        if content == "":
            # 一轮内两次空串：第一次＝首 token（on_first_delta 触发），第二次＝本轮 LLM 调用真正结束。
            # 只在第二次发 llm_round_end，否则 duration_ms 只含首字延迟 TTFT（见 __init__ 注释）。
            if self._llm_round_start_mono is not None:
                if self._llm_round_first_empty:
                    duration_ms = int((time.monotonic() - self._llm_round_start_mono) * 1000)
                    self._llm_round_start_mono = None
                    self._llm_round_first_empty = False
                    _json_response({
                        "id": self._current_req_id,
                        "type": "llm_round_end",
                        "round": self._llm_round_index,
                        "duration_ms": duration_ms,
                    })
                else:
                    # 首 token：标记，等真正结束的空串
                    self._llm_round_first_empty = True
            return
        # spinner 串（emoji + filler verb...）＝ 轮开始
        if self._is_thinking_noise(content):
            self._llm_round_index += 1
            self._llm_round_start_mono = time.monotonic()
            self._llm_round_first_empty = False
            _json_response({
                "id": self._current_req_id,
                "type": "llm_round_start",
                "round": self._llm_round_index,
            })
            return
        # 其余（等待状态说明等）→ 保持原有 thinking 事件
        _json_response({
            "id": self._current_req_id,
            "type": "thinking",
            "content": content,
        })

    def _on_clarify(self, question: str, choices=None, multi_select: bool = False) -> str:
        """Called when the agent needs to clarify something with the user.

        桥进程是持久单例、stdin 被主循环独占，无法在回调里同步阻塞等待用户输入。
        因此采用「澄清即终止本轮」的策略：把澄清问题作为 clarify 事件推给调用方
        （前端可见），并返回指令让 agent 立即停止、把问题复述给用户，等用户下一轮
        消息作为答案（由路由层在下一轮注入后重跑）。绝不返回「自己猜一个选项继续」。
        """
        try:
            _json_response({
                "id": self._current_req_id,
                "type": "clarify",
                "question": question or "",
                "choices": list(choices) if choices else [],
                "multi_select": bool(multi_select),
            })
        except Exception:
            pass

        if choices:
            choice_list = " / ".join(str(c) for c in choices)
            return (
                f"[当前无用户可交互回答。请立即停止，不要再猜测、不要继续调用任何工具。"
                f"用一句话结束本轮，把问题「{question}」及其选项（{choice_list}）"
                f"原样复述给用户，请用户在下一条消息里回复选择。]"
            )
        return (
            f"[当前无用户可交互回答。请立即停止，不要再猜测、不要继续调用任何工具。"
            f"用一句话结束本轮，把问题「{question}」复述给用户，请用户在下一条消息里回复。]"
        )


def main():
    """Main loop: read JSON commands from stdin, dispatch to handler."""
    bridge = HermesBridge()

    handlers = {
        "init": bridge.handle_init,
        "chat": bridge.handle_chat,
        "ping": bridge.handle_ping,
        "shutdown": bridge.handle_shutdown,
    }

    print(f"[Bridge] Hermes Bridge started, pid={os.getpid()}", file=sys.stderr)

    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue

        try:
            req = json.loads(line)
        except json.JSONDecodeError as e:
            print(f"[Bridge] Invalid JSON: {e}", file=sys.stderr)
            continue

        req_id = req.get("id", "")
        cmd = req.get("cmd", "")
        params = {k: v for k, v in req.items() if k not in ("id", "cmd")}

        handler = handlers.get(cmd)
        if handler is None:
            _json_response({"id": req_id, "type": "result", "status": "error",
                           "error": f"Unknown command: {cmd}"})
            continue

        try:
            handler(req_id, params)
        except Exception as e:
            traceback.print_exc(file=sys.stderr)
            _json_response({"id": req_id, "type": "result", "status": "error",
                           "error": str(e)})

    print("[Bridge] stdin closed, shutting down", file=sys.stderr)


if __name__ == "__main__":
    main()
