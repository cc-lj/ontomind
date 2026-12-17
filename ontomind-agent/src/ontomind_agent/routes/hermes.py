"""
Hermes 智能体路由
通过本地 Hermes CLI 实现自然语言交互
v3: 支持技能（skills）参数
v4: 支持任务取消、思维链展示、流式输出
v5: 支持从平台模型管理选择模型
"""
import asyncio
import hashlib
import json
import os
import re
import shutil
import subprocess
import time
import uuid
import httpx
from contextlib import asynccontextmanager
from typing import Optional, List, AsyncGenerator

from fastapi import APIRouter, HTTPException, UploadFile, File, Form, Body, Depends, Request
from fastapi.responses import StreamingResponse, FileResponse
from pydantic import BaseModel

from src.ontomind_agent.utils.logger import logger
from src.ontomind_agent.utils.time_utils import now_cn, fromtimestamp_cn
from src.ontomind_agent.services.server_client import ServerApiClient
from src.ontomind_agent.services.hermes_pool import (
    get_hermes_pool, MAX_AGENT_ITERATIONS, DEFAULT_DISABLED_TOOLSETS,
    DEFAULT_AGENT_REASONING_EFFORT, DEFAULT_TOOL_RESULT_MAX_CHARS,
)
from src.ontomind_agent.services import minio_client
from src.ontomind_agent.config import get_settings
from src.ontomind_agent.security import require_auth, _extract_token, _looks_like_jwt, _get_server_client

# 特性开关：启用持久化 AIAgent 进程池（~2s 首次初始化，后续 0ms）
# 默认关闭，设置 HERMES_POOL=1 启用
_USE_HERMES_POOL = os.environ.get("HERMES_POOL", "1") == "1"

# 生成文件落盘规则：强制 Hermes 在"生成/导出文件"时真实写入磁盘，避免"口述已生成"的幻觉。
# 该指令在 Pool 路径（ephemeral_system_prompt）与子进程路径（-q 消息前缀）都会注入。
_FILE_GENERATION_INSTRUCTION = """

══════════════════════════════════════════════════════════
★★★ 系统指令：生成/导出文件必须真实写入磁盘 ★★★

0. 【只在被要求时才写文件】仅当用户明确要求「生成/导出/保存/下载」文件，或答案需要作为独立文件交付时才写；普通问答/分析直接在正文用 Markdown 呈现，禁止顺手生成文件。
1. 用终端或写文件工具把内容【真实写入】主目录 `$HOME`（即 /home/ontomind）或其子目录，【必须用绝对路径写入，禁止用依赖当前工作目录的相对路径（如只写 xxx.csv）】；写完在回答里【必须逐一点名文件名】——用「已生成文件：<文件名>」格式列出（如「已生成文件：导出结果.csv」，多个文件每行一个），前端只靠文件名识别下载入口，缺文件名＝页面没有下载；禁止在回复里出现容器内完整路径（/home/ontomind/...、/tmp/...）或 Linux 专属命令。
2. 只口述「已生成」而未落盘视为失败（前端只对磁盘真实文件提供下载）；文件名要有含义、扩展名与内容一致；写不了必须如实告知，不得假装成功。
3. 用户引用「之前/上面的某份文件」要求转换/修改时，先在 $HOME 用 search_files/read_file 找回；本地找不到就取用系统提示词「本会话此前已生成以下文件」清单里的内联内容，不要重新生成或反复澄清。
══════════════════════════════════════════════════════════
"""

# 回答末尾主动引导：每次生成结果后，参考 notebook chat 的 Proactive 范式，
# 在回答结尾用一句话引导用户继续提问（问数、分析本体、生成文件后都要带）。
# 该指令与 _FILE_GENERATION_INSTRUCTION 一样，在 Pool 路径与子进程路径都会注入。
_PROACTIVE_FOLLOWUP_INSTRUCTION = """

══════════════════════════════════════════════════════════
★★★ 系统指令：回答末尾主动引导用户继续提问（精简）★★★
涉及数据查询、本体分析、文件生成的回答，末尾保留一句紧扣本次结果的可继续追问方向（最多 1 个，20 字左右，如"如需按其他口径对比可继续问我"）。禁止堆叠多条追问或复述能力清单；身份介绍、纯闲聊回答完即止，不加结尾。
══════════════════════════════════════════════════════════
"""

# 回答风格/长度约束：减少终答生成耗时，同时保留必要口径与异常说明。
_RESPONSE_STYLE_INSTRUCTION = """

══════════════════════════════════════════════════════════
★★★ 系统指令：回答风格精简、结论先行 ★★★
1. 开头先用 1~2 句给出结论（或"当前不可得"及原因），再给必要明细表与简短口径说明（≤100 字）；异常/数据质量说明合并为 1~2 句（≤80 字）。
2. 问数/分析类回答正文尽量控制在 300~600 字（表格不计入）；不要整段复述本体/指标原文、不要重复同一口径、不要罗列未使用的字段；复杂分析或必须交代的口径、例外、数据缺口不受此限——**不得为压缩篇幅省略影响结论正确性的信息**；只有用户明确要求"详细展开/逐条对照"时才长篇输出。
3. 报告/文件交付类回答：只给 3~5 条关键结果摘要 + 已生成文件名 + 必要的 1~2 句说明，不重复正文全文。
4. 继续追问引导按后文「主动引导」规则保留一句即可。
══════════════════════════════════════════════════════════
"""

# 工具/查询工作流约束：schema-first、aggregate-first、禁止大 dump、无库快速收口。
_QUERY_STRATEGY_INSTRUCTION = """

══════════════════════════════════════════════════════════
★★★ 系统指令：工具使用与查询策略（提效必修）★★★
1. 【schema-first】了解本体结构优先用 search_concepts / get_ontology_schema / describe_class / get_property_info / ontology_overview；**非必要不要**用 sparql_query 扫"全部属性/全部规则/全部实例"（如 SELECT ?s ?p ?o 无具体谓词、或 SELECT ?p ?o WHERE { <类> ?p ?o }）——查询需要整表清单时请显式投影所需列并加合理 LIMIT。**禁止用 SPARQL 遍历 owl:Class / owl:DatatypeProperty / owl:ObjectProperty 的 label/comment 找类或字段**（应使用 search_concepts / get_ontology_schema / describe_class / get_property_info）。元数据按咨询范围取，不要一次性要全部：get_ontology_schema 默认只返回类列表+属性按类计数+规则，查某类传 `class=...`、按关键字找传 `keyword=...`，确需全部属性才传 `include_properties=true`；查看某类/指标字段优先用 describe_class(ontology_id, class, keyword=...)。
2. 【aggregate-first】判断数据量/数据形态先用 COUNT/MIN/MAX/DISTINCT/LIMIT 3 等聚合或小样本；除非用户明确要求全字段或确需逐行明细，不要 SELECT *；只 SELECT 需要的列；过滤前先确认列值域/非空，返回 0 行时换聚合探针或查列注释，不要连续盲猜同一列 2 次以上。判断某类/字段是否存在时只投影 label/本地名、不要同时拉取长 comment，更不要 LIMIT 几十条把整表注释搬进上下文。
3. 【无库快速收口】若环境显示「数据库: 未选择」且问题需要具体数值/统计：先用一次 get_statistics/ontology_overview 判断所选本体是否有可用实例数据；若本体实例为空或明显是示例数据，不要反复查实例，直接用一句话说明无法取数（口径措辞如实写“当前会话未选择数据库”，不要误写成“无权限”；可给已有口径要点），必要时调用 clarify 问用户是否勾选数据库。若本体实例有真实数据，仍可按本体查询回答；若仅问定义/口径/规则，直接按本体回答。确认某个类不存在时最多再做一次按表名/IRI 关键词的 schema 确认，确认不存在后立即给结论与可选方案，**禁止继续 dump 字段清单/属性注释**（会撑大上下文并拖慢终答）。
4. 【批量与落盘】相互独立的查询/文件操作放到同一轮并行或同一个脚本里批量执行；大 JSON/大表/大 XML 不要整段打印到输出，写入文件后只打印统计/断言/小样本摘要。
5. 【模板/报告生成】优先使用技能目录中的 `docx-template-toolkit` 脚本（inspect_docx.py 紧凑探测模板结构、verify_docx.py 交付前校验）及现成 reporting/docx 技能脚本；先一次性拿到模板映射（段落占位、表格坐标、样式、图表缓存摘要），再一次性批量取数、计算、填充、校验；避免逐表 dump 原始数据、打印完整 chart XML、或写大量硬编码字段后反复补丁。
6. 【轮次预算】目标 3~6 轮完成回答；连续 2 次工具结果未带来新信息时停止探索，基于已有信息给结论或向用户澄清；必要的完整性校验不受预算限制。禁止为可避免的验证反复调用同一工具。
══════════════════════════════════════════════════════════
"""

# agent 用 terminal/execute_code 直连平台 REST 接口取数时，必须带短时会话 token 身份头，
# 否则平台按匿名 fail-closed 拒绝（服务端 CurrentSubject 对内部 HTTP 未转发用户一律匿名）。
# 身份值从环境变量读取（每轮 chat 前由 bridge / 子进程 env 写入当前用户）。
_USER_FORWARD_INSTRUCTION = """

══════════════════════════════════════════════════════════
★★★ 系统指令：直连平台接口必须带会话 token 头 ★★★
用 terminal / execute_code 直接调平台 REST 接口（如 /api/v1/datasources/*/query-sql、/api/v1/ontologies/*/sparql 等）时，必须带 X-Ontomind-Session-Token 头，值取环境变量 ONTOMIND_SESSION_TOKEN，否则平台按匿名拒绝（403 无权限）：
  - 🔴 X-Ontomind-Session-Token 是直连 REST 的唯一可信身份头；ONTOMIND_SESSION_TOKEN 存在时必须带。
  - 🔴 禁止回退带 X-Ontomind-User 头——直连 REST 已不信任该头（可被伪造），带了也会 403「未认证」，白白多一轮。
  - ONTOMIND_SESSION_TOKEN 缺失/为空时，不要 curl 直连，改用平台 MCP 工具 datasource_query 查库（MCP 走独立鉴权，不受此限制）。
环境变量由平台下发，直接读环境变量即可；不要硬编码或臆造用户名/伪造 token。
══════════════════════════════════════════════════════════
"""

# 值守（Dots watch）容器日志获取规则：agent 容器未挂载 docker.sock，不能直接跑 docker CLI；
# 必须经平台网关（server 挂载了宿主 docker.sock）拉取日志，再落成文件供下载。
_DOCKER_LOGS_INSTRUCTION = """

══════════════════════════════════════════════════════════
★★★ 系统指令：容器日志获取规则（值守） ★★★
用户要查「某个容器/镜像某段时间的日志」时：
1. 先列容器：curl -s 'http://ontomind-server:17387/api/v1/monitor/containers' 返回 [{name, image, status}]，按容器名（name）或镜像（image）定位目标容器。
2. 再取日志：curl -s 'http://ontomind-server:17387/api/v1/monitor/container-logs?container=<容器名>&since=<起始>&until=<结束>&tail=<行数>'
   - 注意 URL 必须用单引号包住，避免 & 被 shell 截断。since/until 支持时长（如 2h、30m）或时间戳（如 2026-11-13T10:00:00）；tail 默认 500，可加大到 10000。
   - 🔴 用户要「最近/最新 N 条」时：只传 tail=N，【不要传 since/until】——docker 自动取最后 N 条，天然最新且无时区歧义。只有用户明确要「某个时间段」的日志时才传 since/until，且优先用相对时长（如 since=30m、since=2h）而非绝对时间戳。
   - 返回 JSON，其中 data.logs 为日志全文。
3. 🔴 必须把 data.logs 真实写入磁盘文件（用绝对路径 $HOME/<容器名>-<时间段>.log 或 .txt，禁止相对路径），只口述日志内容而不落盘视为失败（前端只对磁盘真实文件提供下载）。用 write_file 工具落盘（不要用 shell 重定向），并在回答里明确点名「已生成文件：<文件名>」（只写文件名，禁止出现完整容器路径 /home/ontomind/...、/tmp/...），确保文件被识别为可下载附件。
4. 严禁在本容器内直接运行 docker/docker logs 命令——本容器没有 docker socket，100% 失败。
══════════════════════════════════════════════════════════
"""

def _data_access_rule(direct_db_access_enabled: bool) -> str:
    """按「直接访问数据库」开关返回第三方数据源（Doris/MySQL/PostgreSQL）访问方式规则。

    - 开启（默认）：脚本里可经平台网关接口 /query-sql 查库，或经 MCP 工具；
      但任何情况下都禁止 create_engine/驱动硬编凭据直连（密码不回显、驱动不全、
      第三方库网络不通，直连必失败）；
    - 关闭：只能经 MCP 工具访问，禁止在脚本里查库。
    该规则与文件落盘/回答引导一样，在 Pool 路径与子进程路径都会注入。
    """
    if direct_db_access_enabled:
        rule = (
            "平台数据源（Doris/MySQL/PostgreSQL/StarRocks/OceanBase 等）查库统一走平台 IAM 网关，🔴 禁止用外部 MCP 工具（如 doris_query/execute_query）或脚本直连数据库绕过数据策略。\n"
            "1. 优先用平台 MCP 工具 datasource_query(datasource_id, sql)，datasource_id 直接用上文「数据库范围」里给出的 ID（已勾选时）；范围未给出时再 list_datasources 获取（受「数据库数据策略」表/列级权限约束）。\n"
            "2. 脚本里需要查库时，POST http://ontomind-server:17387/api/v1/datasources/<数据源ID>/query-sql，请求体 {\"sql\":\"SELECT ...\"}，返回 data.rows / data.columns。\n"
            "3. 🔴 写 SQL 前按方言写：PostgreSQL 用双引号、查行数走 pg_stat_user_tables；Doris/MySQL/StarRocks 及 OceanBase MySQL 模式用反引号、走 information_schema.tables 与 LIMIT/OFFSET；OceanBase Oracle 模式（数据库范围里标注 oceanbase-oracle）用双引号、ALL_TABLES/ALL_TAB_COLUMNS 数据字典、ROWNUM 分页。已勾选数据库的方言见上文「数据库范围」，无需再查；未勾选/兜底场景确需确认方言时用 GET /api/v1/datasources/<数据源ID> 查单个数据源，禁止 GET /api/v1/datasources 拉全量数据源清单（会把无关库塞进上下文）。不确定列名先 SELECT * FROM information_schema.tables LIMIT 1 看真实列。\n"
            "🔴 严禁 create_engine/sqlalchemy/pymysql.connect/psycopg2.connect/pd.read_sql_query 硬编码凭据直连——密码不提供、容器缺驱动，100% 失败。"
        )
    else:
        rule = (
            "平台数据源（Doris/MySQL/PostgreSQL/StarRocks/OceanBase 等）只能经平台 MCP 工具 datasource_query 访问；"
            "禁止用外部 MCP 工具（doris_query/execute_query）直连查库、禁止在脚本里查库。"
        )
    return (
        "\n\n══════════════════════════════════════════════════════════\n"
        "★★★ 系统指令：数据获取规则 ★★★\n"
        f"{rule}\n"
        "══════════════════════════════════════════════════════════\n"
    )


def _turn_instruction_suffix(scope: str, direct_db_access_enabled: bool = True) -> str:
    """按 scope 返回注入系统提示词的「文件落盘 + 数据获取 + 回答末尾引导」指令块。

    modeling（交互式本体建模）走前端注入的结构化 JSON 补丁协议，这里不再强制
    文件生成、也不追加追问引导，避免与「只输出 JSON 补丁」冲突（否则模型可能
    把本体 MD 写成文件、或在 JSON 之后追加引导语，导致补丁解析失败）。
    """
    if scope == "modeling":
        return ""
    # 值守（watch）额外注入容器日志获取规则：值守场景常要「查某容器某时间段日志」，
    # 但 agent 容器无 docker socket，须引导经平台网关拉取并落成文件下载。
    docker_logs = _DOCKER_LOGS_INSTRUCTION if scope == "watch" else ""
    return (_FILE_GENERATION_INSTRUCTION
            + docker_logs
            + _data_access_rule(direct_db_access_enabled)
            + _USER_FORWARD_INSTRUCTION
            + _RESPONSE_STYLE_INSTRUCTION
            + _QUERY_STRATEGY_INSTRUCTION
            + _PROACTIVE_FOLLOWUP_INSTRUCTION)


def _current_time_note() -> str:
    """注入当前北京时间，防止 LLM 幻觉日期（报告/文件里的"生成时间"）。

    与 notebook 侧 ontomind_unified_persona.py 的日期注入对齐。
    """
    now = now_cn()
    # 精确到日（而非秒）：同一用户当天多轮对话 system 前缀保持字节稳定，利于供应商自动前缀缓存命中；
    # 报告/文件里的“生成时间”用日期即可。
    return (
        f"[系统信息] 当前日期: {now.strftime('%Y-%m-%d')}（北京时间）。"
        "生成报告或文件中的日期（如“生成时间”）请统一使用该日期。"
    )


import signal


# 工具名 → 中文标签（用于把 trace 名字从原始 snake_case 变成可读摘要）
_TOOL_CN_LABELS = {
    # ontomind-server MCP（本体查询）
    "sparql_query": "SPARQL 查询",
    "get_ontology_schema": "本体结构",
    "get_class_hierarchy": "类层级",
    "get_property_info": "属性信息",
    "list_ontologies": "本体清单",
    "get_individuals": "实例查询",
    "get_individual_details": "实例详情",
    "get_statistics": "统计信息",
    "entity_full_profile": "实体画像",
    "knowledge_update": "知识写入",
    "delete_swrl_rule": "删除规则",
    "ontology_overview": "本体概览",
    "search_concepts": "概念搜索",
    "describe_class": "类/指标详情",
    # ontomind-mcp（数据目录）
    "catalog_list_namespaces": "命名空间",
    "catalog_list_tables": "数据表清单",
    "catalog_get_table_schema": "表结构",
    "catalog_get_ontology_context": "本体上下文",
    "catalog_get_table_relationships": "表关系",
    "catalog_search": "全文搜索",
    # 常见 Hermes 原生 / 其它工具
    "web_search": "网页搜索",
    "web_fetch": "网页抓取",
    "probe_schema": "结构探测",
    "list_tables": "数据表清单",
    "list_columns": "字段清单",
    "execute_sql": "SQL 查询",
    "query_data": "数据查询",
}


def _tool_cn_label(name: str) -> str:
    """把 MCP/工具名映射成简洁中文标签；未知工具退化为可读形式。"""
    if not name:
        return "工具"
    label = _TOOL_CN_LABELS.get(name)
    if label:
        return label
    cleaned = name
    for prefix in ("catalog_", "mcp__"):
        if cleaned.startswith(prefix):
            cleaned = cleaned[len(prefix):]
    return cleaned.replace("_", " ")


def _llm_round_display(round_no: int, tools=None) -> str:
    """LLM 再思考轮次的展示名：只标「LLM 推理」，不再夹带工具标签。

    工具节点已与 LLM 轮次平级展示，若名称里再带上工具标签（如「第 2 轮 · SPARQL 查询」），
    会和工具节点名（「SPARQL 查询」）混淆、难以辨认哪条是 LLM 调用；工具详情改由
    message（综合了哪些结果）和 output_data（本轮调用哪些工具）承载。
    """
    return f"第 {round_no} 轮 · LLM 推理"


def _new_session_id() -> str:
    """生成带日期前缀的会话 ID，便于在 agent-chat/{username}/{session_id} 目录下按日期查找生成的文件。"""
    return f"{now_cn().strftime('%Y-%m-%d')}-{uuid.uuid4().hex[:12]}"


def _terminate_process_group(process: subprocess.Popen):
    """终止整个进程组（含 Hermes CLI 及其子进程如 MCP HTTP client）

    Hermes CLI 通过 start_new_session=True 启动，自成进程组组长。
    process.terminate() 只发 SIGTERM 给父进程，子进程（MCP client 的
    HTTP keep-alive 连接）会成为孤儿继续向 server 发 ping。
    用 os.killpg 终止整个进程组可彻底清理。
    """
    try:
        pgid = os.getpgid(process.pid)
        os.killpg(pgid, signal.SIGTERM)
    except (ProcessLookupError, OSError):
        # 进程可能已退出
        pass
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        try:
            pgid = os.getpgid(process.pid)
            os.killpg(pgid, signal.SIGKILL)
        except (ProcessLookupError, OSError):
            pass
        try:
            process.wait(timeout=3)
        except subprocess.TimeoutExpired:
            logger.warning(f"进程 {process.pid} 无法终止")


def _find_hermes_path() -> Optional[str]:
    """查找 Hermes CLI 的完整路径，支持多个可能的安装位置"""
    path = shutil.which("hermes")
    if path:
        return path
    # 搜索常见安装路径（Docker 环境中 pip 可能安装到不同位置）
    common_paths = [
        "/usr/local/bin/hermes",
        "/home/ontomind/.local/bin/hermes",
        "/home/ontomind/.hermes/hermes-agent/venv/bin/hermes",
        "/root/.local/bin/hermes",
        os.path.expanduser("~/.local/bin/hermes"),
    ]
    for p in common_paths:
        if os.path.isfile(p) and os.access(p, os.X_OK):
            logger.info(f"Hermes CLI found at alternative path: {p}")
            return p
    # 尝试从已知 venv 路径自愈：创建 wrapper 脚本
    return _ensure_hermes_wrapper()


def _ensure_hermes_wrapper() -> Optional[str]:
    """如果 Hermes venv 存在但 wrapper 脚本缺失，自动创建 wrapper

    这处理 Docker 构建中 pip install 失败但 venv 已创建的情况。
    """
    hermes_home = os.environ.get("HERMES_HOME", os.path.expanduser("~/.hermes"))
    venv_candidates = [
        os.path.join(hermes_home, "hermes-agent", "venv"),
        os.path.expanduser("~/.hermes/hermes-agent/venv"),
        "/home/ontomind/.hermes/hermes-agent/venv",
    ]
    for venv_dir in venv_candidates:
        python_bin = os.path.join(venv_dir, "bin", "python")
        if not os.path.isfile(python_bin):
            continue
        # 验证 hermes_cli 可导入
        try:
            result = subprocess.run(
                [python_bin, "-c", "import hermes_cli.main"],
                capture_output=True, timeout=10,
            )
            if result.returncode != 0:
                continue
        except Exception:
            continue

        # 创建 wrapper 脚本到 ~/.local/bin/hermes
        local_bin = os.path.expanduser("~/.local/bin")
        os.makedirs(local_bin, exist_ok=True)
        wrapper_path = os.path.join(local_bin, "hermes")
        wrapper_content = (
            "#!/bin/bash\n"
            f"HERMES_VENV=\"{venv_dir}\"\n"
            f"export HERMES_HOME=\"{hermes_home}\"\n"
            "exec \"$HERMES_VENV/bin/python\" -m hermes_cli.main \"$@\"\n"
        )
        try:
            with open(wrapper_path, "w", encoding="utf-8") as f:
                f.write(wrapper_content)
            os.chmod(wrapper_path, 0o755)
            logger.info(f"Hermes CLI wrapper created at: {wrapper_path} (venv: {venv_dir})")
            return wrapper_path
        except OSError as e:
            logger.warning(f"无法创建 Hermes wrapper 脚本: {e}")
            return None

    return None


def _parse_model_key(model_key: str) -> tuple:
    """解析 providerId::modelId 格式，返回 (provider_id, model_id)"""
    if "::" in model_key:
        parts = model_key.split("::", 1)
        return parts[0].strip(), parts[1].strip()
    return None, model_key


# 本体实例「名字 → instanceId」映射缓存（60s TTL，避免每次对话重复拉取 pipeline 任务列表）
_ontology_instances_cache: Optional[dict] = None
_ontology_instances_cache_time: float = 0
_ONTOLOGY_INSTANCES_CACHE_TTL = 60

# 反向映射缓存：instanceId → 显示名（「租户 / 名称」或名称），与 name→id 共用同一次拉取
_ontology_id_name_cache: Optional[dict] = None


def _normalize_ontology_name(value: str) -> str:
    """规范化本体名字：去掉 `/` 两侧空格，使「租户/实例」与「租户 / 实例」等价。"""
    return re.sub(r"\s*/\s*", "/", value.strip())


def _looks_like_ontology_id(value: str) -> bool:
    """判断值是否已是本体 ID / graphUri（而非需要解析的人类可读名）。"""
    v = value.strip()
    # UUID（如 c6db0f9c-9489-4ff3-8bf2-54db053b9faa）
    if re.fullmatch(r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}", v):
        return True
    # IRI / graphUri（含 scheme，如 http://、urn:）
    if "://" in v or v.startswith("urn:") or v.startswith("http"):
        return True
    return False


async def _get_ontology_instance_name_map() -> dict:
    """获取「本体实例名 → instanceId」映射（60s TTL 缓存）。

    覆盖两种人类可读名：实例 name、以及「租户名 / 实例名」。
    key 统一规范化（去掉 `/` 两侧空格），与 _resolve_ontology_ids 的查询保持一致。
    拉取失败返回空映射（非致命，由调用方决定是否回退）。
    """
    global _ontology_instances_cache, _ontology_instances_cache_time, _ontology_id_name_cache
    now = time.time()
    if _ontology_instances_cache is not None and (now - _ontology_instances_cache_time) < _ONTOLOGY_INSTANCES_CACHE_TTL:
        return _ontology_instances_cache

    mapping: dict = {}
    id_to_name: dict = {}
    client = ServerApiClient(get_settings())
    try:
        for inst in await client.get_ontology_instances():
            iid = inst.get("id")
            name = inst.get("name")
            tenant_name = inst.get("tenantName")
            if name and iid:
                mapping.setdefault(_normalize_ontology_name(name), iid)
            if tenant_name and name and iid:
                # 「租户 / 实例」与「租户/实例」两种写法规范化后等价，统一登记
                mapping.setdefault(_normalize_ontology_name(f"{tenant_name} / {name}"), iid)
            # 反向映射：instanceId → 显示名（优先「租户 / 名称」，否则名称），供画像「常用本体」展示
            if name and iid:
                display = _normalize_ontology_name(f"{tenant_name} / {name}") if tenant_name else _normalize_ontology_name(name)
                id_to_name.setdefault(str(iid), display)
    except Exception as e:
        logger.warning(f"获取本体实例列表失败: {e}")
    finally:
        await client.close()

    _ontology_instances_cache = mapping
    _ontology_id_name_cache = id_to_name
    _ontology_instances_cache_time = now
    return mapping


async def _resolve_ontology_id_to_name(iid: str) -> Optional[str]:
    """instanceId → 显示名（「租户 / 名称」或名称）；未命中返回 None，由调用方回退原 ID。

    反查顺序：
    1. 已加载流水线任务缓存（status=loaded 且带 instanceName，与网页选择器同源）；
    2. 实例详情接口 —— 实例仍在、但流水线任务不在 loaded 列表（任务已删/后台推理中/换图重绑）；
    3. 本体详情接口 —— 对外 API 把「本体 ID」当 ontology_id 传入（后端 MCP 会按本体反查实例）。
    """
    if not iid:
        return None
    await _get_ontology_instance_name_map()  # 触发拉取（自带 60s TTL）
    name = (_ontology_id_name_cache or {}).get(str(iid))
    if name:
        return name

    client = ServerApiClient(get_settings())
    try:
        try:
            inst = await client.get_instance(str(iid))
            iname = (inst or {}).get("name")
            if iname:
                tenant_name = None
                if inst.get("tenantId"):
                    try:
                        tenant = await client.get_tenant(inst.get("tenantId"))
                        tenant_name = (tenant or {}).get("name")
                    except Exception:
                        tenant_name = None
                display = (
                    _normalize_ontology_name(f"{tenant_name} / {iname}")
                    if tenant_name else str(iname)
                )
                if _ontology_id_name_cache is not None:
                    _ontology_id_name_cache[str(iid)] = display
                return display
        except Exception as e:
            logger.debug(f"本体实例 ID 反查名称失败，尝试按本体 ID 解析: {iid}: {e}")
        try:
            onto = await client.get_ontology(str(iid))
            oname = (onto or {}).get("name")
            if oname:
                display = f"{oname}（本体）"
                if _ontology_id_name_cache is not None:
                    _ontology_id_name_cache[str(iid)] = display
                return display
        except Exception:
            pass
    finally:
        await client.close()
    return None


async def _build_selection_summary(
    ontology_ids: Optional[List[str]],
    datasource_names: Optional[List[str]],
    mcp_server_names: Optional[List[str]],
    datasource_ids: Optional[List[str]] = None,
    username: Optional[str] = None,
    session_token: Optional[str] = None,
) -> str:
    """构建「本体库 / 数据库 / 外部 MCP」选择摘要，供 trace「会话准备」步骤展示。

    目的：chat 出问题时（如查到了上一个会话的本体库）能一眼定位「本次到底勾选了哪些库」，
    不必再去翻输入框。本体 ID 解析成「租户 / 名称」人类可读名，解析失败回退原始 ID。

    数据库/外部 MCP 三态语义（与 _datasource_scope_rule 一致）：
    - None = 调用方未传字段，不收口（旧行为，全部可用）→ 「未限制」
    - []   = 显式空，本会话不查库/不挂载 → 「未选择」
    - 非空 = 列出名字

    数据库展示须与收口同源：收口有 ID 时按 ID 精确匹配（名字可重名/改名），
    因此展示也以 ID 为准反查名称；只在调用方没传 ID 时才回退名字。
    否则对外 API 只传 datasource_ids 时，会把「已按 ID 收口」误显示为「未限制 / 未选择」。
    """
    parts = []
    if ontology_ids:
        # 多个本体 ID 的反查相互独立：并发解析，避免在「会话准备」事件前串行叠加
        # （未命中缓存时每个 ID 可能要做 get_instance + get_tenant 两次 RTT）。
        resolved = await asyncio.gather(
            *[_resolve_ontology_id_to_name(oid) for oid in ontology_ids],
            return_exceptions=True,
        )
        names = [
            (r if isinstance(r, str) and r else str(oid))
            for r, oid in zip(resolved, ontology_ids)
        ]
        parts.append("本体库: " + "、".join(names))
    else:
        parts.append("本体库: 未选择")
    if datasource_names is None and datasource_ids is None:
        parts.append("数据库: 未限制")
    elif not datasource_names and not datasource_ids:
        parts.append("数据库: 未选择")
    elif datasource_ids:
        names = await _resolve_datasource_display_names(
            datasource_ids, datasource_names, username, session_token)
        parts.append("数据库: " + "、".join(names))
    else:
        parts.append("数据库: " + "、".join(str(n) for n in datasource_names))
    if mcp_server_names is None:
        parts.append("外部MCP: 未限制")
    elif mcp_server_names:
        parts.append("外部MCP: " + "、".join(str(n) for n in mcp_server_names))
    else:
        parts.append("外部MCP: 未选择")
    return "\n".join(parts)


async def _resolve_ontology_ids(names: Optional[List[str]]) -> Optional[List[str]]:
    """把对外传入的「本体实例名字」解析成本体实例 ID 列表

    与前端「本体智能体」页底部选择器保持一致，支持两种人类可读名字：
    1. 本体实例 name → 实例 instanceId（如「云创科技」）
    2. 「租户名 / 实例名」→ 实例 instanceId（页面展示名，如「某租户 / 云创科技」）

    已是本体 ID / graphUri（UUID、含 scheme 的 IRI）原样透传，由后端 MCP 兜底解析；
    无法解析、又不像 ID 的人类可读名直接跳过（返回 None 让调用方回退到前端选中的本体），
    避免把「教育租户/教育知识库」这类名字当 ID 透传给后端导致 500。
    """
    if not names:
        return None
    try:
        # 快路径：入参全是 UUID/IRI（前端选择器与对外 API 的常见形态）时，
        # 「实例名 → ID」映射不可能命中，直接原样透传，省掉一次
        # GET /instantiation/pipeline/tasks?size=10000 的大列表拉取与解析。
        _cleaned = [v for v in names if v]
        if _cleaned and all(_looks_like_ontology_id(v) for v in _cleaned):
            return _cleaned
        inst_name_to_id = await _get_ontology_instance_name_map()

        resolved: list = []
        for v in names:
            if not v:
                continue
            iid = inst_name_to_id.get(_normalize_ontology_name(v))
            if iid:
                resolved.append(iid)
            elif _looks_like_ontology_id(v):
                # 已是本体 ID / graphUri，原样透传（保留原始写法）
                resolved.append(v)
            else:
                # 人类可读名但解析失败：跳过，避免把无效名字当 ID 透传导致后端 500
                logger.warning(f"本体名字无法解析为实例 ID，已跳过: {v}")
        return resolved or None
    except Exception as e:
        logger.warning(f"解析本体实例名字失败: {e}")
        return names


def _build_model_config(provider: dict, model_id: str, model_key: str, model: Optional[dict] = None) -> dict:
    """从供应商字典构建 Hermes 模型配置（OpenAI 兼容格式）

    Args:
        provider: 供应商字典（含 type/apiUrl/apiKey/name）
        model_id: 模型 ID（如 deepseek-chat）
        model_key: 原始 model_key（保留，用于传递给 MCP 工具）
        model: 可选，模型字典（含 maxTokens/temperature/thinkingEnabled/reasoningEffort）
    """
    provider_type = provider.get("type", "CUSTOM")
    api_url = (provider.get("apiUrl") or "").rstrip("/")
    api_key = provider.get("apiKey") or ""
    auth_scheme = provider.get("authScheme", "BEARER")

    # 清理 API URL：去掉 /chat/completions 或 /responses 接口后缀，统一归一到 OpenAI 兼容 base URL
    for _suffix in ("/chat/completions", "/responses"):
        if api_url.endswith(_suffix):
            api_url = api_url[: -len(_suffix)]
            break

    # 思考开关/强度 + 温度/最大输出，来自模型管理页（camelCase 字段，与 Java ModelConfig 对齐）
    model = model or {}
    max_tokens = model.get("maxTokens")
    if max_tokens is not None:
        try:
            max_tokens = int(max_tokens)
        except (TypeError, ValueError):
            max_tokens = None
    temperature = model.get("temperature")
    if temperature is not None:
        try:
            temperature = float(temperature)
        except (TypeError, ValueError):
            temperature = None
    thinking_enabled = model.get("thinkingEnabled")
    reasoning_effort = str(model.get("reasoningEffort") or "").strip() or None

    logger.info(f"解析 Hermes 模型配置: provider={provider.get('name')}, model={model_id}, base={api_url}, auth={auth_scheme}")
    return {
        "model": model_id,
        "api_key": api_key,
        "api_base": api_url,
        "provider_type": provider_type,
        "provider": provider.get("name") or provider_type,
        "provider_id": provider.get("id"),
        "auth_scheme": auth_scheme,
        "model_key": model_key,  # 保留原始 model_key，用于传递给 MCP 工具
        "ignore_ssl_errors": bool(provider.get("ignoreSslErrors", False)),
        "max_tokens": max_tokens,
        "temperature": temperature,
        "thinking_enabled": thinking_enabled,
        "reasoning_effort": reasoning_effort,
    }


# 模型配置解析缓存（60s TTL，key=model_key，value=(timestamp, config)）；仅缓存成功结果
_model_config_cache: dict = {}
_MODEL_CONFIG_CACHE_TTL = 60


# 本体智能体 chat 多轮对话记忆参数缓存（60s TTL）；改配置后最多 60s 生效，读取失败回退硬编码默认值
_agent_memory_cache: dict = {}
_AGENT_MEMORY_CACHE_TTL = 60

# Hermes 单次对话/技能执行超时硬编码兜底（秒，60 分钟）；平台「系统配置参数」
# agent.chat.hermes-timeout-seconds / agent.dots.hermes-timeout-seconds 可覆盖（经 _resolve_agent_memory_config）。
_HERMES_TIMEOUT_DEFAULT = 3600

# 禁用默认技能名单的哨兵值：all=全部禁用，运行时由 _expand_disabled_skills 展开为当前扫描到的
# 全部默认技能名（与 Java 后端 DISABLED_SKILLS_ALL_SENTINEL 对齐）；none=全部启用，由后端解析为
# 空名单透传，agent 不直接处理 none 哨兵。
DISABLED_SKILLS_ALL_SENTINEL = "all"

# 返回给模型的单条工具结果字符上限默认值（可由系统配置 agent.chat/dots.tool-result-max-chars 覆盖）
_DEFAULT_TOOL_RESULT_MAX_CHARS = DEFAULT_TOOL_RESULT_MAX_CHARS
_DEFAULT_AGENT_REASONING_EFFORT = DEFAULT_AGENT_REASONING_EFFORT

_AGENT_MEMORY_DEFAULTS = {
    "hermes_timeout_seconds": _HERMES_TIMEOUT_DEFAULT,
    "max_concurrent_chats": 20,
    "max_idle_seconds": 600,
    "stale_giveup_cooldown_seconds": 60,
    "stale_giveup_attempts": 1,
    "max_iterations": MAX_AGENT_ITERATIONS,
    "max_turns": 5,
    "max_total_chars": 96000,
    "max_single_chars": 64000,
    "summary_enabled": True,
    "summary_max_chars": 2000,
    "facts_enabled": True,
    "profile_enabled": True,
    "episodic_enabled": True,
    "episodic_top_k": 5,
    "embedding_model": "",
    "redis_history_ttl_days": 7,
    "redis_summary_ttl_days": 7,
    "redis_facts_ttl_days": 30,
    "redis_profile_ttl_days": 90,
    "redis_episodic_ttl_days": 90,
    "disabled_toolsets": DEFAULT_DISABLED_TOOLSETS,
    # 哨兵 all=全部禁用（与系统配置 agent.hermes.disabled-skills / agent.dots.disabled-skills 默认值对齐）；
    # 配置拉取失败时兜底也走「全部禁用」，由 _resolve_agent_memory_config 末尾统一展开为技能名。
    "disabled_skills": [DISABLED_SKILLS_ALL_SENTINEL],
    "result_cache_enabled": True,
    "result_cache_ttl_seconds": 300,
    "result_cache_blocked_skills": "",
    "tool_memoization_enabled": True,
    "tool_memoization_ttl_seconds": 300,
    # 只读工具结果缓存单条大小上限（字符数）：超过则不缓存，避免 Doris 大明细查询
    # 把几 MB 字符串塞进进程内缓存撑爆内存。默认 50000。
    "tool_memoization_max_result_chars": 50000,
    # 工具事件/决策审计/trace 截断上限（字符）：决策审计「中间结果」与「查看流程」trace 详情
    # 能展示多长。运行时由 _resolve_agent_memory_config 从系统配置 agent.chat/dots.tool-trace-max-chars
    # 覆盖（60s 缓存生效）。默认 50000。
    "tool_trace_max_chars": 50000,
    # 返回给模型的单条工具结果字符上限（默认 12000）：超长结果完整落盘、模型只看到头部+文件指针，
    # 避免大表/大 SPARQL dump 每轮重发导致上下文膨胀与单轮变慢。可由系统配置覆盖。
    "tool_result_max_chars": _DEFAULT_TOOL_RESULT_MAX_CHARS,
    # Hermes 智能体对话默认思考强度（low/medium/high/max；空串=跟随模型/供应商默认）。
    # 供模型未显式配置 reasoningEffort 时兜底，避免落回供应商默认 high/xhigh/max 拖慢每轮 LLM。
    "default_reasoning_effort": _DEFAULT_AGENT_REASONING_EFFORT,
    # 外部数据源（Doris/MySQL 经 MCP 暴露）明细查询默认 LIMIT 行数；注入提示词约束 LLM，
    # 防止百万行明细搬进上下文导致超时/截断。默认 10000。
    "data_source_query_limit": 10000,
    # 是否允许在 chat 中脚本查库：默认 True（可经平台网关 /query-sql 或 MCP 工具查库），
    # 关闭后只能经 MCP 工具访问第三方数据库（禁止脚本查库）。
    # 无论开关，脚本一律禁止 create_engine/驱动硬编凭据直连（见 _data_access_rule）。
    "direct_db_access_enabled": True,
    # ontomind-kb MCP 工具级开关的禁用名单：默认空=全部启用（与后端 getDisabledKbTools 空默认一致）。
    # 供 _build_mcp_aware_message 判断 sparql_query 是否被关闭，决定是否注入本体查询逻辑规则。
    "kb_disabled_tools": [],
    # KB 是否启用：由后端从工具开关派生（禁用名单覆盖全集=关闭），非独立总开关。
    # 关闭时不挂载 ontomind-kb、不注入 KB 规则（trace 不展示 KB 技能、LLM 不生成 sparql）。
    "kb_enabled": True,
}

# Dots（主动值守 watch + 交互式建模 modeling）记忆参数默认值：与本体智能体完全一致，
# 但来源为 agent.dots.*，使 Dots 可独立调节（watch/modeling 共用一套）。
_AGENT_DOTS_MEMORY_DEFAULTS = dict(_AGENT_MEMORY_DEFAULTS)


def _scope_bucket(scope: str) -> str:
    """把 scope 归到记忆配置桶：watch/modeling 共用 Dots 桶，其余（空/本体智能体）用 chat 桶。"""
    return "dots" if (scope or "").strip() in ("watch", "modeling") else ""


# Redis 分层记忆 TTL（天）：按配置桶（""=本体智能体 / "dots"=Dots）分别缓存，
# 运行时由对应命名空间的系统配置 redis-*-ttl-days 覆盖，未解析前用默认。
_REDIS_TTL_DAYS = {
    "": {"history": 7, "summary": 7, "facts": 30, "profile": 90, "episodic": 90},
    "dots": {"history": 7, "summary": 7, "facts": 30, "profile": 90, "episodic": 90},
}


def _redis_ttl_seconds(kind: str, scope: str = "") -> int:
    """把「天」换算成 Redis 过期秒数；kind ∈ history/summary/facts/profile/episodic。

    scope 决定用哪个配置桶的 TTL（watch/modeling → Dots，其余 → 本体智能体）。
    """
    return int(_REDIS_TTL_DAYS[_scope_bucket(scope)].get(kind, 7)) * 86400


async def _expand_disabled_skills(names) -> list:
    """把禁用技能名单里的哨兵 all 展开为当前扫描到的全部默认技能名（all=全部禁用）。

    与系统配置的禁用名单语义一致：其余名单原样透传；all 必须在运行时展开，因为默认技能
    全集随 Hermes 安装的技能动态变化、后端不维护全集。扫描失败回退空名单（不禁用任何技能）。
    """
    names = [str(x).strip() for x in names] if isinstance(names, (list, tuple)) else []
    if names != [DISABLED_SKILLS_ALL_SENTINEL]:
        return names
    try:
        scanned = await asyncio.get_running_loop().run_in_executor(
            None, _scan_default_skills_for_config
        )
        return sorted(str(s.get("name", "")).strip()
                      for s in scanned if str(s.get("name", "")).strip())
    except Exception:
        logger.warning("展开 disabled_skills=all 时扫描默认技能失败，回退为不禁用任何技能")
        return []


async def _resolve_agent_memory_config(scope: str = "") -> dict:
    """从平台系统配置读取智能体运行参数（单次执行超时 / 最大并发 / 多轮记忆规模等）。

    scope ∈ {watch, modeling} 时读 Dots 独立配置（agent.dots.*），否则读本体智能体配置
    （agent.chat.*）。与 _resolve_model_config 相同：成功结果缓存 60s，读取失败回退到
    _AGENT_MEMORY_DEFAULTS 的硬编码默认值，不阻断对话。
    """
    global _DECISION_TEXT_LIMIT, _TRACE_DETAIL_MAX_CHARS, _STALE_GIVEUP_ATTEMPTS
    is_dots = _scope_bucket(scope) == "dots"
    cache_key = "cfg_dots" if is_dots else "cfg"
    now = time.time()
    cached = _agent_memory_cache.get(cache_key)
    if cached is not None and (now - cached[0]) < _AGENT_MEMORY_CACHE_TTL:
        return cached[1]

    cfg = dict(_AGENT_DOTS_MEMORY_DEFAULTS if is_dots else _AGENT_MEMORY_DEFAULTS)
    try:
        # 复用全局单例客户端（共享 httpx 连接池），避免每次缓存过期新建客户端后不关闭、
        # 每次重新 TCP/TLS 建连。
        client = _get_server_client()
        raw = (await client.get_agent_dots_config() if is_dots
               else await client.get_agent_chat_memory_config()) or {}
        aliases = {
            "hermes_timeout_seconds": "hermesTimeoutSeconds",
            "max_concurrent_chats": "maxConcurrentChats",
            "max_idle_seconds": "maxIdleSeconds",
            "stale_giveup_cooldown_seconds": "staleGiveupCooldownSeconds",
            "stale_giveup_attempts": "staleGiveupAttempts",
            "max_iterations": "maxIterations",
            "max_turns": "maxTurns",
            "max_total_chars": "maxTotalChars",
            "max_single_chars": "maxSingleChars",
            "summary_enabled": "summaryEnabled",
            "summary_max_chars": "summaryMaxChars",
            "facts_enabled": "factsEnabled",
            "profile_enabled": "profileEnabled",
            "episodic_enabled": "episodicEnabled",
            "episodic_top_k": "episodicTopK",
            "embedding_model": "embeddingModel",
            "redis_history_ttl_days": "redisHistoryTtlDays",
            "redis_summary_ttl_days": "redisSummaryTtlDays",
            "redis_facts_ttl_days": "redisFactsTtlDays",
            "redis_profile_ttl_days": "redisProfileTtlDays",
            "redis_episodic_ttl_days": "redisEpisodicTtlDays",
            "disabled_toolsets": "disabledToolsets",
            "disabled_skills": "disabledSkills",
            "result_cache_enabled": "resultCacheEnabled",
            "result_cache_ttl_seconds": "resultCacheTtlSeconds",
            "result_cache_blocked_skills": "resultCacheBlockedSkills",
            "tool_memoization_enabled": "toolMemoizationEnabled",
            "tool_memoization_ttl_seconds": "toolMemoizationTtlSeconds",
            "tool_memoization_max_result_chars": "toolMemoizationMaxResultChars",
            "tool_trace_max_chars": "toolTraceMaxChars",
            "tool_result_max_chars": "toolResultMaxChars",
            "default_reasoning_effort": "defaultReasoningEffort",
            "data_source_query_limit": "dataSourceQueryLimit",
            "direct_db_access_enabled": "directDbAccessEnabled",
            "kb_disabled_tools": "kbDisabledTools",
            "kb_enabled": "kbEnabled",
        }
        for local, remote in aliases.items():
            v = raw.get(remote)
            if v is None:
                continue
            try:
                if isinstance(v, bool):
                    cfg[local] = v
                elif local in ("embedding_model", "result_cache_blocked_skills", "default_reasoning_effort"):
                    cfg[local] = str(v).strip()
                elif local == "disabled_toolsets":
                    cfg[local] = sorted(str(x) for x in v) if isinstance(v, (list, tuple)) else DEFAULT_DISABLED_TOOLSETS
                elif local == "disabled_skills":
                    cfg[local] = await _expand_disabled_skills(v)
                elif local == "kb_disabled_tools":
                    cfg[local] = [str(x).strip() for x in v] if isinstance(v, (list, tuple)) else []
                else:
                    cfg[local] = int(v)
            except (TypeError, ValueError):
                pass
    except Exception as e:
        logger.warning(f"解析{'Dots' if is_dots else '本体智能体'}记忆配置失败，使用默认值: {e}")

    # 兜底默认 disabled_skills 为 all 哨兵：即使配置拉取失败或键缺失，也展开为「全部禁用」，
    # 避免回退成全部启用（all 哨兵只有展开成真实技能名后，写进 Hermes skills.disabled 才生效）。
    cfg["disabled_skills"] = await _expand_disabled_skills(cfg.get("disabled_skills"))

    if is_dots:
        # Dots 专用并发上限：独立于全局进程池，只约束 watch/modeling 合并后的并发
        _set_dots_concurrency_limit(int(cfg.get("max_concurrent_chats", 20)))
    else:
        # 把最大并发对话数同步到 Hermes 进程池（= bridge 上限），改配置后最多 60s 生效
        try:
            get_hermes_pool().set_max_bridges(int(cfg.get("max_concurrent_chats", 20)))
        except Exception as e:
            logger.warning(f"同步 Hermes 进程池并发上限失败，保持当前值: {e}")
        # 把 bridge 空闲回收秒数同步到进程池（agent.chat.max-idle-seconds），下一轮 cleanup 生效
        try:
            get_hermes_pool().set_max_idle(int(cfg.get("max_idle_seconds", 600)))
        except Exception as e:
            logger.warning(f"同步 Hermes 进程池空闲回收秒数失败，保持当前值: {e}")
        # 把熔断冷却重试秒数同步到进程池（agent.chat.stale-giveup-cooldown-seconds）
        try:
            get_hermes_pool().set_stale_giveup_cooldown(int(cfg.get("stale_giveup_cooldown_seconds", 60)))
        except Exception as e:
            logger.warning(f"同步 Hermes 熔断冷却重试秒数失败，保持当前值: {e}")
        # 把熔断前连续无响应次数同步到进程池 + 同步 CLI 全局（agent.chat.stale-giveup-attempts）
        try:
            _attempts = int(cfg.get("stale_giveup_attempts", 1))
            get_hermes_pool().set_stale_giveup_attempts(_attempts)
            _STALE_GIVEUP_ATTEMPTS = _attempts
        except Exception as e:
            logger.warning(f"同步 Hermes 熔断前无响应次数失败，保持当前值: {e}")

    # 把解析出的 Redis TTL（天）同步到对应配置桶的模块级缓存，供各 persist 函数读取
    bucket = _scope_bucket(scope)
    _REDIS_TTL_DAYS[bucket]["history"] = int(cfg.get("redis_history_ttl_days", 7))
    _REDIS_TTL_DAYS[bucket]["summary"] = int(cfg.get("redis_summary_ttl_days", 7))
    _REDIS_TTL_DAYS[bucket]["facts"] = int(cfg.get("redis_facts_ttl_days", 30))
    _REDIS_TTL_DAYS[bucket]["profile"] = int(cfg.get("redis_profile_ttl_days", 90))
    _REDIS_TTL_DAYS[bucket]["episodic"] = int(cfg.get("redis_episodic_ttl_days", 90))

    # 把「工具事件/决策审计/trace 截断上限」同步到模块级变量（_truncate_decision_text、
    # _make_trace_event、_parse_tool_call_line 等运行时读取）。这是本进程内共享的展示上限，
    # 决策审计/trace 都在 agent 进程内消费，无需下发给桥进程。
    _trace_max = int(cfg.get("tool_trace_max_chars", 50000))
    _DECISION_TEXT_LIMIT = _trace_max
    _TRACE_DETAIL_MAX_CHARS = _trace_max

    _agent_memory_cache[cache_key] = (now, cfg)
    return cfg


# ── Dots 专用并发限流（独立于共享 Hermes 进程池） ──────────────────────
# 用 Condition + 计数器而非 asyncio.Semaphore：Semaphore 无运行时改值 API，
# 这里需在 agent.dots.max-concurrent-chats 变化时（60s 轮询）原地更新上限。
# 分布式语义：此限流是「进程级」的，k8s 多副本下即为「每副本」上限，
# 总并发 = 副本数 × max-concurrent-chats，正是水平扩容期望的行为；无需 Redis 化。
_dots_active = 0
_dots_limit = 10
_dots_cond = asyncio.Condition()


def _set_dots_concurrency_limit(n: int):
    """更新 Dots 并发上限（钳制到 [1, 100]）。"""
    global _dots_limit
    try:
        _dots_limit = max(1, min(int(n), 100))
    except (TypeError, ValueError):
        pass


@asynccontextmanager
async def _dots_concurrency_guard(scope: str):
    """scope ∈ {watch, modeling} 时占用一个 Dots 并发槽，超出 agent.dots.max-concurrent-chats 排队等待。

    非 Dots scope（本体智能体 chat）为 nullcontext 直通，不受此限。
    """
    if _scope_bucket(scope) != "dots":
        yield
        return
    global _dots_active
    async with _dots_cond:
        while _dots_active >= _dots_limit:
            await _dots_cond.wait()
        _dots_active += 1
    try:
        yield
    finally:
        async with _dots_cond:
            _dots_active -= 1
            _dots_cond.notify_all()


async def _resolve_model_config(model_key: str) -> dict:
    """从平台模型管理解析模型配置

    Args:
        model_key:
          - 新格式（对外 API）：纯 modelId（如 "deepseek-chat"），
            从第一个「启用且含该模型」的供应商解析
          - 旧格式（前端内部）：providerId::modelId

    Returns:
        dict: 包含 model, api_key, api_base 的配置
    """
    if not model_key:
        return {}

    now = time.time()
    cached = _model_config_cache.get(model_key)
    if cached is not None and (now - cached[0]) < _MODEL_CONFIG_CACHE_TTL:
        return cached[1]

    # 复用全局单例客户端（共享 httpx 连接池），避免每次缓存过期重新建连且不释放
    client = _get_server_client()
    config: dict = {}

    # 旧格式 providerId::modelId（前端内部仍用）
    if "::" in model_key:
        provider_id, model_id = _parse_model_key(model_key)
        if not provider_id:
            logger.warning(f"无效的 model_key 格式: {model_key}")
            return {}
        try:
            provider = await client.get_model_provider(provider_id)
            model_dict = next(
                (m for m in (provider.get("models") or [])
                 if isinstance(m, dict) and m.get("modelId") == model_id),
                None,
            )
            config = _build_model_config(provider, model_id, model_key, model_dict)
        except Exception as e:
            logger.error(f"获取模型配置失败: {e}")
            return {}
    else:
        # 新格式：纯 modelId，从启用供应商列表解析
        model_id = model_key.strip()
        try:
            providers = await client.get_model_providers()
            for provider in providers:
                if provider.get("status") != "ACTIVE":
                    continue
                models = provider.get("models") or []
                for m in models:
                    if m.get("modelId") == model_id:
                        resolved_key = f"{provider.get('id')}::{model_id}"
                        config = _build_model_config(provider, model_id, resolved_key, m)
                        break
                if config:
                    break
            if not config:
                logger.warning(f"未找到启用且含模型 {model_id} 的供应商")
        except Exception as e:
            logger.error(f"获取模型配置失败: {e}")
            return {}

    # 仅缓存成功解析到的配置（失败/未找到不缓存，下次请求重试）
    if config:
        _model_config_cache[model_key] = (now, config)
    return config



def _resolve_mcp_api_key(settings) -> str:
    """获取 MCP API Key：环境变量 → 缓存文件

    启用 MCP 安全校验后，Hermes 调 /mcp 需要带 X-API-Key header。
    优先级：环境变量 MCP_API_KEY > 缓存文件 ~/.hermes/mcp_api_key

    内部 Docker 网络直连（无 X-Real-IP）时 McpApiKeyFilter 自动放行，
    无需配置 API Key。仅在经过 Nginx 等代理的生产环境需要手动设置。
    """
    # 1. 环境变量（运维可覆盖）
    env_key = os.environ.get("MCP_API_KEY", "").strip()
    if env_key:
        return env_key

    # 2. 缓存文件（由部署脚本预先写入或上次运行时缓存）
    cache_file = os.path.join(os.path.expanduser("~"), ".hermes", "mcp_api_key")
    if os.path.exists(cache_file):
        try:
            with open(cache_file, "r") as f:
                cached = f.read().strip()
            if cached:
                logger.info("MCP API Key 从缓存文件加载成功")
                return cached
        except Exception as e:
            logger.warning(f"读取 MCP API Key 缓存失败: {e}")

    # 无 key 时 McpApiKeyFilter 在 keyCount==0 或内部网络下自动放行
    logger.info("MCP API Key 未配置，依赖 McpApiKeyFilter 自动放行（内部网络 / 无 key 模式）")
    return ""


# 外部 MCP 服务缓存（60s TTL）
_external_mcp_cache: dict[str, list[dict]] = {}
_external_mcp_cache_time: dict[str, float] = {}
_EXTERNAL_MCP_CACHE_TTL = 60


async def _fetch_external_mcp_servers(username: Optional[str] = None, session_token: Optional[str] = None) -> list[dict]:
    """拉取启用中的外部 MCP 服务（60s TTL 按用户缓存，随会话 token 做服务级 IAM 过滤；失败返回空列表并告警）。

    身份优先 session_token（JWT 用户与对外 API Token 用户都由 _mint_session_token 铸币，
    是 CurrentSubject 唯一信任的转发头）；缺失才回退 username（X-Ontomind-User，兼容兜底，
    后端 REST 不认该头）。缓存键仍按 username（同一用户的 token 每次不同）。
    """
    key = username or ""
    now = time.time()
    cached = _external_mcp_cache.get(key)
    if cached is not None and (now - _external_mcp_cache_time.get(key, 0)) < _EXTERNAL_MCP_CACHE_TTL:
        return cached
    try:
        # 复用全局单例客户端（共享 httpx 连接池）；缓存过期时也无需新建/关闭客户端。
        client = _get_server_client()
        servers = await client.get_mcp_servers_enabled(username, session_token)
        result = servers if isinstance(servers, list) else []
        _external_mcp_cache[key] = result
        _external_mcp_cache_time[key] = now
        logger.info(f"拉取到 {len(result)} 个启用中的外部 MCP 服务（user={username or '(无)'}）")
        for s in result:
            if isinstance(s, dict):
                logger.info(f"外部 MCP 服务: name={s.get('name')}, type={s.get('type')}, url={s.get('url')}")
        return result
    except Exception as e:
        logger.warning(f"获取外部 MCP 服务失败（非致命，回退到仅内置 ontomind-kb）: {e}")
        _external_mcp_cache[key] = []
        _external_mcp_cache_time[key] = now
        return []


def _external_mcp_signature(external_servers: Optional[list[dict]]) -> str:
    """计算外部 MCP 服务集的稳定签名，用于检测服务增删/启停/配置变更。

    签名变化 → 桥进程重建 AIAgent 并重新发现 MCP 工具，使外部 MCP 服务
    （如 Doris-MCP）无需重启 agent 即可生效。签名不含明文，仅用于相等性比较。
    """
    if not external_servers:
        return ""
    try:
        items = sorted(
            (
                s.get("name", ""),
                s.get("type", ""),
                s.get("url", ""),
                s.get("headersJson", "") or s.get("headers_json", ""),
                s.get("parallelToolCalls"),
                s.get("schemaLoad", "eager"),
            )
            for s in external_servers if isinstance(s, dict)
        )
        return hashlib.sha256(
            json.dumps(items, ensure_ascii=False, default=str).encode("utf-8")
        ).hexdigest()
    except Exception:
        return ""


def _mcp_signature_with_kb(external_servers: Optional[list[dict]], kb_active: bool) -> str:
    """MCP 环境签名 = 外部 MCP 服务集 + 本体 KB 是否挂载。

    本体库未选择时不挂载 ontomind-kb MCP（即便工具级开关开），故 KB 挂载状态也须
    纳入桥进程复用签名：否则从「选了本体」切到「没选本体」时旧桥仍带着 KB 工具，
    LLM 会继续调 list_ontologies / sparql_query 查本体库。
    """
    return _external_mcp_signature(external_servers) + ("|kb:1" if kb_active else "|kb:0")


def _build_external_mcp_yaml(external_servers: Optional[list[dict]], server_base: str,
                             session_token: Optional[str] = None,
                             username: Optional[str] = None) -> str:
    """将外部 MCP 服务列表映射为 config.yaml 的 mcp_servers 平级子块（2 空格缩进）

    外部服务经平台 MCP 代理网关接入（url 指向 /api/v1/mcp/servers/{id}/mcp），
    由网关按当前主体做服务/工具级 IAM 鉴权后转发，堵住 Hermes 直连外部服务绕过工具级 DENY。
    认证头改用服务端签发的会话 token（terminal 无法伪造）；外部服务自身的 headersJson
    由网关在服务端取用，不再下发到 agent 容器。

    单个服务 id/name 非法 → 跳过该条并告警，不影响其余服务。返回空字符串表示无外部服务。
    """
    if not external_servers:
        return ""
    parts: list[str] = []
    for srv in external_servers:
        if not isinstance(srv, dict):
            continue
        name = (srv.get("name") or "").strip()
        if not name or not re.match(r'^[一-鿿a-zA-Z0-9_-]+$', name):
            logger.warning(f"跳过非法外部 MCP 服务名: {name!r}")
            continue
        if name == "ontomind-kb":
            logger.warning("跳过与内置服务重名的外部 MCP 服务: ontomind-kb")
            continue
        srv_id = (srv.get("id") or "").strip()
        srv_type = (srv.get("type") or "http").strip().lower()
        if srv_type not in ("http", "sse"):
            srv_type = "http"
        is_sse = (srv_type == "sse")

        if is_sse:
            # SSE 传输平台客户端不支持转发（McpClientServiceImpl 只支持 http），保持直连原 URL + 认证头。
            # 服务级 DENY 仍在 /enabled 列表拦截，但工具级 DENY 对此类服务仍是提示词侧软收口（已知遗留）。
            logger.warning(f"外部 MCP 服务 {name} 为 SSE 传输，平台代理网关不支持转发，保持直连（工具级 IAM 仅提示词侧收口）")
            mcp_url = (srv.get("url") or "").strip()
            if not mcp_url:
                logger.warning(f"跳过无 URL 的 SSE 外部 MCP 服务: {name}")
                continue
        else:
            if not srv_id:
                logger.warning(f"跳过无 id 的外部 MCP 服务（无法走代理网关）: {name}")
                continue
            mcp_url = f"{server_base.rstrip('/')}/api/v1/mcp/servers/{srv_id}/mcp"

        parts.append(f"  {json.dumps(name, ensure_ascii=False)}:")
        # hermes >= 0.20 用 transport: sse 选择 SSE 传输（不再识别 type: sse）；http 为默认
        parts.append("    transport: sse" if is_sse else "    transport: http")
        parts.append(f"    url: {json.dumps(mcp_url, ensure_ascii=False)}")

        headers: dict = {}
        if is_sse:
            raw_headers = srv.get("headersJson") or srv.get("headers_json") or ""
            if raw_headers:
                try:
                    parsed = json.loads(raw_headers)
                    if isinstance(parsed, dict):
                        headers = parsed
                except (json.JSONDecodeError, TypeError):
                    logger.warning(f"外部 MCP 服务 {name} 的 headersJson 解析失败，跳过其认证头")
        else:
            if session_token:
                headers["X-Ontomind-Session-Token"] = session_token
            elif username:
                headers["X-Ontomind-User"] = username
        if headers:
            parts.append("    headers:")
            for k, v in headers.items():
                parts.append(f"      {json.dumps(k, ensure_ascii=False)}: {json.dumps(v, ensure_ascii=False)}")
        parts.append("    timeout: 600")
        # 外部 MCP 服务（Doris-MCP 等）多为 2026-07-28 无状态协议。
        # Hermes auto 协商默认 initialize-first，遇到仅无状态的 server 会因
        # initialize 被拒（-32602 params._meta must be an object）且该错误码
        # 不被 _handshake_rejected_as_modern 识别，导致回退 discover 失败、工具丢失。
        # 强制 protocol=stateless 走 discover-first（legacy 服务仍会自动回退 initialize）。
        parts.append("    protocol: stateless")
        if srv.get("parallelToolCalls"):
            parts.append("    supports_parallel_tool_calls: true")
    return "\n".join(parts) + "\n"


# 关闭 Hermes 的延迟工具加载（Tool Search）：MCP 工具 schema 随系统提示词 eager 注入，
# 模型无需先调 tool_describe 加载 schema 再调用，省掉 1~2 轮 LLM 往返。
# 本体/数据源工具数量少（约 12~20 个），eager 加载的 token 开销可忽略且命中系统提示缓存。
_TOOL_SEARCH_OFF_YAML = """tools:
  tool_search:
    enabled: "off"
"""

# execute_code 沙箱 env 清洗按 env_passthrough 白名单放行；不登记则 ONTOMIND_SESSION_TOKEN
# （名字含 TOKEN）会被当秘密剥掉、ONTOMIND_USER 因不在任何白名单被丢弃，LLM 代码读空 →
# 回退 X-Ontomind-User → 403「未认证」。写入 terminal.env_passthrough 使两者穿透沙箱。
_TERMINAL_ENV_PASSTHROUGH_YAML = """terminal:
  env_passthrough:
    - ONTOMIND_SESSION_TOKEN
    - ONTOMIND_USER
"""


def _ensure_hermes_tool_search_off(config_path: str) -> None:
    """确保 Hermes 配置里关闭 Tool Search（幂等，已存在则跳过）。"""
    try:
        with open(config_path, 'r', encoding='utf-8') as f:
            content = f.read()
    except Exception:
        return
    if "tool_search:" in content:
        return
    try:
        with open(config_path, 'a', encoding='utf-8') as f:
            f.write("\n" + _TOOL_SEARCH_OFF_YAML)
        logger.info("已关闭 Hermes Tool Search（延迟工具加载）")
    except Exception as e:
        logger.warning(f"关闭 Hermes Tool Search 失败（非致命）: {e}")


def _ensure_hermes_terminal_env_passthrough(config_path: str) -> None:
    """确保 Hermes 配置把 ONTOMIND_SESSION_TOKEN / ONTOMIND_USER 加入 terminal.env_passthrough（幂等）。

    execute_code 沙箱 env 清洗按 env_passthrough 白名单放行，terminal 沙箱本就不剥这两项；
    不登记则子进程兜底路径（HERMES_POOL=0）的 execute_code 会剥掉会话 token，导致 403「未认证」。
    """
    try:
        with open(config_path, 'r', encoding='utf-8') as f:
            content = f.read()
    except Exception:
        return
    if "ONTOMIND_SESSION_TOKEN" in content:
        return
    try:
        with open(config_path, 'a', encoding='utf-8') as f:
            f.write("\n" + _TERMINAL_ENV_PASSTHROUGH_YAML)
        logger.info("已写入 Hermes terminal.env_passthrough（execute_code 沙箱放行会话 token）")
    except Exception as e:
        logger.warning(f"写入 terminal.env_passthrough 失败（非致命）: {e}")


def _write_hermes_config(model_config: Optional[dict] = None, external_servers: Optional[list[dict]] = None,
                         disabled_toolsets: Optional[list] = None,
                         max_iterations: Optional[int] = None,
                         disabled_skills: Optional[list] = None,
                         task_id: Optional[str] = None,
                         kb_enabled: bool = True,
                         username: Optional[str] = None,
                         session_token: Optional[str] = None,
                         hermes_dir: Optional[str] = None) -> str:
    """动态写入 Hermes 配置文件，支持自定义模型提供商和 MCP Server

    策略：保留 Hermes 原有配置文件，只更新 model 和 mcp_servers 部分。
    这样不会丢失 Hermes 安装时生成的其他有用配置项。

    Args:
        model_config: 模型配置（model, api_key, api_base, provider_type）
        hermes_dir: 可选，写入指定配置目录（默认 ~/.hermes）；per-bridge 隔离时传入独立目录

    Returns:
        str: Hermes 配置目录路径
    """
    home_dir = os.path.expanduser("~")
    hermes_dir = hermes_dir or os.path.join(home_dir, ".hermes")
    config_path = os.path.join(hermes_dir, "config.yaml")

    # 确保 .hermes 目录存在
    os.makedirs(hermes_dir, exist_ok=True)

    # 获取后端服务地址（用于 MCP Server）
    settings = get_settings()
    # 后端容器间基址：http://ontomind-server:17387/api/v1 -> http://ontomind-server:17387
    server_base = settings.server_api_url.rsplit('/api', 1)[0] if '/api' in settings.server_api_url else "http://localhost:17387"
    # 优先使用配置的 MCP URL，否则从 server_base 推断
    mcp_server_url = settings.ontomind_mcp_url or f"{server_base}/mcp"

    # 构建 mcp_servers 配置块（始终写入，确保 MCP 连接可用）
    # 注意：url 使用单引号包裹，防止 YAML 特殊字符（如 : # { }）破坏解析
    # 通过 X-Ontomind-Model 头将 chat 页面选择的模型传递给 MCP Server，
    # 使 KBQA 工具能使用同一模型（而非回退到环境变量）
    # 同时包含 X-API-Key（启用安全校验后必需）
    # 优先级: 环境变量 > 缓存文件 > 服务器自动创建
    mcp_api_key = _resolve_mcp_api_key(settings)
    mcp_headers = "      Content-Type: application/json"
    if model_config and model_config.get("model_key"):
        _model_key = model_config["model_key"]
        mcp_headers += f'\n      X-Ontomind-Model: "{_model_key}"'
    if mcp_api_key:
        mcp_headers += f'\n      X-API-Key: "{mcp_api_key}"'
    # 子进程模式（HERMES_POOL=0）下单次运行的 uuid task_id：随 config 头带给 MCP
    # 写工具，使其决策与 hermes.py 根/步骤决策共享同一任务流程。池模式不走这里
    # （config 在桥初始化时写一次，跨轮复用，无法携带每轮 uuid），故仅在显式传入时写入。
    if task_id:
        mcp_headers += f'\n      X-Ontomind-Task-Id: "{task_id}"'
    # 子进程模式（HERMES_POOL=0）下每调用写一次 config，可把终端用户 username 随头带给 MCP，
    # 使 IAM 细粒度授权对「用户经智能体调用工具」生效。池模式不走这里（跨轮复用，无法携带每轮身份）。
    if username:
        mcp_headers += f'\n      X-Ontomind-User: "{username}"'
    # 短时会话 token（服务端签发、不可伪造）优先于 X-Ontomind-User，堵住 terminal 读 config.yaml
    # 里的 MCP API key 后伪造 X-Ontomind-User 横向越权。
    if session_token:
        mcp_headers += f'\n      X-Ontomind-Session-Token: "{session_token}"'

    # 外部启用中的 MCP 服务 YAML 块（2 空格缩进，与 ontomind-kb 平级）
    external_yaml = _build_external_mcp_yaml(external_servers, server_base, session_token, username)

    # 内置 ontomind-kb 的查询工具均为只读，天然可安全并行；框架只会并发执行
    # 「只读/无冲突」的工具批次，写操作仍串行。因此全局打开 model.parallel_tool_calls，
    # 让 LLM 把相互独立的查询合并到同一轮并发调用，减少串行往返。外部服务仍按需显式开启。
    parallel_enabled = True

    # 禁用默认技能名单（skills.disabled，DENY 名单）：来自系统配置 agent.hermes.disabled-skills，
    # Hermes 技能发现按 SKILL.md frontmatter 的 name 匹配后过滤。默认空=全部启用。
    # 技能名用单引号包裹防止 YAML 特殊字符（- . 等）破坏解析。
    _disabled_skills = [str(s).strip() for s in (disabled_skills or []) if str(s).strip()]
    _skills_block = "skills:\n  disabled: [{0}]".format(
        ", ".join("'{0}'".format(s.replace("'", "")) for s in _disabled_skills))

    # 内置 ontomind-kb MCP 块：KB 关闭（工具开关全禁）时不写，Hermes 不连接 KB MCP。
    if kb_enabled:
        kb_mcp_yaml = f"""  ontomind-kb:
    transport: http
    url: '{mcp_server_url}'
    description: "OntoMind 本体知识库 - 提供语义查询和知识检索能力"
    timeout: 600
    supports_parallel_tool_calls: true
    headers:
{mcp_headers}
"""
    else:
        kb_mcp_yaml = ""

    # mcp_servers 块：KB 关闭且无外部数据源时不写，避免空 mcp_servers 导致 YAML 解析异常。
    mcp_servers_yaml = kb_mcp_yaml + external_yaml
    if mcp_servers_yaml.strip():
        mcp_servers_block = f"""# OntoMind 本体知识库 MCP Server
mcp_servers:
{mcp_servers_yaml}"""
    else:
        mcp_servers_block = ""

    mcp_block = f"""{mcp_servers_block}# 持久记忆（MEMORY.md 智能体笔记 + USER.md 用户画像），存储在 ~/.hermes/memories/，
# Docker 已挂载为持久卷。启用后 memory 工具才能创建 MemoryStore，否则每次调用空转失败。
memory:
  memory_enabled: true
  user_profile_enabled: true
  memory_char_limit: 2200
  user_char_limit: 1375
  nudge_interval: 10
disabled_toolsets: [{", ".join(disabled_toolsets or DEFAULT_DISABLED_TOOLSETS)}]
max_turns: {max_iterations if max_iterations is not None else MAX_AGENT_ITERATIONS}
{_skills_block}
tools:
  tool_search:
    enabled: "off"
terminal:
  env_passthrough:
    - ONTOMIND_SESSION_TOKEN
    - ONTOMIND_USER
"""

    # 构建 model 配置块
    if model_config and model_config.get("api_key"):
        # 使用自定义 provider 配置
        # api_key / base_url / model 值使用单引号包裹，防止 YAML 特殊字符（# : { } 等）破坏解析
        _model = model_config.get('model', 'gpt-4o-mini')
        _base_url = model_config.get('api_base', 'https://api.openai.com/v1')
        _api_key = model_config.get('api_key', '')
        _provider_type = model_config.get('provider_type', 'CUSTOM')
        _auth_scheme = str(model_config.get('auth_scheme', 'BEARER')).upper()

        # 映射到 Hermes provider：所有平台均为 OpenAI 兼容 API → 启用 function calling。
        # Hermes 0.20.2 起 bare "openai" 已不再是有效 provider（它是 openrouter 的别名），
        # 会导致 "Unknown provider 'openai'"；统一映射为 custom，由 base_url + api_key 承载端点。
        _hermes_provider = 'custom'

        # 私有化部署模型（RAW 认证）：Authorization 头放原始 key，不带 Bearer 前缀。
        # Hermes 会把 model.default_headers 合并进 OpenAI client 的 default_headers，
        # 覆盖 SDK 默认注入的 Authorization: Bearer {key}。
        _default_headers_block = ""
        if _auth_scheme == "RAW":
            _default_headers_block = f"  default_headers:\n    Authorization: '{_api_key}'\n"

        # 最大输出 token（模型管理页配置），写入 model.max_tokens（Hermes 读取该 key 作为输出上限）
        _max_tokens_line = ""
        if model_config.get("max_tokens"):
            _max_tokens_line = f"  max_tokens: {int(model_config['max_tokens'])}\n"

        model_block = f"""model:
  provider: {_hermes_provider}
  model: '{_model}'
  base_url: '{_base_url}'
  api_key: '{_api_key}'
{_default_headers_block}  tool_choice: auto
  parallel_tool_calls: {str(parallel_enabled).lower()}
{_max_tokens_line}"""

        # 忽略 https 证书校验（自签名/私有证书场景）：写 custom_providers 条目，
        # 由 Hermes 的 get_custom_provider_tls_settings 按 base_url 匹配后关闭 TLS 校验。
        if model_config.get("ignore_ssl_errors"):
            model_block += f"""custom_providers:
  - name: ontomind-platform
    base_url: '{_base_url}'
    api_key: '{_api_key}'
    ssl_verify: false
"""

        logger.info(f"写入 Hermes 自定义配置: model={_model}, provider={_provider_type}→{_hermes_provider}, base={_base_url}, auth={_auth_scheme}")
        logger.info(f"写入 Hermes 自定义配置: model={model_config.get('model')}, base={model_config.get('api_base')}, mcp={mcp_server_url}")
    else:
        # 没有 model_config 时，不覆盖 model 配置，只追加 mcp_servers
        # 读取现有配置，保留原有的 model 配置
        existing_content = ""
        if os.path.exists(config_path):
            try:
                with open(config_path, 'r', encoding='utf-8') as f:
                    existing_content = f.read()
            except Exception:
                pass

        # 迁移旧版本的 mcpServers (camelCase) → mcp_servers (snake_case)
        if "mcpServers:" in existing_content:
            logger.info("检测到旧版 mcpServers 配置，迁移为 mcp_servers")
            existing_content = existing_content.replace("mcpServers:", "mcp_servers:")
            with open(config_path, 'w', encoding='utf-8') as f:
                f.write(existing_content)

        # 检查现有配置中是否已有 mcp_servers
        if "mcp_servers:" in existing_content and "ontomind-kb:" in existing_content:
            # 已有 mcp_servers 且包含 ontomind-kb，检查 URL 是否正确
            if mcp_server_url in existing_content:
                logger.info(f"Hermes 配置已包含正确的 mcp_servers, mcp={mcp_server_url}")
                _ensure_hermes_tool_search_off(config_path)
                _ensure_hermes_terminal_env_passthrough(config_path)
                return hermes_dir
            else:
                # URL 不正确，需要更新
                logger.info(f"更新 Hermes 配置中的 mcp_servers URL 为 {mcp_server_url}")
                # 替换 url 行（兼容带引号和不带引号的旧格式）
                import re
                updated = re.sub(
                    r'(mcp_servers:.*?ontomind-kb:.*?url:\s*)[^\n]+',
                    f"\\g<1>'{mcp_server_url}'",
                    existing_content,
                    flags=re.DOTALL
                )
                if updated != existing_content:
                    with open(config_path, 'w', encoding='utf-8') as f:
                        f.write(updated)
                _ensure_hermes_tool_search_off(config_path)
                _ensure_hermes_terminal_env_passthrough(config_path)
                return hermes_dir
        elif existing_content:
            # 有配置但没有 mcp_servers，追加
            logger.info(f"向 Hermes 配置追加 mcp_servers, mcp={mcp_server_url}")
            # 移除原有文件末尾的 max_turns 配置（如果有），避免重复
            existing_content = re.sub(r'\n*max_turns:.*$', '', existing_content)
            config_content = existing_content.rstrip() + "\n" + mcp_block
            with open(config_path, 'w', encoding='utf-8') as f:
                f.write(config_content)
            return hermes_dir

        # 没有现有配置，创建新的（含空 model 占位）
        model_block = "model:\n"
        logger.info(f"创建 Hermes 默认配置, mcp={mcp_server_url}")

    # 思考开关/强度映射到 Hermes agent.reasoning_effort（Hermes 通过该 key 解析推理配置）：
    #   thinking 关闭 → "none"（parse_reasoning_effort 识别为禁用思考）；
    #   thinking 开启且显式设置强度 → 该强度值（low/medium/high/max）；
    #   thinking 开启未设置强度 → 不写，跟随模型/供应商默认（DeepSeek 默认开启且 effort=high）。
    _agent_block = ""
    if model_config:
        _thinking = model_config.get("thinking_enabled")
        _effort = str(model_config.get("reasoning_effort") or "").strip()
        if _thinking is False:
            _reasoning_val = "none"
        elif _effort:
            _reasoning_val = _effort
        else:
            _def_effort = str(model_config.get("default_reasoning_effort") or "").strip()
            _reasoning_val = None if _def_effort.lower() in ("", "auto", "default") else _def_effort
        if _reasoning_val:
            _agent_block = f"agent:\n  reasoning_effort: '{_reasoning_val}'\n"

    # 写入完整配置（内容未变则跳过写盘：每轮对话都会走这里，热 bridge 复用同一份配置）
    config_content = model_block + mcp_block + _agent_block
    try:
        with open(config_path, 'r', encoding='utf-8') as f:
            _existing_config = f.read()
    except OSError:
        _existing_config = None
    if _existing_config != config_content:
        with open(config_path, 'w', encoding='utf-8') as f:
            f.write(config_content)

    # 更新 SKILL.md 中的 MCP Server URL（Docker 环境中 localhost:8080 无法访问）
    try:
        _update_skill_mcp_url(hermes_dir, mcp_server_url)
    except Exception as e:
        logger.warning(f"更新 SKILL.md 中的 MCP URL 失败（非致命）: {e}")

    return hermes_dir


def _symlink_shared_dirs(bridge_dir: str) -> None:
    """把共享 skills/memories/.env 软链到独立 HERMES_HOME 目录，保持与全局行为一致。

    shutil.rmtree 删除时不跟随软链（删软链本身），故启动清空 bridges/ 不会误删共享目录。
    """
    home_dir = os.path.expanduser("~")
    _shared = os.path.join(home_dir, ".hermes")
    for _sub in ("skills", "memories", ".env"):
        _src = os.path.join(_shared, _sub)
        _dst = os.path.join(bridge_dir, _sub)
        if os.path.exists(_src) and not os.path.lexists(_dst):
            try:
                os.symlink(_src, _dst)
            except OSError as e:
                logger.warning(f"软链 {_sub} 到 bridge 配置目录失败（非致命）: {e}")


def _prepare_bridge_config(model_config: dict, external_servers: Optional[list[dict]], kb_active: bool,
                           disabled_skills: Optional[list] = None) -> str:
    """为持久化池 bridge 准备独立 Hermes 配置目录（config.yaml 按 session 隔离）。

    全局 ~/.hermes/config.yaml 是单文件，多 session 并发写会互相覆盖（bridge 异步创建时
    读到别的 session 的 MCP/模型配置）。这里按「模型 + 外部 MCP 集 + KB 挂载态」的签名
    生成独立目录，把 config.yaml 写进去，skills/memories/.env 软链到共享 ~/.hermes，
    由 pool 在 _create_bridge 时设为该 bridge 的 HERMES_HOME，从根上消除串扰。

    隔离边界说明：签名含「外部 MCP 服务集」（服务级，已按用户经 /enabled 的会话 token 过滤），
    故服务集不同的用户分到不同 bridge；但不含「工具级」权限——同服务集、工具级权限不同的用户
    共享一个 bridge，其工具发现（init 时匿名）会看到该服务集的全部工具 schema。这是有意的折中：
    实际数据访问由网关 tools/call 按每轮会话 token 做工具级 DENY/ALLOW 硬拦截，schema 可见但调用受限。

    返回目录路径（供 pool 作为 HERMES_HOME）。
    """
    home_dir = os.path.expanduser("~")
    mcp_sig = _mcp_signature_with_kb(external_servers, kb_active)
    # model_key 含 api_key：与 pool 的 _model_signature 同口径（改密钥 → 新目录），
    # 避免改密钥后新旧 bridge 复用同一目录、并发写 config 互相覆盖。
    model_key = "\u0001".join([
        str(model_config.get("model", "")),
        str(model_config.get("api_base", "")),
        str(model_config.get("api_key", "")),
    ])
    sig = hashlib.sha256("{0}|{1}".format(model_key, mcp_sig).encode("utf-8")).hexdigest()[:16]
    bridge_dir = os.path.join(home_dir, ".hermes", "bridges", sig)

    # 先建目录 + 软链 skills/memories/.env，再写 config：让 _write_hermes_config 内部的
    # _update_skill_mcp_url 经软链看到共享 skills/（幂等），避免对空目录打「Skills 目录不存在」噪音。
    os.makedirs(bridge_dir, exist_ok=True)
    _symlink_shared_dirs(bridge_dir)

    _write_hermes_config(model_config, external_servers,
                         disabled_skills=disabled_skills,
                         kb_enabled=kb_active,
                         hermes_dir=bridge_dir)
    return bridge_dir


def _prepare_subprocess_config(model_config: Optional[dict], external_servers: Optional[list[dict]],
                               kb_enabled: bool, disabled_toolsets: Optional[list],
                               max_iterations: Optional[int], disabled_skills: Optional[list],
                               task_id: Optional[str], username: Optional[str],
                               session_token: Optional[str]) -> str:
    """为子进程回退路径准备一次性独立 Hermes 配置目录（含 per-request 身份 header）。

    子进程路径没有 pool 的 contextvar 机制，username/task_id/session_token 须经 config.yaml
    的 MCP header 传递，故每次请求一个唯一目录（uuid），用完由调用方清理。启动时清空
    bridges/ 兜底回收未清理的残留。
    """
    home_dir = os.path.expanduser("~")
    bridge_dir = os.path.join(home_dir, ".hermes", "bridges", "sub_" + uuid.uuid4().hex[:16])
    os.makedirs(bridge_dir, exist_ok=True)
    try:
        _symlink_shared_dirs(bridge_dir)
        _write_hermes_config(model_config, external_servers,
                             disabled_toolsets=disabled_toolsets,
                             max_iterations=max_iterations,
                             disabled_skills=disabled_skills,
                             task_id=task_id,
                             kb_enabled=kb_enabled,
                             username=username,
                             session_token=session_token,
                             hermes_dir=bridge_dir)
    except Exception:
        # 写 config/软链失败时清理已建目录，避免半成品残留（启动清空 bridges/ 仅是兜底）
        _cleanup_subprocess_config(bridge_dir)
        raise
    return bridge_dir


def _cleanup_subprocess_config(bridge_dir: str) -> None:
    """删除子进程回退路径的一次性配置目录（幂等、忽略错误）。"""
    if bridge_dir and os.path.isdir(bridge_dir):
        try:
            shutil.rmtree(bridge_dir, ignore_errors=True)
        except Exception:
            pass


# MCP 注册缓存：记录已通过 CLI 注册的 MCP Server URL，避免重复注册
_mcp_registered_url: Optional[str] = None
_mcp_last_attempt_failed: bool = False  # 上次尝试是否失败，失败时允许重试
_mcp_register_lock = asyncio.Lock()  # 单飞：并发首次请求只触发一次 CLI 注册


def _ensure_mcp_api_key_in_config(mcp_server_url: str):
    """确保 Hermes config.yaml 中 MCP 配置包含 X-API-Key header（仅在配置了 API Key 时）。

    启用 MCP 安全校验后，Hermes 调 /mcp 需要带 X-API-Key header，否则 401。
    如果 MCP_API_KEY 为空，则移除 header（依赖后端无 key 自动放行逻辑）。
    """
    mcp_api_key = os.environ.get("MCP_API_KEY", "").strip()

    hermes_dir = os.environ.get("HERMES_HOME", os.path.expanduser("~/.hermes"))
    if not hermes_dir:
        return

    config_path = os.path.join(hermes_dir, "config.yaml")
    if not os.path.exists(config_path):
        return

    try:
        with open(config_path, 'r', encoding='utf-8') as f:
            content = f.read()

        if mcp_api_key:
            # 有 key：确保 config.yaml 中有正确的 X-API-Key
            if "X-API-Key:" in content and mcp_api_key in content:
                return  # 已配置正确的 key

            lines = content.split('\n')
            updated_lines = []
            in_ontomind_kb = False
            headers_inserted = False
            indent = "    "

            for i, line in enumerate(lines):
                updated_lines.append(line)

                if line.strip().startswith("ontomind-kb:"):
                    in_ontomind_kb = True
                    continue

                if in_ontomind_kb and line and not line[0].isspace():
                    in_ontomind_kb = False

                if in_ontomind_kb and "url:" in line and not headers_inserted:
                    updated_lines.append(f'{indent}headers:')
                    updated_lines.append(f'{indent}  Content-Type: application/json')
                    updated_lines.append(f'{indent}  X-API-Key: "{mcp_api_key}"')
                    headers_inserted = True

            if not headers_inserted:
                updated_lines.append('')
                updated_lines.append('mcp_servers:')
                updated_lines.append('  ontomind-kb:')
                updated_lines.append('    transport: http')
                updated_lines.append(f'    url: "{mcp_server_url}"')
                updated_lines.append(f'{indent}headers:')
                updated_lines.append(f'{indent}  Content-Type: application/json')
                updated_lines.append(f'{indent}  X-API-Key: "{mcp_api_key}"')
                updated_lines.append('    timeout: 600')

            new_content = '\n'.join(updated_lines)
            if new_content != content:
                with open(config_path, 'w', encoding='utf-8') as f:
                    f.write(new_content)
                logger.info(f"已更新 Hermes config.yaml 中的 MCP API Key header")
        else:
            # 无 key：移除 config.yaml 中的 X-API-Key 行（避免发空 header 导致后端误判）
            if "X-API-Key:" in content:
                lines = content.split('\n')
                filtered = [l for l in lines if not l.strip().startswith("X-API-Key:")]
                new_content = '\n'.join(filtered)
                if new_content != content:
                    with open(config_path, 'w', encoding='utf-8') as f:
                        f.write(new_content)
                    logger.info("MCP_API_KEY 为空，已移除 config.yaml 中的 X-API-Key header")
    except Exception as e:
        logger.warning(f"更新 config.yaml MCP API Key 失败（非致命）: {e}")


def _sync_mcp_user_header(username: Optional[str]) -> None:
    """确保 config.yaml 的 ontomind-kb MCP headers 中 X-Ontomind-User 与当前用户一致。

    子进程模式每次调用写一次 config、终端用户身份随 header 传递。此函数独立于
    _write_hermes_config 的写路径，兜底其 model_config=None 分支（early-return / append
    不重写 header）的场景：有 username 则更新/插入，无则移除，避免上一位用户身份残留到本次请求。
    幂等：重复调用结果一致。
    """
    hermes_dir = os.environ.get("HERMES_HOME", os.path.expanduser("~/.hermes"))
    config_path = os.path.join(hermes_dir, "config.yaml")
    if not os.path.exists(config_path):
        return
    try:
        with open(config_path, 'r', encoding='utf-8') as f:
            content = f.read()
    except Exception:
        return
    try:
        # 先移除旧 X-Ontomind-User 行（含换行，缩进无关）
        stripped = re.sub(r'[ \t]*X-Ontomind-User:[^\n]*\n?', '', content)
        if username:
            # 插到 Content-Type: application/json 行之后（headers 块内，缩进随该行）
            m = re.search(r'^([ \t]*)Content-Type: application/json[^\n]*$', stripped, flags=re.MULTILINE)
            if m:
                indent = m.group(1)
                insert_at = m.end()
                stripped = stripped[:insert_at] + f'\n{indent}X-Ontomind-User: "{username}"' + stripped[insert_at:]
        if stripped != content:
            with open(config_path, 'w', encoding='utf-8') as f:
                f.write(stripped)
            logger.info(f"已同步 Hermes config.yaml X-Ontomind-User header: {username or '(移除)'}")
    except Exception as e:
        logger.warning(f"同步 X-Ontomind-User header 失败（非致命）: {e}")


def _ensure_hermes_mcp_registered(mcp_server_url: str) -> bool:
    """确保 MCP Server 已通过 Hermes CLI 注册（兜底 config.yaml 解析失败的情况）

    注意：config.yaml 中的 MCP 配置 key 必须是 mcp_servers（snake_case），mcpServers（camelCase）不会被识别。
    此函数在服务启动时调用一次，也在每次请求时调用（缓存命中则几乎零开销）。
    注册成功后缓存 URL，后续调用直接跳过。
    如果之前注册失败，每次请求都会重试（避免因时序问题导致永久不可用）。

    Returns:
        bool: 是否注册成功
    """
    global _mcp_registered_url, _mcp_last_attempt_failed

    if _mcp_registered_url == mcp_server_url:
        return True  # 已注册过，跳过

    # 如果之前注册失败且 URL 未变，跳过重试（避免每次请求都超时等待）
    # MCP 工具同时在 config.yaml 中配置，CLI 注册仅为兜底
    if _mcp_last_attempt_failed:
        return False

    hermes_path = _find_hermes_path()
    if not hermes_path:
        logger.warning("未找到 Hermes CLI，跳过 MCP 注册")
        return False

    # 确保 config.yaml 中包含 X-API-Key header（启用安全校验后必需）
    _ensure_mcp_api_key_in_config(mcp_server_url)

    try:
        # 1. 快速检查 MCP Server 是否已注册（10s 超时，适配容器冷启动）
        result = subprocess.run(
            [hermes_path, "mcp", "list"],
            capture_output=True, text=True, timeout=10,
            env=_get_hermes_env(),
        )
        mcp_list_output = result.stdout + result.stderr

        if "ontomind-kb" in mcp_list_output and mcp_server_url in mcp_list_output:
            logger.info(f"MCP Server 已注册: {mcp_server_url}")
            _mcp_registered_url = mcp_server_url
            _mcp_last_attempt_failed = False
            return True

        logger.info(f"MCP Server 未注册，尝试 CLI 注册: {mcp_server_url}")

        # 2. 通过 stdin 管道注册
        #    优先尝试 --url/--type flag 方式（Hermes >= v0.13.0 支持）
        #    失败则回退到交互式管道方式（Hermes v0.12.x 兼容）
        add_result = subprocess.run(
            [hermes_path, "mcp", "add", "ontomind-kb",
             "--type", "http", "--url", mcp_server_url,
             "--description", "OntoMind 本体知识库 MCP Server"],
            capture_output=True, text=True, timeout=10,
            env=_get_hermes_env(),
        )
        if add_result.returncode == 0 and "ontomind-kb" in (add_result.stdout + add_result.stderr):
            logger.info(f"通过 hermes mcp add (flag模式) 成功注册 MCP Server: {mcp_server_url}")
            _mcp_registered_url = mcp_server_url
            _mcp_last_attempt_failed = False
            return True

        # 回退到交互式管道注册（兼容旧版 Hermes）
        logger.info(f"flag模式注册失败，尝试交互式管道注册...")
        add_result2 = subprocess.run(
            [hermes_path, "mcp", "add", "ontomind-kb"],
            input=f"http\n{mcp_server_url}\nOntoMind 本体知识库 MCP Server\n",
            capture_output=True, text=True, timeout=10,
            env=_get_hermes_env(),
        )
        if add_result2.returncode == 0 or "ontomind-kb" in (add_result2.stdout + add_result2.stderr):
            logger.info(f"通过 hermes mcp add (管道模式) 成功注册 MCP Server: {mcp_server_url}")
            _mcp_registered_url = mcp_server_url
            _mcp_last_attempt_failed = False
            return True

        logger.error(
            f"MCP CLI 注册失败（flag rc={add_result.returncode}, pipe rc={add_result2.returncode}）。"
            f"Hermes 版本可能过旧（当前需要 >= v0.12.0），请运行 hermes update 升级。"
            f"stdout={add_result2.stdout[:200]}, stderr={add_result2.stderr[:200]}"
        )
        _mcp_last_attempt_failed = True
        return False

    except subprocess.TimeoutExpired:
        logger.warning("hermes mcp list/add 超时，跳过 MCP 注册")
        _mcp_last_attempt_failed = True
        return False
    except Exception as e:
        logger.warning(f"MCP 注册异常（非致命）: {e}")
        _mcp_last_attempt_failed = True
        return False


async def _ensure_hermes_mcp_registered_async(mcp_server_url: str) -> bool:
    """异步单飞包装 _ensure_hermes_mcp_registered。

    同步版内部有 3 处 subprocess.run(timeout=10)，冷路径最坏会阻塞事件循环 30s，
    把其他会话的 SSE 一起卡住。这里用 asyncio.to_thread 丢到线程池 + asyncio.Lock
    单飞：并发首次请求只触发一次 CLI 注册，其余协程等待同一结果。缓存命中时直接
    走快路径判断（无 subprocess、无锁竞争）。
    """
    # 快路径：已注册或已失败，直接同步判断（原子全局，无需加锁）
    if _mcp_registered_url == mcp_server_url:
        return True
    if _mcp_last_attempt_failed:
        return False
    async with _mcp_register_lock:
        # 获取锁后二次判断（可能已被其他协程注册）
        if _mcp_registered_url == mcp_server_url:
            return True
        if _mcp_last_attempt_failed:
            return False
        return await asyncio.to_thread(_ensure_hermes_mcp_registered, mcp_server_url)


# SKILL.md URL 修正扫描的 (mtime_ns, size) 缓存：key=(hermes_dir, mcp_server_url)，
# value={skill_path: (mtime_ns, size)}。每轮对话都会调用本函数，缓存可跳过未变化文件的重复读取。
_skill_url_scan_cache: dict[tuple[str, str], dict[str, tuple[int, int]]] = {}


def _update_skill_mcp_url(hermes_dir: str, mcp_server_url: str):
    """更新 SKILL.md 中的 MCP Server URL（Docker 环境中 localhost:8080 无法访问）

    扫描 Hermes skills 目录下所有 SKILL.md，将其中引用的 MCP Server URL
    替换为当前配置的正确地址。同时强化"禁止 curl 探测"的提示。

    按 (mtime_ns, size) 缓存已扫描且 URL 相同的文件，只读新增/改动过的 SKILL.md，
    语义与全量扫描一致（新上传/修改的技能仍会被修正），但热路径不再全量读盘。
    """
    skills_dir = os.path.join(hermes_dir, "skills")
    if not os.path.isdir(skills_dir):
        logger.warning(f"Skills 目录不存在: {skills_dir}")
        return

    # 可能的旧 URL 模式（含已废弃的 8080 端口）
    old_url_patterns = [
        "http://localhost:17387/mcp",
        "http://127.0.0.1:17387/mcp",
        "http://0.0.0.0:17387/mcp",
        "http://localhost:8080/mcp",
        "http://127.0.0.1:8080/mcp",
        "http://0.0.0.0:8080/mcp",
    ]

    cache_key = (hermes_dir, mcp_server_url)
    prev_stat = _skill_url_scan_cache.get(cache_key, {})
    cur_stat: dict[str, tuple[int, int]] = {}

    for root, dirs, files in os.walk(skills_dir):
        for fname in files:
            if fname.upper() == "SKILL.MD":
                skill_path = os.path.join(root, fname)
                try:
                    st = os.stat(skill_path)
                    sig = (st.st_mtime_ns, st.st_size)
                    if prev_stat.get(skill_path) == sig:
                        # URL 未变且文件未改动，无需重复读取；保留签名供下轮继续跳过
                        cur_stat[skill_path] = sig
                        continue
                    with open(skill_path, 'r', encoding='utf-8') as f:
                        content = f.read()

                    updated = content
                    for old_url in old_url_patterns:
                        if old_url in updated and old_url != mcp_server_url:
                            updated = updated.replace(old_url, mcp_server_url)

                    if updated != content:
                        with open(skill_path, 'w', encoding='utf-8') as f:
                            f.write(updated)
                        # 写回后 mtime/size 会变，记为最新签名，避免下一轮重复读取
                        try:
                            st2 = os.stat(skill_path)
                            cur_stat[skill_path] = (st2.st_mtime_ns, st2.st_size)
                        except OSError:
                            pass
                        logger.info(f"已更新 {skill_path} 中的 MCP URL 为 {mcp_server_url}")
                    else:
                        # 读取成功但无需修改：记签名，避免下轮重复读盘
                        cur_stat[skill_path] = sig
                except Exception as e:
                    # 读取/写入失败不记签名，下一轮重试（避免一次瞬时错误让它永久跳过修正）
                    logger.warning(f"更新 SKILL.md 失败 {skill_path}: {e}")

    _skill_url_scan_cache[cache_key] = cur_stat


async def _mint_session_token(request: Request, datasource_ids: Optional[List[str]] = None) -> Optional[tuple[str, Optional[str]]]:
    """解析 terminal/execute_code 直连 REST 时携带的短时会话 token，返回 (token, scopeRef)。

    三种来源：
    1) 服务端调度器直接签发并随头下发（自主任务 Dots/值守，无终端用户）：X-Ontomind-Session-Token 头
       已绑定服务主体（role-org-admin），直接透传（scopeRef=None，无需撤销）；
    2) 网页登录用户：用上游 JWT 向后端 /agent/session-token 铸币（服务端用独占密钥签发，terminal 无法伪造）。
       datasource_ids 非 None 时签发范围化 token（v2），服务端登记白名单并返回 scopeRef，供会话结束时撤销；
    3) 本体智能体对外 API Token（ontoagent_）：内部直连后端 /agent/session-token/from-api-token，
       后端校验 token 后按其绑定 username 签发（token 本身即凭据，外部持有者无法直接调该端点）。
    完全无凭据（内部直连旁路）时返回 None，后续按匿名 fail-closed。
    """
    service_token = request.headers.get("X-Ontomind-Session-Token")
    if service_token and service_token.strip():
        return service_token.strip(), None
    token = _extract_token(request)
    if not token:
        return None
    try:
        if _looks_like_jwt(token):
            return await _get_server_client().mint_session_token(token, datasource_ids)
        # 对外 API Token（ontoagent_/ontonb_）：内部直连后端，按 token 绑定用户签发。
        # 这是「API Token 鉴权、无 JWT」路径拿到可信任身份的唯一方式（X-Ontomind-User 在 REST 侧不被信任）。
        return await _get_server_client().mint_session_token_from_api_token(token, datasource_ids)
    except Exception:
        return None


def _get_hermes_env(ontology_ids: Optional[List[str]] = None, model_config: Optional[dict] = None, username: Optional[str] = None, session_token: Optional[str] = None) -> dict:
    """获取 Hermes CLI 环境变量配置

    Args:
        ontology_ids: 可选的本体ID列表，用于知识库查询技能
        model_config: 可选的模型配置（api_key, api_base, model 等）
        username: 可选终端用户（JWT sub），注入 ONTOMIND_USER 供代码执行直连 REST 带身份头
    """
    env = os.environ.copy()
    # 设置 UTF-8 编码
    env["PYTHONIOENCODING"] = "utf-8"
    env["PYTHONUTF8"] = "1"
    # 剥离平台 JWT 签名密钥：terminal/execute_code 与 Hermes CLI 同容器共享进程树，若保留 JWT_SECRET，
    # LLM 生成的代码可自签任意用户 JWT 横向越权。Hermes CLI/terminal 不需要 JWT_SECRET（仅 FastAPI 鉴权层需要）。
    env.pop("JWT_SECRET", None)
    # 终端用户身份：供 terminal/execute_code 直连平台 REST 时带 X-Ontomind-User 头（子进程路径）
    if username:
        env["ONTOMIND_USER"] = username
    # 短时会话 token：terminal/execute_code 直连平台 REST 时带 X-Ontomind-Session-Token 头（服务端签发、
    # 不可伪造），作为身份权威来源，替代可被伪造的 X-Ontomind-User 头。
    if session_token:
        env["ONTOMIND_SESSION_TOKEN"] = session_token
    # 熔断阈值：与进程池桥路径同源，注入 HERMES_STREAM_STALE_GIVEUP（默认 1 = 约 180s 熔断）
    env["HERMES_STREAM_STALE_GIVEUP"] = str(_STALE_GIVEUP_ATTEMPTS)
    # 内网环境：禁止 pip/pypi 在线更新检查，避免 TCP 连接 pypi.org:443 超时
    env["PIP_NO_INDEX"] = "1"
    env["PIP_DISABLE_PIP_VERSION_CHECK"] = "1"
    env["PYTHONDONTWRITEBYTECODE"] = "1"
    # 禁用 prompt_toolkit 的高级功能（非交互式终端）
    env["PROMPT_TOOLKIT_NO_CPR"] = "1"
    env["TERM"] = "dumb"
    env["NO_COLOR"] = "1"
    # 禁用 Hermes checkpoint
    env["HERMES_CHECKPOINTS_ENABLED"] = "false"
    # 设置 OntoMind 相关环境变量（用于本体知识库查询技能）
    # 优先使用环境变量，否则从 server_api_url 推算容器间地址
    agent_url = os.environ.get("ONTOMIND_AGENT_URL", "")
    if not agent_url:
        # 从 server_api_url 推算: http://ontomind-server:8080/api/v1 -> http://ontomind-agent:8000
        server_url = os.environ.get("SERVER_API_URL", "http://ontomind-server:17387/api/v1")
        if "ontomind-server" in server_url:
            agent_url = "http://ontomind-agent:8000"
        else:
            agent_url = "http://localhost:8000"
    env["ONTOMIND_AGENT_URL"] = agent_url
    # 传递 MCP API Key 给 Hermes（启用安全校验后 MCP 调用需要认证）
    mcp_api_key = os.environ.get("MCP_API_KEY", "")
    if mcp_api_key:
        env["MCP_API_KEY"] = mcp_api_key
        env["HERMES_MCP_SERVER_ONTOMIND_API_KEY"] = mcp_api_key
    if ontology_ids:
        # 多个本体ID用逗号分隔
        env["ONTOMIND_ONTOLOGY_IDS"] = ",".join(ontology_ids)
        # 保持向后兼容：ONTOMIND_ONTOLOGY_ID 存储第一个ID
        env["ONTOMIND_ONTOLOGY_ID"] = ontology_ids[0]
    # 设置模型相关环境变量（Hermes 通过 OPENAI_API_KEY / OPENAI_API_BASE 读取）
    if model_config:
        api_key = model_config.get("api_key", "")
        api_base = model_config.get("api_base", "")
        if api_key:
            env["OPENAI_API_KEY"] = api_key
        if api_base:
            env["OPENAI_API_BASE"] = api_base
            env["OPENAI_BASE_URL"] = api_base
    return env


# MCP Server 健康状态缓存（带过期时间）
_mcp_available: Optional[bool] = None
_mcp_available_check_time: float = 0
_MCP_CACHE_TTL = 30  # 缓存30秒后重新检测


async def _check_mcp_health() -> bool:
    """检查 MCP Server 是否可用（带缓存，30秒过期）"""
    global _mcp_available, _mcp_available_check_time
    now = time.time()
    if _mcp_available is not None and (now - _mcp_available_check_time) < _MCP_CACHE_TTL:
        return _mcp_available

    try:
        import httpx
        settings = get_settings()
        # ontomind_mcp_url 格式: http://ontomind-server:8080/mcp
        # 健康检查端点: http://ontomind-server:8080/mcp/health
        mcp_health_url = settings.ontomind_mcp_url.rstrip("/") + "/health"
        async with httpx.AsyncClient(timeout=5) as client:
            resp = await client.get(mcp_health_url)
            _mcp_available = resp.status_code == 200
    except Exception as e:
        logger.warning(f"MCP 健康检查失败: {e}")
        _mcp_available = False

    _mcp_available_check_time = time.time()
    logger.info(f"MCP Server 健康检查结果: {'可用' if _mcp_available else '不可用'}")
    return _mcp_available


# 外部 MCP 服务 schema 探测缓存（key=(server_id, username)，value=(timestamp, text)）。
# probe 结果按当前主体工具级 IAM 过滤，不同用户看到的工具/schema 不同，故缓存须按用户隔离。
_external_schema_cache: dict = {}
_EXTERNAL_SCHEMA_TTL = 1800  # 30 分钟（外部数据源 schema 低频变）


def _compact_schema_text(content: str, max_len: int = 2000) -> str:
    """把域工具空对象 discover 返回的 schema 文本紧凑化 + 截断，避免过长污染提示词"""
    if not content:
        return ""
    try:
        data = json.loads(content)
        return json.dumps(data, ensure_ascii=False)[:max_len]
    except (json.JSONDecodeError, TypeError):
        return content[:max_len]


async def _build_external_mcp_schema_context(external_servers: Optional[list[dict]], username: Optional[str] = None, session_token: Optional[str] = None) -> str:
    """通用探测启用中的外部 MCP 服务（如 Doris-MCP），注入其工具/子工具/schema 上下文。

    不硬编码任何服务名或工具名：对每个启用服务调后端 /probe（内部做 tools/list +
    对「域工具」空对象 discover），把结果紧凑注入提示词。这样 LLM 查询外部数据源时
    知道有哪些工具、每个域工具下有哪些子工具/schema，减少「先空对象 discover 再调用」
    的往返。带 TTL 缓存。
    """
    if not external_servers:
        return ""
    config = get_settings()
    client = ServerApiClient(config)

    blocks: list = []
    for srv in external_servers:
        if not isinstance(srv, dict):
            continue
        sid = srv.get("id")
        name = srv.get("name")
        if not sid or not name:
            continue

        # 懒加载服务：不预注入子工具/schema，只保留域工具在工具列表里，
        # 由 LLM 按需空对象 discover（省上下文，多 1~2 轮往返）。
        if (srv.get("schemaLoad") or "eager") == "lazy":
            continue

        # probe 结果按用户做工具级 IAM 过滤，缓存键须含用户维度，避免跨用户复用他人可见的 schema
        cache_key = (sid, username or "")
        now = time.time()
        cached = _external_schema_cache.get(cache_key)
        if cached and (now - cached[0]) < _EXTERNAL_SCHEMA_TTL:
            if cached[1]:
                blocks.append(cached[1])
            continue

        try:
            probe = await client.probe_mcp_server(sid, username, session_token)
        except Exception as e:
            logger.warning(f"探测外部 MCP 服务 {name} 失败（非致命）: {e}")
            _external_schema_cache[cache_key] = (now, "")
            continue

        # 探测返回失败/异常结构时记录原因，避免「URL 不可达」静默吞掉
        if not isinstance(probe, dict):
            logger.warning(f"外部 MCP 服务 {name} 探测返回异常结构: {type(probe).__name__}")
        elif probe.get("ok") is False:
            logger.warning(f"外部 MCP 服务 {name} 探测失败: {probe.get('error', '未知错误')}")

        # 只对「渐进式暴露」服务注入：有域工具空对象 discover 的子工具/schema 结果。
        # flat 模式（tools/list 直接暴露全部子工具，如 Doris 设 MCP_TOOL_EXPOSURE_MODE=flat）
        # 下 Hermes 端已拿到完整 schema，注入「工具名列表」是冗余的（还会污染提示词），跳过。
        # 工具名列表（probe.tools）本就冗余——LLM 从 Hermes 工具列表已能看见，无需再注入。
        discovered = probe.get("discovered") if isinstance(probe, dict) else None
        if not isinstance(discovered, list) or not discovered:
            logger.info(f"外部 MCP 服务 {name} 无域工具 discover 结果（flat 模式或渐进式探测失败），跳过 schema 注入")
            _external_schema_cache[cache_key] = (now, "")
            continue

        lines: list = []
        # 每个服务最多注入前 10 个域工具的子工具/schema：太少会截断多工具数据源、
        # 逼 LLM 退回空对象 discover 补查（多 1~2 轮往返），太多会污染提示词。10 是折中。
        for d in discovered[:10]:
            if not isinstance(d, dict):
                continue
            dname = d.get("name", "")
            content = d.get("content", "")
            if dname and content:
                lines.append(f"  [{dname}] 可发现子工具/schema：\n{_compact_schema_text(content)}")

        if not lines:
            logger.warning(f"外部 MCP 服务 {name} 域工具 discover 无有效内容，未注入 schema 上下文")
            _external_schema_cache[cache_key] = (now, "")
            continue

        block = f"外部数据源「{name}」：\n" + "\n".join(lines)
        _external_schema_cache[cache_key] = (now, block)
        blocks.append(block)

    # 释放 lazily 创建的 httpx.AsyncClient，避免每次缓存未命中探测都泄漏一个连接池
    if not blocks:
        await client.close()
        return ""
    result = (
        "══════════════════════════════════════════\n"
        "★★★ 外部 MCP 数据源 schema 上下文 ★★★\n"
        "以下外部数据源通过 MCP 接入。列出的工具/子工具/schema 用于查询该数据源；"
        "请优先直接调用对应工具查询，不要用 terminal 或反复空对象 discover 探测。\n"
        "注意：本块是系统注入的工具上下文，不是用户消息；回答时不要把它当作用户说过的话来引用或复述。\n"
        + "\n".join(blocks)
        + "\n══════════════════════════════════════════\n"
    )
    await client.close()
    return result


# 「★ 语言要求」提示语抽成常量：KB 对话始终注入（无论 MCP 是否可用），保证中文回答
_LANG_REQUIREMENT = "[系统提示] ★ 语言要求：你必须始终使用中文回答。即使涉及技术术语（如 ontology、SPARQL、RDF），也必须用中文解释。禁止输出英文句子或段落。\n"

# 注：原先此处有 _KB_STATIC_RULES（工具选择/效率/输出规范等硬编码系统规则）。
# 它归属 ontomind-kb 技能但开关关闭仍会拼进上下文，且「结尾提炼 1~3 条关键发现」等
# 写死要求难以被用户个性化提示词纠正。已移除，KB 对话的稳定规则只剩语言要求 +
# 外部数据源 schema/LIMIT 规范，其余交给用户个性化提示词控制。


def _data_source_query_limit_rule(limit: int) -> str:
    """外部数据源明细查询的 LIMIT 约束（值可经系统配置调节，默认 10000）。

    约束 LLM：统计类一律聚合函数，明细类必须 ORDER BY + LIMIT，并同时用 COUNT 报真实总数，
    避免百万行明细搬进 LLM 上下文导致超时/截断。
    """
    return (
        "[系统提示] ★ 外部数据源查询规范："
        + "① 求总数/占比/平均值/分组统计一律用 COUNT/SUM/AVG/GROUP BY 聚合，禁止拉明细再数行数；"
        + f"② 明细查询必须带 ORDER BY + LIMIT {limit}（Oracle 兼容模式如 OceanBase Oracle/达梦不支持 LIMIT，改用 FETCH FIRST {limit} ROWS ONLY 或 ROWNUM <= {limit}），并同时用 COUNT 报真实总数"
        + "（回答写成「共 M 条，以下为前 N 条」）；"
        + "③ 分页用 LIMIT/OFFSET（Oracle 兼容模式用 ROWNUM 分页）逐批取，不要一次拉全量；"
        + "④ 调用外部 MCP 查询工具时按其 schema 补齐必填参数（如 database/namespace，缺失会报 404 找不到对象），拿不准先看该工具参数说明或已注入的上下文；"
        + "⑤ SQL 不要以括号 ( 开头（如 (SELECT ...) UNION ALL 会被只读校验误判为非只读返回 400），写 UNION 时直接 SELECT ... UNION ALL SELECT ...。\n"
    )


# 本体查询逻辑规则（跨轮稳定）：取代原 _build_ontology_domain_context 的 schema 预注入。
# 原实现把本体类 IRI/label 注入上下文并提示「iri 即表名/字段名的驼峰缩写」，LLM 有一定概率
# 不转换成真实表名，直接拿驼峰名调用 Doris MCP 导致查询失败。这里不再预注入任何静态 schema 或
# 领域词：一切信息（标准类名、表名、字段名）都由 LLM 用 sparql_query 现场从本体的 label/comment
# 提炼——表名在类 comment、字段名在数据属性 comment，杜绝把类 IRI 的驼峰缩写当表/字段名。
_ONTOLOGY_QUERY_LOGIC_RULES = (
    "[系统提示] ★★★ 本体查询逻辑 ★★★\n"
    + "1. 查询本体/设备相关问题时，先用 sparql_query 查本体实例库；凡是需要查明细数据（不管是勾选的数据库还是勾选的外部 MCP），都必须先在本体实例库里查到 schema 相关信息，再访问虚拟库，不要跳过本体库直接查库。\n"
    + "2. 先把手里的设备名/俗称作为关键词，用 sparql_query 子字符串匹配本体类的 label"
    + "（如 FILTER(CONTAINS(?label, \"关键词\"))）；匹配到的类 label 即标准名称，用户俗称与本体标准类名不一致时以匹配到的类为准。\n"
    + "3. 获取匹配类的详细信息（label + comment），查询时优先用子字符串匹配本体类的 label。\n"
    + "4. 判断查到信息是否满足原始问题；不足则继续 sparql_query 查与该类有关联关系的类（父子关系、对象属性）和数据属性，"
    + "从这些关系/数据属性的 COMMENT 理解类之间的依赖条件与类本身属性。若在绑定的本体中查不到相关信息，直接告诉用户没有相关信息，不要去别的本体中查。\n"
    + "5. 数据库表名记录在类的 comment 中，数据库字段名记录在数据属性的 comment 中，多表之间的语义关系/关联条件（join 关系、外键、实体引用）也记录在类 comment 或对象属性 comment 中——表名/字段名/表间关系一律从 comment 提炼，不要臆造。\n"
    + "6. 拿到 schema（表名/字段名/多表关联关系）后再访问虚拟库：勾选的数据库用 datasource_query（datasource_id 取已授权列表里的 ID），勾选的外部 MCP 用其对应工具，一次性完成数据汇总分析；不要再二次求证表名/字段名。\n"
)


# 平台数据源列表缓存（{username: [{id,name}]}，60s TTL）：避免多轮对话每轮都同步拉全量数据源清单抬高流启动延迟。
# 按用户隔离缓存：数据源可见性由租户级 READ 决定，不同用户（不同租户/角色）看到的数据源清单不同。
_datasources_cache: dict[str, list[dict]] = {}
_datasources_cache_time: dict[str, float] = {}
_DATASOURCES_CACHE_TTL = 60


async def _fetch_datasources(username: Optional[str] = None, session_token: Optional[str] = None, scope_key: str = "") -> list[dict]:
    """平台已注册且当前主体可读的数据源列表（[{id,name,db_type}]）；失败回退空列表，不阻断对话。

    身份优先 session_token（不可伪造），缺失回退 username；后端按租户级 READ fail-closed。
    scope_key：会话级数据源收口的稳定签名（勾选数据源 ID 排序拼接）。后端对范围化 token 只返回
    白名单内的数据源，故缓存键须含 scope_key，否则同一用户两个不同勾选会话会互相污染列表缓存。
    """
    key = f"{(username or '')}|{scope_key}"
    now = time.time()
    cached = _datasources_cache.get(key)
    if cached is not None and (now - _datasources_cache_time.get(key, 0)) < _DATASOURCES_CACHE_TTL:
        return cached
    result: list[dict] = []
    try:
        client = ServerApiClient(get_settings())
        dss = await client.get_datasources(username, session_token)
        result = []
        for ds in (dss or []):
            if not isinstance(ds, dict) or not ds.get("id"):
                continue
            # 从 configJson 里抠出 dbType（方言），供「数据库范围」收口规则直接注入，
            # 避免 LLM 为了确认方言去 GET /api/v1/datasources 把全量数据源清单拉进上下文。
            db_type = ""
            try:
                cfg = ds.get("configJson")
                if isinstance(cfg, str) and cfg:
                    cfg = json.loads(cfg)
                if isinstance(cfg, dict):
                    db_type = (cfg.get("dbType") or "").strip()
                    if db_type.lower() in ("oceanbase", "oceanbase-mysql", "oceanbase-oracle"):
                        ob_mode = str(cfg.get("oceanbaseMode") or cfg.get("compatMode")
                                      or cfg.get("oceanbaseCompatibilityMode") or "").strip().lower()
                        db_type = "oceanbase-oracle" if (db_type.lower() == "oceanbase-oracle" or ob_mode in (
                            "oracle", "oracle_mode", "oracle-mode", "oracle mode")) else "oceanbase"
            except Exception:
                db_type = ""
            result.append({
                "id": str(ds["id"]),
                "name": ds.get("name") or str(ds["id"]),
                "db_type": db_type,
            })
        await client.close()
    except Exception as e:
        logger.warning(f"获取数据源列表失败（非致命）: {e}")
        result = []
    _datasources_cache[key] = result
    _datasources_cache_time[key] = now
    return result


async def _resolve_datasource_display_names(
    datasource_ids: List[str],
    datasource_names: Optional[List[str]] = None,
    username: Optional[str] = None,
    session_token: Optional[str] = None,
) -> List[str]:
    """datasourceId → 名称（仅展示用）；反查不到回退调用方给的名字，再回退原始 ID。

    与 _datasource_scope_rule 同源：有 ID 时按 ID 收口，展示也必须以 ID 为准。
    对外 API 只传 datasource_ids（不传名字）时，名字只能由数据源列表反查。
    数据源列表反查复用 _fetch_datasources 的 60s 缓存（scope_key 与收口规则一致，
    通常已被 _build_mcp_aware_message 预热）；会话 token 是范围化 token 时只返回白名单内数据源。
    """
    id_list = [str(i) for i in datasource_ids]
    name_map: dict = {}
    try:
        dss = await _fetch_datasources(
            username, session_token,
            scope_key=",".join(sorted(id_list)),
        )
        for d in (dss or []):
            if isinstance(d, dict) and d.get("id") is not None:
                name_map[str(d["id"])] = d.get("name") or str(d["id"])
    except Exception as e:
        logger.debug(f"数据源 ID 反查名称失败（展示回退）: {e}")
    fallback = [str(n) for n in (datasource_names or [])]
    same_len = len(fallback) == len(id_list)
    return [
        name_map.get(did) or (fallback[idx] if same_len else did)
        for idx, did in enumerate(id_list)
    ]


def _datasource_scope_rule(datasource_names: Optional[List[str]], all_datasources: list[dict],
                           datasource_ids: Optional[List[str]] = None) -> str:
    """数据库范围收口规则（精准控制上下文）：
    - names 与 ids 都为 None（未传字段，如 Dots/日程/对外 API）→ 不收口，返回空（保持旧行为）。
    - 都为空列表 → 本会话未授权任何数据库，禁止查库。
    - 有 ids → 按 ID 精确匹配（名字可重名/改名，ID 稳定）；否则回退按 names 匹配。
    """
    if datasource_names is None and datasource_ids is None:
        return ""
    if not datasource_names and not datasource_ids:
        return (
            "[系统提示] ★ 数据库范围（本会话未授权）：\n"
            + "用户本会话未勾选任何数据库。不要调用 datasource_query / list_datasources 查询关系型数据库；\n"
            + "若用户需要查库，请提示其在输入框「虚拟库 → 数据库」里勾选后再问。\n"
        )
    if datasource_ids:
        wanted_ids = {str(i) for i in datasource_ids}
        selected = [d for d in all_datasources if str(d.get("id")) in wanted_ids]
    else:
        wanted = set(datasource_names)
        selected = [d for d in all_datasources if d.get("name") in wanted]
    lines = [
        f"- {d['id']}（{d['name']}）" + (f"，方言 {d['db_type']}" if d.get("db_type") else "")
        for d in selected
    ]
    if not lines:
        # 未命中（数据源改名/已删除/ID 失效）：退化为原样列出传入的名字或 ID，至少给出范围约束
        fallback = datasource_ids or datasource_names
        lines = [f"- {v}" for v in (fallback or [])]
    return (
        "[系统提示] ★ 数据库范围（本会话已授权）：\n"
        + "用户本会话勾选了以下数据库，查询关系型数据时只能使用这些数据源，datasource_query 的 datasource_id 只能取这些 ID"
        + "（方言已给出，写 SQL 直接按方言写，不要再 GET /api/v1/datasources 拉全量数据源清单，避免无关库塞进上下文）：\n"
        + "\n".join(lines)
        + "\n不要查询未列出的其它数据库。\n"
    )


def _filter_external_servers_by_names(external_servers: Optional[list[dict]], names: Optional[List[str]]) -> list[dict]:
    """按「外部 MCP 服务名称」过滤服务列表（与 _datasource_scope_rule 同三态语义）：
    - names is None（老调用方不传该字段）→ 原样返回全部（旧行为：挂载全部启用服务）；
    - names == []（显式清空）→ 返回空（不挂载任何外部 MCP）；
    - names 非空 → 只保留名称命中的服务。
    """
    if names is None:
        return list(external_servers or [])
    if not names:
        return []
    wanted = set(names)
    return [s for s in (external_servers or []) if isinstance(s, dict) and s.get("name") in wanted]


async def _build_mcp_aware_message(
    message: str,
    all_skills: List[str],
    ontology_ids: Optional[List[str]] = None,
    scope: str = "",
    username: Optional[str] = None,
    external_servers: Optional[list[dict]] = None,
    datasource_names: Optional[List[str]] = None,
    datasource_ids: Optional[List[str]] = None,
    session_token: Optional[str] = None,
) -> tuple[str, str]:
    """构建带 MCP Server 状态提示的消息，并返回要注入系统提示词的 KB 稳定规则。

    检查 MCP Server 健康状态并在消息前注入状态提示，避免 LLM 用 curl 探测；
    同时确保 MCP Server 已通过 Hermes CLI 注册。

    返回 (wrapped_message, kb_system_rules)：
    - wrapped_message：只含本轮动态上下文（MCP 状态 + 本体锁死提示）的最终用户消息；
    - kb_system_rules：跨轮稳定的规则（语言要求始终注入；外部数据源 schema + LIMIT 规范在启用
      外部数据源时注入；选中本体时注入本体查询逻辑规则，引导 LLM 从本体 comment 提炼表/字段名）。
      工具选择/效率/输出规范等硬编码规则已移除，交由用户个性化提示词控制。

    scope 决定外部数据源 LIMIT 取 chat（""）还是 dots（watch/modeling）配置桶。
    external_servers 由调用方传入（chat 已按 mcp_server_names 过滤）；为 None 时（A2A 等旧调用方）
    回退内部拉取全部启用服务，保持旧行为。
    datasource_names 为 None 时表示调用方未传（保持旧行为），空列表表示显式「不查库」。
    """
    # 旧调用方（A2A 等）不传 external_servers 时回退内部拉取，避免外部 MCP schema 注入回归
    if external_servers is None:
        external_servers = await _fetch_external_mcp_servers(username, session_token)
    # 外部 MCP 数据源 schema 上下文（独立于本体/KB 选择：只要启用了外部服务就注入，供 Doris 等数据源查询）
    # 与「数据库范围收口」使用的数据源清单相互独立，并发拉取，避免两个后端往返串行叠加。
    async def _empty_datasources():
        return []

    external_ctx, _datasources = await asyncio.gather(
        _build_external_mcp_schema_context(external_servers, username, session_token),
        _fetch_datasources(
            username, session_token,
            scope_key=",".join(sorted(datasource_ids)) if datasource_ids else "",
        ) if (datasource_names or datasource_ids) else _empty_datasources(),
    )
    # 数据库范围收口规则（按勾选的 datasource_names 注入；None 表示不收口）
    # 仅当勾选了数据库（非空）才拉数据源清单做名称→ID 解析，避免「未勾选」这一最常见场景每 60s 白拉一次
    datasource_rule = _datasource_scope_rule(
        datasource_names, _datasources, datasource_ids=datasource_ids,
    )

    # 外部数据源相关规则（schema 上下文 + LIMIT 规范）。两者都跨轮稳定，注入系统提示词
    # 以命中 LLM 系统提示缓存，不再每轮拼进用户消息重复烧 token。只要启用了外部数据源
    # （external_servers 非空）就注入 LIMIT 规范，不依赖本体 KB 是否加载、ontomind-kb MCP
    # 是否可用。schema 上下文（external_ctx）可能为空——flat 模式（如 Doris 设
    # MCP_TOOL_EXPOSURE_MODE=flat）、schemaLoad=lazy、或 probe 失败时都不注入 schema，
    # 但 LIMIT 约束仍必须注入，否则 LLM 会拉全量明细撞上外部 MCP 自身的 max_rows 上限。
    external_rules = ""
    if external_servers:
        try:
            _mem_cfg = await _resolve_agent_memory_config(scope)
            _limit = int(_mem_cfg.get("data_source_query_limit", 10000))
        except Exception:
            _limit = 10000
        external_rules = (external_ctx or "") + _data_source_query_limit_rule(_limit)
    external_rules += datasource_rule

    if "ontomind-kb" not in (all_skills or []) and not ontology_ids:
        # 未选本体且未挂 KB 技能：不注册 ontomind-kb MCP（kb_active=False 已在调用方
        # _write_hermes_config 生效，LLM 看不到 list_ontologies/sparql_query 等 KB 工具），
        # 只注入外部数据源 schema/LIMIT 规则。
        return message, external_rules

    settings = get_settings()
    mcp_url = settings.ontomind_mcp_url
    # 健康检查与 CLI 注册相互独立（各自有缓存/单飞），并发执行省一次往返。
    mcp_ok, _ = await asyncio.gather(
        _check_mcp_health(),
        _ensure_hermes_mcp_registered_async(mcp_url),
    )

    if not mcp_ok:
        result = (
            f"[系统提示] OntoMind MCP Server 当前不可用（健康检查失败），"
            + f"知识库相关工具可能无法正常调用。MCP Server 地址为 {mcp_url}。"
            + "如果 MCP 工具调用失败，请直接告知用户「知识库服务暂不可用，请稍后重试」，"
            + "绝对不要使用 curl、wget 或其他终端命令去探测 MCP Server（localhost 在 Docker 容器间不可达）。\n\n"
            + message
        )
        return result, _LANG_REQUIREMENT + external_rules
    else:
        ontology_scope_hint = ""
        if ontology_ids:
            ids_str = ", ".join(ontology_ids)
            first_id = ontology_ids[0]
            if len(ontology_ids) == 1:
                # 单本体：直接锁死唯一 ID
                ontology_scope_hint = (
                    f"用户当前选中了本体知识库 ID：{first_id}。\n"
                    f"★★★ 关键：调用任何需要 ontology_id 参数的 MCP 工具时，直接使用 \"{first_id}\" 作为 ontology_id，不要猜测、不要调 list_ontologies 去找。\n"
                    f"请只在该本体 ID 范围内进行查询，不要查询其他本体。"
                )
            else:
                # 多本体：不写死第一个，允许在已选范围内遍历
                ontology_scope_hint = (
                    f"用户当前选中了以下本体知识库 ID：{ids_str}。\n"
                    f"调用任何需要 ontology_id 参数的 MCP 工具时，优先使用 \"{first_id}\" 作为 ontology_id；"
                    f"若在该本体中查询无结果，再依次尝试其余已选本体。\n"
                    f"请只在上述已选本体 ID 范围内进行查询，不要查询未选中的其他本体。"
                )
        else:
            # 未指定本体：提示先列举可用本体或向用户确认，不要凭空猜测 ontology_id
            ontology_scope_hint = (
                "用户本次未指定具体本体。调用任何需要 ontology_id 参数的 MCP 工具前，"
                "先调用 list_ontologies 列出可用本体，或直接向用户确认要查询哪个本体；"
                "不要凭空猜测 ontology_id。"
            )

        result = (
            "[系统提示] OntoMind MCP Server 已就绪，本体知识库工具可正常使用。\n\n"
            + (ontology_scope_hint + "\n\n" if ontology_scope_hint else "")
            + message
        )
        system_rules = _LANG_REQUIREMENT + external_rules
        if ontology_ids:
            # 本体查询逻辑：不再预注入 schema/个体领域上下文/静态领域词，改为引导 LLM 用
            # sparql_query 现场从本体的 label/comment 提炼标准类名与真实表/字段名，避免把
            # 类 IRI/label 的驼峰缩写直接当表名/字段名调用 Doris MCP 导致查询失败。
            # 该规则强依赖 sparql_query——若它被工具级开关（mcp.kb.disabled-tools）关闭，
            # 跳过注入，避免引导 LLM 调用一个已不存在的工具（跟随开关动态生效）。
            try:
                _kb_cfg = await _resolve_agent_memory_config(scope)
                _kb_disabled = set(_kb_cfg.get("kb_disabled_tools") or [])
            except Exception:
                _kb_disabled = set()
            if "sparql_query" not in _kb_disabled:
                system_rules += "\n\n" + _ONTOLOGY_QUERY_LOGIC_RULES
        return result, system_rules


router = APIRouter(dependencies=[Depends(require_auth)])

# 会话存储（内存中，进程重启后清空）
_sessions: dict[str, list[dict]] = {}
# 会话最后活跃时间（Unix 秒），用于按空闲时长精确过期清理，避免误删进行中的会话
_session_last_active: dict[str, float] = {}
# 会话归属用户（sub）：session_id -> username，用于 get_session 越权校验（首次创建者即归属人）
_session_owner: dict[str, str] = {}
# 会话数据源作用域引用：session_id -> scopeRef，会话结束/删除时撤销，使范围化 token 立即失效
_session_scope_refs: dict[str, str] = {}
_SESSION_MAX_AGE_SECONDS = 3600  # 1小时过期

# 待回答的澄清状态：session_id -> {question, choices, multi_select, created_at}
# agent 上一轮调用了 clarify 工具后登记；下一轮用户消息即作为澄清答案注入并 pop。
_pending_clarify: dict[str, dict] = {}


def _build_history_for_llm(
    session_id: str,
    max_turns: int = 5,
    max_total_chars: int = 96000,
    max_single_chars: int = 64000,
    exclude_current_user: bool = True,
) -> list[dict]:
    """从 _sessions 构建传给 Hermes 的 conversation_history。

    Hermes 的 AIAgent.chat() 是单轮接口，不会自己回读上一轮历史；
    历史需由调用方显式通过 run_conversation(conversation_history=...) 传入
    （见 Hermes gateway/run.py 的权威用法）。这里复用 agent 主进程里的
    _sessions（天然跨 bridge 进程、跨并发），把最近若干轮拼成
    {"role", "content"} 结构的历史。

    预算制（避免「单条 128K 字符 × 4 轮」撑爆模型上下文窗口）：
    - 最多取最近 max_turns 轮（user+assistant 各算一轮，共 2*max_turns 条）
    - 单条 assistant 回答截断到 max_single_chars（防一条独占全部预算）
    - 所有消息 content 合计不超过 max_total_chars；从最新往回累计，超预算丢弃更老
      的消息，保证「最近一轮」总在历史里（用户引用的「如上报告」通常就是上一轮）
    - 排除最后一条 user 消息（当前轮已在 pool 调用前 append，不属于"历史"）

    字符≈token 换算：中文约 1.5 字符/token、英文约 4 字符/token，96000 字符 ≈
    24–64K token，加上系统提示词（技能+文件上下文+MCP）后仍低于 Hermes 压缩阈值
    （128K 模型约 96K token），从而历史不会被无谓压缩。
    """
    history = _sessions.get(session_id, [])
    if not history:
        return []

    # 当前轮 user 消息已在 pool 调用前 append，历史应排除它。
    # 例外：proactive 推送（req.proactive=True）不 append user，若仍按此排除会把
    # 上一轮中断留下的悬空 user 消息误删，故由调用方传 exclude_current_user=False 跳过。
    if exclude_current_user and history[-1].get("role") == "user":
        history = history[:-1]

    # 上一轮若被中断（模型网关异常等）会留下一条「无 assistant 回应的悬空 user 消息」：
    # 失败回合只 append 了 user 消息、未 append assistant 回复。用户此时说「继续」时，
    # 模型看不到该轮的中断标记，容易把「继续」理解成续做更早的、有完整问答的任务，
    # 而非最近一次被终止的任务。这里检测悬空消息并补一条标记，让「继续」准确指向它。
    dangling_note = None
    if history and history[-1].get("role") == "user":
        dangling_note = (
            "[系统提示] 上一条用户消息之后没有模型回应，说明该轮任务此前被中断、尚未完成。"
            "若用户当前输入是「继续」或类似表达，请接着完成这条被中断的任务，不要退回更早的任务。"
        )

    trimmed = []
    total_chars = 0
    # 从最新往回遍历，保证最新轮次优先保留；超预算时丢弃的是最老的部分
    for msg in reversed(history[-max_turns * 2:]):
        role = msg.get("role")
        if role not in ("user", "assistant"):
            continue
        content = msg.get("content", "") or ""
        if role == "assistant" and len(content) > max_single_chars:
            content = content[:max_single_chars] + "…(已截断)"

        if not trimmed:
            # 最新一条无论如何保留（截断到总预算），否则「如上报告」那轮会被整个丢掉
            if len(content) > max_total_chars:
                content = content[:max_total_chars] + "…(已截断)"
        elif total_chars + len(content) > max_total_chars:
            break  # 预算已满，丢弃更老的消息

        total_chars += len(content)
        trimmed.append({"role": role, "content": content})

    trimmed.reverse()  # 恢复时间正序
    if dangling_note is not None:
        # 悬空 user 消息是「最新一条」，必然保留在 trimmed 末尾；把中断标记紧跟其后，
        # 让模型读历史时明确「这条任务被中断了、还没做完」。标记很小，不再计入预算。
        trimmed.append({"role": "assistant", "content": dangling_note})
    return trimmed


def _read_minio_text(object_key: str) -> str:
    """从 MinIO 读取文本对象内容，解码失败降级为 replace，读不到返回空串。"""
    resp = minio_client.get_object(object_key)
    if resp is None:
        return ""
    try:
        data = resp.read()
    except Exception:
        return ""
    finally:
        try:
            resp.close()
            resp.release_conn()
        except Exception:
            pass
    if not data:
        return ""
    for enc in ("utf-8", "gbk", "utf-16"):
        try:
            return data.decode(enc, errors="strict")
        except (UnicodeDecodeError, LookupError):
            continue
    return data.decode("utf-8", errors="replace")


# 会话生成文件的 MinIO 上下文缓存：session_id -> (签名, 已拼好的 ctx 字符串)。
# 签名由对象键+大小拼成，文件清单不变（大多数轮次用户在追问、未生成新文件）时
# 直接复用缓存，避免每轮重复 list + 读内容。
_session_files_cache: dict[str, tuple[str, str]] = {}


def _files_signature(objects: list[dict]) -> str:
    """根据对象键+大小生成签名，用于判断会话文件清单是否变化。"""
    return "|".join(f"{o.get('path')}:{o.get('size')}" for o in objects)


def _build_files_ctx_from_objects(objects: list[dict]) -> str:
    """由 MinIO 对象清单拼出文件上下文（同步，读小文本文件内容内联）。"""
    _TEXT_EXTS = {'.html', '.htm', '.md', '.txt', '.csv', '.json', '.ttl',
                  '.xml', '.sql', '.py', '.yaml', '.yml'}
    _CONTENT_MAX_BYTES = 80_000   # 单个文本文件内容注入上限（字节）
    _TOTAL_MAX_CHARS = 60_000     # 整个注入块上限（字符），防止撑爆系统提示词

    lines = [
        "[系统] 本会话此前已生成以下文件（保存在对象存储中，跨会话/重建仍可用）。"
        "若用户要求「把如上/之前的报告转成 word」或修改、追加这些文件，直接取用下面给出的文件内容继续处理；"
        "不要因为「当前工作目录里没有该文件」就重新生成或反复澄清。"
    ]
    total_chars = len(lines[0])
    for obj in objects:
        name = obj.get("name") or ""
        obj_path = obj.get("path") or ""
        size = obj.get("size") or 0
        line = f"- {name}（{size} 字节）"
        lines.append(line)
        total_chars += len(line)

        ext = os.path.splitext(name)[1].lower()
        if not (ext in _TEXT_EXTS and 0 < size <= _CONTENT_MAX_BYTES):
            continue
        # 读内容前先检查总预算，超限直接终止，避免白读一次再丢弃
        if total_chars > _TOTAL_MAX_CHARS:
            lines.append("[系统] （文件内容较多，已截断；如需完整内容可继续追问）")
            break

        content = _read_minio_text(obj_path)
        if not content:
            continue
        # fence 按内容是否含 ``` 选择更长反引号，避免破坏代码块边界
        fence = "````" if "```" in content else "```"
        header = f"  文件内容（{name}）："
        remaining = _TOTAL_MAX_CHARS - total_chars
        if remaining <= 0:
            lines.append("[系统] （文件内容较多，已截断；如需完整内容可继续追问）")
            break
        if len(content) > remaining - len(fence) * 2 - len(header):
            content = content[:max(0, remaining - len(fence) * 2 - len(header))] + "…(已截断)"
        lines.append(header)
        lines.append(fence)
        lines.append(content)
        lines.append(fence)
        total_chars += len(header) + len(fence) * 2 + len(content)
    return "\n".join(lines)


def _chat_file_prefix(username: Optional[str], session_id: Optional[str], scope: str = "") -> str:
    """{prefix}/{username}/{session_id} —— 按用户隔离落盘，归到对应会话目录。

    scope ∈ {watch, modeling}（Dots 值守/建模）落到独立的 agent-dots 顶层目录，
    与本体智能体的 agent-chat 分开，避免两类会话的生成文件在「非结构化数据管理」里混在一起。
    username 用 _safe_profile_username 归一化（去掉路径分隔符/空白），避免用户名里的
    '/'、'\\' 造出嵌套目录或非法对象键；空用户名回退 anonymous，空会话回退 default。
    """
    settings = get_settings()
    user_key = _safe_profile_username(username) or "anonymous"
    sid = (session_id or "").strip() or "default"
    prefix = settings.agent_minio_prefix_dots if _scope_bucket(scope) == "dots" else settings.agent_minio_prefix
    return f"{prefix}/{user_key}/{sid}"


async def _build_session_files_context(session_id: str, username: Optional[str] = None, scope: str = "") -> str:
    """列出本会话此前已生成的文件，并把小型文本文件内容一并注入，供 agent 回读。

    解决「追问『把如上报告转 word』时找不到文件」的跨重建场景：本地副本在容器重建
    后会丢失，但文件已持久化到 MinIO（{prefix}/{username}/{session_id}/，prefix 按 scope
    区分 agent-chat/agent-dots）。这里从 MinIO 读清单 + 小文本文件内容，注入到
    ephemeral_system_prompt，让 agent 无需 read_file 也能拿到之前生成的报告内容，直接继续
    转换/修改，而不是因「当前工作目录里没有该文件」就重新生成或反复澄清。与
    _upload_generated_files_to_minio 保留本地副本互补：本地副本覆盖活会话内
    search_files/read_file，本注入覆盖重建后场景。

    同步的 MinIO 调用（list_objects / get_object）通过 asyncio.to_thread 丢到线程池，
    避免阻塞事件循环；并按文件清单签名缓存，清单不变时零重复读取。
    """
    settings = get_settings()
    if not settings.minio_enabled or not settings.agent_minio_prefix:
        return ""
    prefix = _chat_file_prefix(username, session_id, scope) + "/"
    try:
        objects = await asyncio.to_thread(minio_client.list_objects, prefix) or []
    except Exception as e:
        logger.warning(f"列举会话生成文件失败 {session_id}: {e}")
        return ""
    if not objects:
        return ""

    signature = _files_signature(objects)
    cached = _session_files_cache.get(session_id)
    if cached and cached[0] == signature:
        return cached[1]

    ctx = await asyncio.to_thread(_build_files_ctx_from_objects, objects)
    _session_files_cache[session_id] = (signature, ctx)
    return ctx


# ── 会话历史 Redis 持久化（重启不丢历史）────────────────────────
# _sessions 是进程内存，重启即清空。这里把它镜像到 Redis，使 agent 重启后
# 仍能恢复多轮上下文。用同步 redis 客户端 + 短超时，避免阻塞 async event loop；
# Redis 不可用时静默降级为纯内存（不影响主链路）。
_session_redis = None
_session_redis_failed_at = 0.0          # 上次连接失败的时间戳；冷却期后重试，避免每次读写都 ping 打满 Redis
_SESSION_REDIS_RETRY_INTERVAL = 30      # 失败后冷却 30s 再重试连接
_SESSION_REDIS_KEY_PREFIX = "ontomind:chat:"


def _get_session_redis():
    """延迟初始化同步 Redis 客户端；不可用返回 None（自愈：冷却期后重试连接）。

    失败不再永久降级，而是记时间戳，30s 后重新 ping 探活，Redis 恢复即可自动回连，无需重启。
    """
    global _session_redis, _session_redis_failed_at
    now = time.time()
    # 失败冷却期内直接返回 None，不重复 ping
    if _session_redis is None and now - _session_redis_failed_at < _SESSION_REDIS_RETRY_INTERVAL:
        return None
    if _session_redis is None:
        _session_redis_failed_at = now
        try:
            from src.ontomind_agent.services.redis_client import get_sync_redis

            settings = get_settings()
            client = get_sync_redis(settings)
            client.ping()  # 真正探活：from_url/Sentinel 只解析不建连，须 ping 才确认可达
            _session_redis = client
        except Exception as e:
            logger.warning(f"会话历史 Redis 不可用，降级为纯内存（{_SESSION_REDIS_RETRY_INTERVAL}s 后重试）: {e}")
            _session_redis = None  # 保留 None，允许冷却期后重试
    return _session_redis


def _session_redis_key(session_id: str) -> str:
    return f"{_SESSION_REDIS_KEY_PREFIX}{session_id}:history"


def _session_owner_key(session_id: str) -> str:
    return f"{_SESSION_REDIS_KEY_PREFIX}{session_id}:owner"


def _persist_session(session_id: str, scope: str = ""):
    """把内存会话历史写入 Redis（fire-and-forget，失败静默）。"""
    try:
        r = _get_session_redis()
        if not r:
            return
        history = _sessions.get(session_id)
        if history is None:
            return
        r.set(_session_redis_key(session_id),
              json.dumps(history, ensure_ascii=False), ex=_redis_ttl_seconds("history", scope))
        # 同时持久化会话归属人，重启后 get_session/delete_session 的越权校验仍生效（否则 fail-open）
        owner = _session_owner.get(session_id)
        if owner:
            r.set(_session_owner_key(session_id), owner, ex=_redis_ttl_seconds("history", scope))
    except Exception:
        pass


def _restore_session(session_id: str) -> bool:
    """从 Redis 恢复会话历史到内存。成功返回 True，否则 False。"""
    try:
        r = _get_session_redis()
        if not r:
            return False
        data = r.get(_session_redis_key(session_id))
        if not data:
            return False
        history = json.loads(data)
        if isinstance(history, list):
            _sessions[session_id] = history
            _session_last_active[session_id] = time.time()
            # 恢复会话归属人（与历史同 TTL 一起持久化），保证重启后越权校验不失效
            try:
                owner_data = r.get(_session_owner_key(session_id))
                if owner_data:
                    _session_owner[session_id] = owner_data.decode() if isinstance(owner_data, bytes) else str(owner_data)
            except Exception:
                pass
            return True
    except Exception:
        pass
    return False


def _delete_session_from_redis(session_id: str):
    """删除 Redis 中的会话历史（fire-and-forget，失败静默）。"""
    try:
        r = _get_session_redis()
        if r:
            r.delete(_session_redis_key(session_id), _session_owner_key(session_id))
    except Exception:
        pass


# ── 分层记忆：滚动摘要 / 萃取事实 / 用户画像（Redis 持久化，不可用降级纯内存） ──

# 滚动摘要状态：session_id -> {"text": str, "folded_upto": int}
#   folded_upto = _sessions[session_id] 中「已折叠进 text」的消息条数下标；
#   _sessions 全文持久化、append-only，下标跨进程重启稳定。
_session_summaries: dict[str, dict] = {}

# 萃取事实：session_id -> list[{"type","subject","value","confidence","ts"}]
_session_facts: dict[str, list] = {}

# 用户行为画像：safe_username -> dict
_user_profiles: dict[str, dict] = {}


def _summary_redis_key(session_id: str) -> str:
    return f"{_SESSION_REDIS_KEY_PREFIX}{session_id}:summary"


def _facts_redis_key(session_id: str) -> str:
    return f"{_SESSION_REDIS_KEY_PREFIX}{session_id}:facts"


def _profile_redis_key(username: str) -> str:
    return f"ontomind:user:{username}:profile"


def _safe_profile_username(username) -> str:
    """把 JWT sub 归一化成安全的 Redis key 片段（去掉 key 分隔符与空白）。"""
    if not username:
        return ""
    return re.sub(r"[\s:/\\.]", "_", str(username))


def _memory_namespace(username, scope: str = "") -> str:
    """用户名 + 对话 scope（watch/modeling/空）合成记忆命名空间。

    scope 非空时拼进 key，使主动值守、交互式建模、本体智能体三者的画像与
    跨会话长期记忆互相隔离；scope 为空保持旧版 key（本体智能体向后兼容）。
    """
    safe = _safe_profile_username(username)
    if not safe:
        return ""
    scope = (scope or "").strip()
    return f"{safe}:{scope}" if scope else safe


def _get_session_summary_state(session_id: str) -> dict:
    """返回 {text, folded_upto}。内存优先，miss 从 Redis 恢复，都不可用回退空状态。"""
    st = _session_summaries.get(session_id)
    if st is not None:
        return st
    st = {"text": "", "folded_upto": 0}
    try:
        r = _get_session_redis()
        if r:
            raw = r.get(_summary_redis_key(session_id))
            if raw:
                data = json.loads(raw)
                if isinstance(data, dict):
                    st["text"] = data.get("text", "") or ""
                    try:
                        st["folded_upto"] = int(data.get("folded_upto", 0) or 0)
                    except (TypeError, ValueError):
                        st["folded_upto"] = 0
    except Exception:
        pass
    _session_summaries[session_id] = st
    return st


def _persist_session_summary(session_id: str, scope: str = ""):
    """把滚动摘要状态写入 Redis（fire-and-forget，失败静默）。"""
    try:
        r = _get_session_redis()
        if not r:
            return
        st = _session_summaries.get(session_id)
        if st is None:
            return
        r.set(_summary_redis_key(session_id), json.dumps(st, ensure_ascii=False), ex=_redis_ttl_seconds("summary", scope))
    except Exception:
        pass


def _get_session_summary_text(session_id: str) -> str:
    """回合开始时读摘要文本（纯内存/Redis，无 LLM 调用）。"""
    return _get_session_summary_state(session_id).get("text", "") or ""


def _get_session_facts(session_id: str) -> list:
    if session_id in _session_facts:
        return _session_facts[session_id]
    facts: list = []
    try:
        r = _get_session_redis()
        if r:
            raw = r.get(_facts_redis_key(session_id))
            if raw:
                data = json.loads(raw)
                if isinstance(data, list):
                    facts = data
    except Exception:
        pass
    _session_facts[session_id] = facts
    return facts


def _persist_session_facts(session_id: str, scope: str = ""):
    try:
        r = _get_session_redis()
        if not r:
            return
        facts = _session_facts.get(session_id)
        if facts is None:
            return
        r.set(_facts_redis_key(session_id), json.dumps(facts, ensure_ascii=False), ex=_redis_ttl_seconds("facts", scope))
    except Exception:
        pass


def _merge_facts(existing: list, new: list) -> list:
    """按 (type, subject) 去重合并：同键新值覆盖旧值，最多保留 200 条。"""
    merged: dict = {tuple((f.get("type"), f.get("subject"))): f for f in (existing or [])}
    for f in (new or []):
        if not isinstance(f, dict):
            continue
        key = (f.get("type"), f.get("subject"))
        if not key[0] or not key[1]:
            continue
        f.setdefault("ts", int(time.time()))
        merged[key] = f
    return list(merged.values())[-200:]


def _get_user_profile(username: str) -> dict:
    if username in _user_profiles:
        return _user_profiles[username]
    p: dict = {}
    try:
        r = _get_session_redis()
        if r:
            raw = r.get(_profile_redis_key(username))
            if raw:
                data = json.loads(raw)
                if isinstance(data, dict):
                    p = data
    except Exception:
        pass
    _user_profiles[username] = p
    return p


def _persist_user_profile(username: str, scope: str = ""):
    try:
        r = _get_session_redis()
        if not r:
            return
        p = _user_profiles.get(username)
        if p is None:
            return
        r.set(_profile_redis_key(username), json.dumps(p, ensure_ascii=False), ex=_redis_ttl_seconds("profile", scope))
    except Exception:
        pass


def _purge_session_from_profile(username, session_id: str, scope: str = "") -> None:
    """删除会话时精确回退画像：按 per-session 贡献次数减去 count/conf_sum 并重算置信度。

    sessions 现为 {session_id: {"count","conf_sum"}} 映射（新数据精确）：
    - 减去该会话的贡献次数与置信度和；
    - count 归零或无剩余会话的条目（唯一证据就是被删会话）整体删除；
    - 否则重算 confidence = conf_sum / count。
    旧版 list 格式（存量极少）走降级：仅剔除该 id、不减聚合，尽力而为。
    """
    if not session_id:
        return
    ns = _memory_namespace(username, scope)
    if not ns:
        return
    try:
        p = _get_user_profile(ns)
        prefs = p.get("preferences") or {}
        if not isinstance(prefs, dict):
            return
        changed = False
        for key in list(prefs.keys()):
            e = prefs.get(key)
            if not isinstance(e, dict):
                continue
            sessions = e.get("sessions")
            if isinstance(sessions, dict):
                if session_id not in sessions:
                    continue
                contrib = sessions.pop(session_id, None)
                cc = int((contrib or {}).get("count", 0) or 0)
                cs = float((contrib or {}).get("conf_sum", 0.0) or 0.0)
                e["count"] = max(0, int(e.get("count", 0) or 0) - cc)
                e["conf_sum"] = max(0.0, float(e.get("conf_sum", 0.0) or 0.0) - cs)
                if e["count"] <= 0 or not sessions:
                    prefs.pop(key, None)
                else:
                    e["confidence"] = round(e["conf_sum"] / e["count"], 3)
            elif isinstance(sessions, list):
                # 旧版 list：无法精确回退聚合，仅剔除该 id（尽力而为）
                if session_id not in sessions:
                    continue
                sessions = [s for s in sessions if s != session_id]
                if not sessions:
                    prefs.pop(key, None)
                else:
                    e["sessions"] = sessions
            else:
                continue
            changed = True
        if changed:
            p["preferences"] = prefs
            _user_profiles[ns] = p
            _persist_user_profile(ns, scope or "")
    except Exception as e:
        logger.warning(f"[记忆] 画像溯源清理失败，跳过: {e}")


# ── 长期记忆（episodic）：跨会话原始片段 + 向量检索 ──
# 向量来源：模型供应商的 embedding 模型（OpenAI 兼容 /embeddings），模型名由系统配置
# agent.chat.memory.embedding-model 指定；为空则 episodic 自动降级关闭（不影响其它层）。
# 存储：每个用户一个 Redis key（JSON list），向量与片段同存；召回用 Python 余弦相似度，
# 规模为「每用户数百条」，暴力 KNN 快于服务端检索往返，也避免为向量检索升级 Redis 大版本。

_EPISODIC_REDIS_KEY_PREFIX = "ontomind:episodic:"
_EPISODIC_MAX_FRAGMENTS = 500           # 每用户最多保留的跨会话片段数（超出按最旧淘汰）
_embedding_config_cache: dict = {}
_EMBEDDING_CONFIG_CACHE_TTL = 60
# 调用失败的 embedding 模型进入短冷却（model_key -> 冷却截止时间戳），避免每轮都等一个已挂模型超时
_embedding_unhealthy_until: dict = {}
_EMBEDDING_UNHEALTHY_COOLDOWN = 120

_FACT_TYPE_LABELS = {
    "entity": "实体", "fact": "事实", "decision": "决策", "todo": "待办",
    "preference": "偏好", "user_fact": "用户事实", "goal": "目标",
}


def _episodic_redis_key(username: str) -> str:
    return f"{_EPISODIC_REDIS_KEY_PREFIX}{username}"


def _fact_text(f: dict) -> str:
    """把结构化事实拼成自然语言片段，供 embedding 与注入展示共用。"""
    t = str(f.get("type") or "fact")
    label = _FACT_TYPE_LABELS.get(t, t)
    subject = str(f.get("subject") or "").strip()
    value = str(f.get("value") or "").strip()
    return f"{label}：{subject}：{value}" if subject else f"{label}：{value}"


def _parse_model_capabilities(raw) -> list:
    """把模型的 capabilities 字段统一解析为小写字符串列表（可能是 JSON 字符串或数组）。"""
    caps: list = []
    if isinstance(raw, list):
        caps = [str(c).lower() for c in raw]
    elif isinstance(raw, str):
        try:
            parsed = json.loads(raw)
            if isinstance(parsed, list):
                caps = [str(c).lower() for c in parsed]
            else:
                caps = [raw.strip().lower()]
        except Exception:
            caps = [raw.strip().lower()]
    return caps


def _is_embedding_model(model: dict) -> bool:
    """判断模型是否可作 embedding：capabilities 含 embedding，或模型名/ID 含 embed 关键词。"""
    if "embedding" in _parse_model_capabilities(model.get("capabilities")):
        return True
    name = " ".join([
        str(model.get("name") or ""),
        str(model.get("modelId") or model.get("model_id") or ""),
    ]).lower()
    return "embed" in name


async def _find_embedding_model_configs() -> list:
    """扫描所有活跃供应商，收集全部 embedding 能力模型配置（capabilities 含 embedding 或模型名含 embed）。

    用于系统配置未显式指定 embedding_model 时的自动识别，以及显式模型不可用时的 failover 候选；
    结果由 _resolve_embedding_configs 带 60s 缓存，用户中途新配 embedding 模型后 60s 内即可被识别。
    """
    found: list = []
    try:
        client = ServerApiClient(get_settings())
        providers = await client.get_model_providers()
        for provider in providers:
            if provider.get("status", "").upper() != "ACTIVE":
                continue
            if not (provider.get("apiKey") or ""):
                continue
            for model in (provider.get("models") or []):
                if not isinstance(model, dict):
                    continue
                model_id = str(model.get("modelId", model.get("model_id", "")) or "").strip()
                if not model_id:
                    continue
                if _is_embedding_model(model):
                    resolved_key = f"{provider.get('id')}::{model_id}"
                    logger.info(f"[记忆] 自动识别到 embedding 模型: provider={provider.get('name')}, model={model_id}")
                    found.append(_build_model_config(provider, model_id, resolved_key))
    except Exception as e:
        logger.warning(f"[记忆] 扫描 embedding 模型失败: {e}")
    return found


async def _resolve_embedding_configs(mem_cfg: dict) -> list:
    """解析候选 embedding 模型调用配置列表（60s 缓存），按优先级排序：
    1. 系统配置显式指定的 embedding_model（若有，放最前）；
    2. 自动扫描到的其余 embedding 能力模型（作为 failover 候选）。
    调用方按序尝试，失败自动切下一个。
    """
    model = (mem_cfg.get("embedding_model") or "").strip()
    now = time.time()
    cached = _embedding_config_cache.get("cfg")
    # 缓存命中需同时满足：未过期 + 显式模型名未变（切模型/新配模型时立即失效重扫）
    if cached is not None and (now - cached[0]) < _EMBEDDING_CONFIG_CACHE_TTL and cached[2] == model:
        return cached[1]
    cfgs: list = []
    try:
        if model:
            explicit = await _resolve_model_config(model) or {}
            # 缺少 api_base/api_key 视为未解析成功（不参与候选）
            if explicit and explicit.get("api_base") and explicit.get("api_key"):
                cfgs.append(explicit)
            else:
                # 显式指定的 embedding 模型名未解析成功：多半是配置值与模型管理的 modelId 不完全一致
                # （大小写/连字符），或该模型所在供应商未启用/未配 apiKey。打印出读取到的值便于定位。
                logger.warning(
                    f"[记忆] 配置的 embedding 模型未解析成功，将回退自动识别: "
                    f"embedding_model={model!r}（需与模型管理中的 modelId 完全一致，如 Qwen3-Embedding-8B）"
                )
        for cfg in await _find_embedding_model_configs():
            if cfg.get("api_base") and cfg.get("api_key"):
                cfgs.append(cfg)
    except Exception as e:
        logger.warning(f"[记忆] 解析 embedding 配置失败: {e}")
    # 保序去重：显式指定与自动扫描可能指向同一 model_key，保留靠前的（显式优先）
    seen = set()
    deduped: list = []
    for c in cfgs:
        k = c.get("model_key") or c.get("model")
        if not k or k in seen:
            continue
        seen.add(k)
        deduped.append(c)
    _embedding_config_cache["cfg"] = (now, deduped, model)
    return deduped


async def _embed_texts(texts: list, mem_cfg: dict) -> list | None:
    """调用 embedding 模型把文本转向量；多候选按序尝试，失败自动切下一个；全部失败返回 None（调用方降级跳过）。"""
    texts = [str(t).strip() for t in (texts or []) if t and str(t).strip()]
    if not texts:
        return None
    cfgs = await _resolve_embedding_configs(mem_cfg)
    if not cfgs:
        return None
    from src.ontomind_agent.llm.compat import litellm
    now = time.time()
    last_err = None
    for cfg in cfgs:
        key = cfg.get("model_key") or cfg.get("model")
        # 冷却期内的模型跳过，避免每轮都等一个已挂模型超时
        if key and _embedding_unhealthy_until.get(key, 0) > now:
            continue
        try:
            resp = await litellm.aembedding(
                model=cfg["model"],
                api_key=cfg["api_key"],
                api_base=cfg["api_base"],
                auth_scheme=cfg.get("auth_scheme", "bearer"),
                ssl_verify=not cfg.get("ignore_ssl_errors", False),
                input=texts,
                timeout=30,
            )
            data = resp.data or []
            vecs: list = [None] * len(texts)
            for item in data:
                idx = int(getattr(item, "index", 0) or 0)
                emb = getattr(item, "embedding", None)
                if 0 <= idx < len(vecs):
                    vecs[idx] = [float(x) for x in (emb or [])]
            if all(v for v in vecs):
                if key:
                    _embedding_unhealthy_until.pop(key, None)  # 成功则清除冷却标记
                return vecs
        except Exception as e:
            last_err = e
            logger.warning(f"[记忆] embedding 调用失败 {cfg.get('model')}，尝试下一个候选: {e}")
            if key:
                _embedding_unhealthy_until[key] = now + _EMBEDDING_UNHEALTHY_COOLDOWN
            continue
    if last_err is not None:
        logger.warning(f"[记忆] 所有 embedding 模型均调用失败，本轮降级跳过: {last_err}")
    return None


def _cosine_similarity(a: list, b: list) -> float:
    """余弦相似度；维度不一致或零向量返回 0。"""
    if len(a) != len(b) or not a:
        return 0.0
    dot = 0.0
    na = 0.0
    nb = 0.0
    for x, y in zip(a, b):
        dot += x * y
        na += x * x
        nb += y * y
    if na == 0.0 or nb == 0.0:
        return 0.0
    return dot / ((na ** 0.5) * (nb ** 0.5))


def _get_episodic_fragments(username: str) -> list:
    """读取某用户的跨会话片段列表（JSON list）；无/损坏返回 []。"""
    try:
        r = _get_session_redis()
        if r:
            raw = r.get(_episodic_redis_key(username))
            if raw:
                data = json.loads(raw)
                if isinstance(data, list):
                    return data
    except Exception:
        pass
    return []


async def _write_episodic_facts(username, facts, session_id: str, mem_cfg: dict, scope: str = ""):
    """回合结束异步调用：把会话级事实（entity/fact/decision/todo）写入跨会话向量片段库。

    preference/user_fact/goal 属于画像，不重复入库；embedding 未配置或失败时静默降级。
    """
    if not mem_cfg.get("episodic_enabled", True):
        return
    ns = _memory_namespace(username, scope)
    if not ns:
        return
    frags = [f for f in (facts or [])
             if isinstance(f, dict) and f.get("type") not in ("preference", "user_fact", "goal")]
    if not frags:
        return
    vecs = await _embed_texts([_fact_text(f) for f in frags], mem_cfg)
    if not vecs or len(vecs) != len(frags):
        return
    now = int(time.time())
    new_items = []
    for f, vec in zip(frags, vecs):
        if not vec:
            continue
        new_items.append({
            "type": f.get("type"),
            "subject": f.get("subject"),
            "value": f.get("value"),
            "confidence": f.get("confidence"),
            "ts": now,
            "session_id": session_id,
            "vec": vec,
        })
    if not new_items:
        return
    existing = _get_episodic_fragments(ns)
    dim = len(new_items[0]["vec"])
    # 向量维度变化（换了 embedding 模型）时清空重建，避免余弦计算维度不一致
    if existing and any(not isinstance(e, dict) or not e.get("vec") or len(e["vec"]) != dim for e in existing):
        existing = []
    merged = {(e.get("type"), e.get("subject")): e
              for e in existing if isinstance(e, dict) and e.get("type")}
    for item in new_items:
        merged[(item.get("type"), item.get("subject"))] = item
    fragments = list(merged.values())
    # 按 ts 从新到旧排序后截断上限（淘汰最旧）
    fragments.sort(key=lambda e: int(e.get("ts", 0) or 0), reverse=True)
    fragments = fragments[:_EPISODIC_MAX_FRAGMENTS]
    try:
        r = _get_session_redis()
        if r:
            r.set(_episodic_redis_key(ns), json.dumps(fragments, ensure_ascii=False),
                  ex=_redis_ttl_seconds("episodic", scope))
    except Exception as e:
        logger.warning(f"[记忆] episodic 写入失败，跳过: {e}")


async def _retrieve_episodic(username, user_msg: str, mem_cfg: dict, scope: str = "") -> list:
    """回合开始异步调用：用当前用户消息向量检索 top-k 跨会话相关片段。"""
    if not mem_cfg.get("episodic_enabled", True):
        return []
    if not (user_msg or "").strip():
        return []
    ns = _memory_namespace(username, scope)
    if not ns:
        return []
    fragments = _get_episodic_fragments(ns)
    if not fragments:
        return []
    vecs = await _embed_texts([user_msg], mem_cfg)
    if not vecs or not vecs[0]:
        return []
    qvec = vecs[0]
    scored = []
    for e in fragments:
        if not isinstance(e, dict) or not e.get("vec"):
            continue
        sim = _cosine_similarity(qvec, e["vec"])
        if sim > 0:
            scored.append((sim, e))
    scored.sort(key=lambda x: x[0], reverse=True)
    top_k = max(1, int(mem_cfg.get("episodic_top_k", 5) or 5))
    out = []
    for sim, e in scored[:top_k]:
        item = {k: e.get(k) for k in ("type", "subject", "value", "confidence", "ts", "session_id")}
        item["_score"] = round(sim, 4)
        out.append(item)
    return out


def _purge_session_from_episodic(username, session_id: str, scope: str = "") -> None:
    """删除会话时移除该会话贡献的跨会话片段（与画像溯源清理保持一致的隐私语义）。"""
    if not session_id:
        return
    ns = _memory_namespace(username, scope)
    if not ns:
        return
    try:
        fragments = _get_episodic_fragments(ns)
        if not fragments:
            return
        kept = [e for e in fragments if not (isinstance(e, dict) and e.get("session_id") == session_id)]
        if len(kept) == len(fragments):
            return
        r = _get_session_redis()
        if r:
            if kept:
                r.set(_episodic_redis_key(ns), json.dumps(kept, ensure_ascii=False),
                      ex=_redis_ttl_seconds("episodic", scope))
            else:
                r.delete(_episodic_redis_key(ns))
    except Exception as e:
        logger.warning(f"[记忆] episodic 溯源清理失败，跳过: {e}")


def _clear_episodic(username, scope: str = "") -> None:
    """清空某用户的跨会话片段（与「清空画像」联动）。"""
    ns = _memory_namespace(username, scope)
    if not ns:
        return
    try:
        r = _get_session_redis()
        if r:
            r.delete(_episodic_redis_key(ns))
    except Exception:
        pass


async def _summarize_via_llm(model_config: dict, system_prompt: str, user_text: str, max_chars: int,
                             max_tokens: int | None = None) -> str:
    """用 chat 同一模型做摘要/萃取（OpenAI 兼容直连）。失败抛异常，由调用方降级。"""
    from src.ontomind_agent.llm.compat import litellm
    model = model_config.get("model") or ""
    api_key = model_config.get("api_key") or ""
    api_base = model_config.get("api_base") or ""
    if not model or not api_base:
        raise ValueError("模型配置缺失，无法摘要")
    resp = await litellm.acompletion(
        model=model,
        api_key=api_key,
        api_base=api_base,
        auth_scheme=model_config.get("auth_scheme", "bearer"),
        ssl_verify=not bool(model_config.get("ignore_ssl_errors", False)),
        messages=[
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": user_text},
        ],
        temperature=0,
        max_tokens=max_tokens if max_tokens is not None else min(int(max_chars) + 256, 4000),
        # 摘要/事实萃取是回合结束后的 fire-and-forget 异步任务，不阻塞用户；
        # 慢模型（如 deepseek-v4-flash）20s 内回不来导致萃取超时、画像永远为空，放宽到 60s。
        timeout=60,
    )
    msg = resp.choices[0].message
    content = getattr(msg, "content", None) or ""
    if not content.strip():
        # 推理模型可能把最终答案放在 reasoning_content，content 为空时回退（与 gateway.py 一致）
        content = getattr(msg, "reasoning_content", None) or ""
    return content.strip()


_SUMMARY_SYSTEM_PROMPT = (
    "你是对话记忆压缩器。合并【已有摘要】和【新增对话片段】，输出更新后的摘要。\n"
    "必须保留：具体数字与单位、文件名、本体名、实体名、用户已确认的决策与结论、未完成事项。\n"
    "压缩：寒暄、过程性叙述、重复表述。\n"
    "只输出摘要正文，不加标题、不加解释，总长不超过 2000 字。"
)


async def _rollup_session_async(session_id: str, mem_cfg: dict, model_config: dict, scope: str = ""):
    """回合结束异步调用：把超过最近 max_turns 轮的旧消息折叠进滚动摘要。失败静默降级（不推进水位线，下轮重试）。"""
    if not mem_cfg.get("summary_enabled", False):
        return
    try:
        history = _sessions.get(session_id, [])
        if not history:
            return
        if history[-1].get("role") == "user":
            history = history[:-1]
        keep = max(1, int(mem_cfg.get("max_turns", 5))) * 2
        fold_boundary = max(0, len(history) - keep)
        st = _get_session_summary_state(session_id)
        if fold_boundary <= st["folded_upto"]:
            return  # 没有新「变老」的消息，无 LLM 调用
        new_seg = history[st["folded_upto"]:fold_boundary]
        seg_text = "\n".join(
            f'{m.get("role")}: {(m.get("content") or "")[:2000]}' for m in new_seg
        )
        max_chars = int(mem_cfg.get("summary_max_chars", 2000))
        st["text"] = await _summarize_via_llm(
            model_config, _SUMMARY_SYSTEM_PROMPT,
            f"已有摘要：\n{st['text']}\n\n新增对话：\n{seg_text}", max_chars,
        )
        st["folded_upto"] = fold_boundary
        _persist_session_summary(session_id, scope)
    except Exception as e:
        logger.warning(f"[记忆] 摘要折叠失败，本轮跳过（下轮重试）: {e}")


_EXTRACT_SYSTEM_PROMPT = (
    "从对话中提取结构化事实，只输出 JSON 数组，每项：\n"
    '{"type":"entity|fact|decision|todo|preference|user_fact|goal","subject":"主题","value":"内容","confidence":0~1}\n'
    "规则：\n"
    "- subject 是「这条事实讲的是哪个具体话题」的简短主题词（如 输出格式、展示方式、母语、角色、技术栈、负责本体），\n"
    "  必须具体到话题本身，绝不能写成「用户」「我」这类不区分话题的泛指词；不同话题不能用同一个 subject。\n"
    "- 同一话题前后说法不同（如先说喜欢表格、后说喜欢一行行）→ subject 必须保持一致，value 只写最新结论，\n"
    "  让系统识别为同一条的更新/冲突，而不是拆成两条。\n"
    "- value 只写内容本身，不要加「用户偏好」「用户是」这类冗余前缀（type 已经表达类别）。\n"
    "- preference 只用于「跨会话仍成立」的稳定偏好（输出格式/展示方式/回答风格/常用工具等）。\n"
    "- user_fact 只用于「关于用户本人的稳定事实」（角色、母语、技术栈、单位、负责的租户/本体等）。\n"
    "- goal 只用于「用户的长期目标/推进方向」（跨会话仍成立）。\n"
    "- fact/entity 是知识库/第三方数据（学生成绩、课程、老师等），绝不能归为 preference/user_fact/goal。\n"
    "- 一次性指令归为 todo 或 fact；单次提及的置信度不要高于 0.6；同义项合并成一条。\n"
    "- 没有可提取的只输出 []；不要输出 JSON 之外的任何文字。"
)


def _parse_facts_json(raw: str):
    """从 LLM 输出解析事实 JSON 数组，容错推理模型的 <think> 前缀 / markdown 代码块 / 夹杂文字。

    返回 list 或 None。与 query.py 的健壮 JSON 提取策略保持一致，但目标类型是数组。
    """
    if not raw:
        return None
    text = raw.strip()
    # 1) 剥离推理模型 <think>...</think> 块（deepseek-v4-flash 等可能带 reasoning 前缀）
    text = re.sub(r"<think[^>]*>[\s\S]*?</think\s*>", "", text, flags=re.IGNORECASE).strip()
    # 2) 直接解析
    try:
        v = json.loads(text)
        return v if isinstance(v, list) else None
    except (json.JSONDecodeError, ValueError):
        pass
    # 3) markdown 代码块 ```json ... ``` / ``` ... ```
    m = re.search(r"```(?:json)?\s*([\s\S]*?)```", text)
    if m:
        try:
            v = json.loads(m.group(1).strip())
            return v if isinstance(v, list) else None
        except (json.JSONDecodeError, ValueError):
            pass
    # 4) 提取最后一个完整 [...] 数组（平衡括号扫描，容忍前后夹杂文字）
    depth = 0
    last_start = -1
    for i, ch in enumerate(text):
        if ch == "[":
            if depth == 0:
                last_start = i
            depth += 1
        elif ch == "]":
            depth -= 1
            if depth == 0 and last_start >= 0:
                candidate = text[last_start:i + 1]
                try:
                    v = json.loads(candidate)
                    if isinstance(v, list):
                        return v
                except (json.JSONDecodeError, ValueError):
                    last_start = -1
    return None


def _get_profile_subject_names(username, scope: str = "") -> list:
    """读取当前用户已有画像的主题词（preference/user_fact/goal 三类），供萃取提示复用原词。

    萃取是逐轮无状态的：LLM 看不到历史，容易把同一话题先后拆成不同词（如「结果展示方式」
    与「展示方式」），导致画像出现两条同义偏好而非「改口」。把已有主题喂给 LLM 可促其复用。
    """
    ns = _memory_namespace(username, scope)
    if not ns:
        return []
    p = _get_user_profile(ns)
    prefs = p.get("preferences") or {}
    if not isinstance(prefs, dict):
        return []
    return [k.partition(":")[2] for k in prefs.keys()
            if k.partition(":")[0] in ("preference", "user_fact", "goal")]


async def _extract_facts_async(session_id: str, user_msg: str, assistant_reply: str,
                               mem_cfg: dict, model_config: dict, username: str = None,
                               scope: str = "") -> list:
    """回合结束异步调用：从刚完成的一轮对话萃取结构化事实，合并进会话事实。

    返回本轮新抽取的条目（供画像聚合使用）；跳过或失败时返回 []。
    """
    if not mem_cfg.get("facts_enabled", False):
        return []
    if not assistant_reply:
        return []
    try:
        system_prompt = _EXTRACT_SYSTEM_PROMPT
        existing = _get_profile_subject_names(username, scope)
        if existing:
            system_prompt += (
                "\n- 已有画像主题（本轮若属同一话题，subject 必须原样复用下列原词，"
                "即使措辞不同如「结果展示方式」≈「展示方式」；仅当确属全新话题才用新词）："
                + "、".join(existing) + "。"
            )
        raw = await _summarize_via_llm(
            model_config, system_prompt,
            f"用户：{user_msg}\n助手：{assistant_reply[:4000]}", 2000, max_tokens=8000,
        )
        facts = _parse_facts_json(raw)
        if not isinstance(facts, list):
            if (raw or "").strip():
                # 有输出但解析不出 JSON 数组：打日志含 raw 前 200 字，便于定位模型返回形态
                logger.warning(f"[记忆] 事实萃取解析失败（raw 非 JSON），本轮跳过: {raw.strip()[:200]!r}")
            else:
                # 空输出：推理模型可能把答案放在 reasoning_content 或 content 未剥离干净
                logger.warning("[记忆] 事实萃取返回空内容，本轮跳过（可能输出在 reasoning_content）")
            return []
        if facts:
            by_type: dict = {}
            for f in facts:
                if isinstance(f, dict):
                    t = f.get("type") or "?"
                    by_type[t] = by_type.get(t, 0) + 1
            logger.info(f"[记忆] 事实萃取产出 {len(facts)} 条: {by_type}")
        else:
            logger.info("[记忆] 事实萃取本轮无新事实（返回 []）")
        merged = _merge_facts(_get_session_facts(session_id), facts)
        _session_facts[session_id] = merged
        _persist_session_facts(session_id, scope)
        return facts
    except Exception as e:
        logger.warning(f"[记忆] 事实萃取失败，本轮跳过: {e}")
        return []


# 画像参数：稳定性门槛 / 滑动窗口降权 / 淘汰上限
_PROFILE_STABLE_MIN_COUNT = 2          # 频次 ≥2 视为稳定偏好
_PROFILE_STABLE_MIN_SESSIONS = 2       # 或跨 ≥2 个会话
_PROFILE_INJECT_MAX_PREFS = 6          # 注入最多条偏好
_PROFILE_INJECT_MAX_AGE_DAYS = 30      # 注入只看最近 30 天出现过的偏好（滑动窗口降权）
_PROFILE_MAX_PREFS = 100               # 画像偏好条数上限
_PROFILE_EVICT_AGE_DAYS = 90           # 超过 90 天未出现则淘汰


def _legacy_sessions_to_dict(sessions, conf) -> dict:
    """把旧版 sessions（列表）迁移为 {session_id: {"count","conf_sum"}} 映射。

    旧数据只存了去重后的会话 id 列表 + 聚合 count，无法还原逐次贡献分布，
    故每个会话按 1 次、conf 记平均置信度，尽力而为；迁移后的新数据精确。
    """
    out: dict = {}
    if isinstance(sessions, list):
        for sid in sessions:
            if sid:
                out[str(sid)] = {"count": 1, "conf_sum": float(conf or 0.5)}
    return out


def _aggregate_profile_preferences(profile: dict, facts: list, session_id: str):
    """把萃取出的 preference/user_fact/goal 条目聚合进画像（置信度累积 + 跨会话证据 + 时间戳 + 淘汰）。

    只收这三类「关于用户的稳定认知」：fact/entity/decision/todo 是知识库数据或一次性会话事实，
    属于 L2 会话记忆而非用户画像，混入会把画像刷成数据事实列表（如「Alice 分数 95」）。

    - 冲突：同 subject 值不同时，最新结论直接生效（recency 优先），旧值归档到 conflicts 列表备查（不静默丢弃、不做置信度仲裁）。
    - 置信度累积：count/conf_sum 只累计「当前值」的同值确认，confidence = conf_sum / count 派生；值变更后归零重算。
    - 溯源：sessions 为 {session_id: {"count","conf_sum"}} 逐会话记贡献，删除会话时可精确回退。
    - 淘汰：超过 EVICT 天未出现的条目删除；超 MAX 条时淘汰最旧。
    """
    # 注意：必须用 get("preferences")（缺省 None）而非 get("preferences", {})。
    # 后者在 key 缺失时返回一个「脱离 profile」的临时空 dict，循环里写入的条目会被丢弃，
    # 导致首次聚合（画像尚无 preferences 字段时）永远写不回 profile —— 画像偏好为空的根因。
    prefs = profile.get("preferences")
    if not isinstance(prefs, dict):
        prefs = {}
        profile["preferences"] = prefs
    now = int(time.time())
    for f in (facts or []):
        if not isinstance(f, dict):
            continue
        ftype = f.get("type")
        if ftype not in ("preference", "user_fact", "goal"):
            continue  # fact/entity/decision/todo 是知识库数据或会话事实，不属于用户稳定认知，不进画像
        subject = str(f.get("subject") or "").strip()
        value = str(f.get("value") or "").strip()
        if not subject or not value:
            continue
        try:
            conf = float(f.get("confidence"))
        except (TypeError, ValueError):
            conf = 0.5
        key = f"{ftype}:{subject}"
        entry = prefs.get(key)
        if not isinstance(entry, dict):
            entry = {"value": value, "confidence": 0.0, "count": 0, "conf_sum": 0.0,
                     "sessions": {}, "updated_at": now}
            prefs[key] = entry
        if entry.get("value") != value:
            # 值冲突：最新结论直接生效（萃取 prompt 已约束 value 只写最新结论），
            # 旧值连同其统计整体归档到 conflicts 列表备查，不再用置信度二次仲裁。
            entry.setdefault("conflicts", []).append({
                "value": entry.get("value"),
                "confidence": entry.get("confidence"),
                "count": entry.get("count"),
                "updated_at": int(entry.get("updated_at") or now),
            })
            entry["value"] = value
            # count/conf_sum/sessions 归零，按「当前值」重新累积，
            # 使 confidence 成为「当前值的同值确认置信度」，不被旧值稀释。
            entry["count"] = 0
            entry["conf_sum"] = 0.0
            entry["confidence"] = 0.0
            entry["sessions"] = {}
        # 聚合：count/conf_sum 精确累积，confidence = conf_sum / count（派生量）
        count = int(entry.get("count", 0) or 0)
        if "conf_sum" in entry:
            conf_sum = float(entry.get("conf_sum", 0.0) or 0.0)
        else:
            # 旧数据无 conf_sum：由 confidence * count 近似还原（rounding 误差可忽略）
            conf_sum = float(entry.get("confidence", 0.0) or 0.0) * count
        entry["count"] = count + 1
        entry["conf_sum"] = conf_sum + conf
        entry["confidence"] = round((conf_sum + conf) / (count + 1), 3)
        # 溯源：按会话记逐次贡献次数与置信度和，删除会话时可精确回退
        sessions = entry.get("sessions")
        if not isinstance(sessions, dict):
            sessions = _legacy_sessions_to_dict(sessions, conf)
        if session_id:
            contrib = sessions.get(session_id)
            if not isinstance(contrib, dict):
                contrib = {"count": 0, "conf_sum": 0.0}
            contrib["count"] = int(contrib.get("count", 0) or 0) + 1
            contrib["conf_sum"] = float(contrib.get("conf_sum", 0.0) or 0.0) + conf
            sessions[session_id] = contrib
        entry["sessions"] = sessions
        entry["updated_at"] = now
    # 淘汰过期条目
    cutoff = now - _PROFILE_EVICT_AGE_DAYS * 86400
    stale = [k for k, e in prefs.items()
             if isinstance(e, dict) and int(e.get("updated_at", now) or now) < cutoff]
    for k in stale:
        prefs.pop(k, None)
    # 超量淘汰最旧
    if len(prefs) > _PROFILE_MAX_PREFS:
        ordered = sorted(prefs.items(), key=lambda kv: int((kv[1].get("updated_at", now)
                                                            if isinstance(kv[1], dict) else now) or now))
        for k, _ in ordered[: len(prefs) - _PROFILE_MAX_PREFS]:
            prefs.pop(k, None)


async def _update_profile_async(username, facts, ontology_ids, session_id: str, mem_cfg: dict, scope: str = ""):
    """回合结束异步调用：把萃取出的用户稳定认知聚合进画像 + 常用本体计数。

    画像 = 历史记忆的「物化视图」：语义偏好来自 LLM 萃取结果（preference/user_fact/goal 三类，
    fact/entity 等知识库数据只留在 L2 会话事实），不再用关键词计数；
    行为维度（常用本体）仍按使用次数统计。
    """
    if not mem_cfg.get("profile_enabled", False):
        return
    ns = _memory_namespace(username, scope)
    if not ns:
        return
    try:
        p = _get_user_profile(ns)
        _aggregate_profile_preferences(p, facts, session_id)
        top_onto = p.get("top_ontologies", {})
        if not isinstance(top_onto, dict):
            top_onto = {}
        for oid in (ontology_ids or []):
            if oid:
                top_onto[str(oid)] = int(top_onto.get(str(oid), 0) or 0) + 1
        p["top_ontologies"] = top_onto
        p["last_active"] = int(time.time())
        _user_profiles[ns] = p
        _persist_user_profile(ns, scope or "")
    except Exception as e:
        logger.warning(f"[记忆] 画像更新失败，跳过: {e}")


async def _post_turn_memory(session_id, username, user_msg, reply, ontology_ids, mem_cfg, model_config, scope: str = ""):
    """回合结束统一异步处理分层记忆：折叠摘要 → 萃取事实 → 聚合画像 → 写入跨会话片段库。

    fire-and-forget 调用；内部各步自带 try/except，任一步失败不影响其它步与主链路。
    画像与 episodic 依赖萃取输出，故串行在萃取之后执行（episodic 写库需 embedding 调用）。
    """
    # 会话若已被删除/清理（delete_session 会 _sessions.pop），跳过本轮记忆写入，
    # 避免「用户删会话」与「异步回写记忆」竞态导致已删会话的记忆残留。
    if session_id and session_id not in _sessions:
        return
    await _rollup_session_async(session_id, mem_cfg, model_config, scope=scope)
    new_facts = await _extract_facts_async(session_id, user_msg, reply, mem_cfg, model_config, username=username, scope=scope)
    await _update_profile_async(username, new_facts, ontology_ids, session_id, mem_cfg, scope=scope)
    await _write_episodic_facts(username, new_facts, session_id, mem_cfg, scope=scope)


# chat-session 回写客户端（单例，避免每轮新建 httpx 连接池）
_chat_session_sync_client: Optional[ServerApiClient] = None


def _get_chat_session_sync_client() -> ServerApiClient:
    global _chat_session_sync_client
    if _chat_session_sync_client is None:
        _chat_session_sync_client = ServerApiClient(get_settings())
    return _chat_session_sync_client


async def _sync_turn_to_chat_session(username, session_id, user_message, reply, turn_id) -> None:
    """把一轮问答回写到 Java 后端 chat-sessions，供 GET /chat-sessions/{id}/messages 读取。

    - 对外 API 调用方用「创建会话返回的 id」作为 session_id 时，历史消息才有归处；
    - 平台前端用 agent 侧 hermes 会话 id（如 2026-11-17-xxxx），后端查不到同名会话会静默跳过；
    - 调用方 await：在流式路径里先落库再关闭 SSE，保证调用方收到 done/EOF 后立刻查历史能读到；
      最长等待 3s，后端不可达等异常只记 debug 日志，不影响主链路与回答内容。
    """
    if not username or not session_id or not reply:
        return
    try:
        ts = now_cn().isoformat()
        await asyncio.wait_for(
            _get_chat_session_sync_client().sync_chat_session_messages(
                session_id, username,
                [
                    {
                        "role": "user",
                        "content": user_message or "",
                        "metadata": {
                            "clientId": f"agent:{turn_id}:user",
                            "timestamp": ts, "status": "done", "source": "agent",
                        },
                    },
                    {
                        "role": "assistant",
                        "content": reply,
                        "metadata": {
                            "clientId": f"agent:{turn_id}:assistant",
                            "timestamp": ts, "status": "done", "source": "agent",
                        },
                    },
                ],
            ),
            timeout=3,
        )
    except Exception as e:  # noqa: BLE001 - 回写失败不影响主链路
        logger.debug(f"[chat-session] 回写会话消息失败（忽略）: {e}")


async def _build_profile_context_block(ns: str) -> str:
    """从画像构建注入块：注入「稳定」认知（user_fact/goal 首次即注入，preference 需改口/频次/跨会话达标 + 30 天滑动窗口）+ 常用本体。"""
    p = _get_user_profile(ns)
    seg = []
    prefs = p.get("preferences") or {}
    now = int(time.time())
    cutoff = now - _PROFILE_INJECT_MAX_AGE_DAYS * 86400
    stable = []
    if isinstance(prefs, dict):
        for key, e in prefs.items():
            if not isinstance(e, dict):
                continue
            if key.split(":", 1)[0] not in ("preference", "user_fact", "goal"):
                continue  # 画像只注入用户稳定认知；fact/entity 等遗留数据即使残留也不注入
            if int(e.get("updated_at", 0) or 0) < cutoff:
                continue  # 滑动窗口：太久没出现的降权不注入
            count = int(e.get("count", 0) or 0)
            sessions = e.get("sessions") or []
            ftype = key.split(":", 1)[0]
            # 改口（存在冲突归档）是强信号：当前值刚被用户明确替换，立即生效注入，
            # 不要求再攒频次/跨会话；改口后的值永远是最新结论，故始终按最新值注入。
            changed_mind = bool(e.get("conflicts") or e.get("conflict"))
            if ftype in ("user_fact", "goal"):
                # 稳定身份/长期目标：出现一次即为有效认知，首次即注入（仍受 30 天滑动窗口约束）
                stable.append((key, e))
            elif changed_mind or count >= _PROFILE_STABLE_MIN_COUNT or len(sessions) >= _PROFILE_STABLE_MIN_SESSIONS:
                # preference：需改口 / 频次≥2 / 跨会话≥2，避免一句随口偏好当长期画像
                stable.append((key, e))
    stable.sort(key=lambda kv: int(kv[1].get("updated_at", 0) or 0), reverse=True)
    for key, e in stable[:_PROFILE_INJECT_MAX_PREFS]:
        subject = key.split(":", 1)[-1]
        seg.append(f"{subject}={e.get('value')}")
    top = p.get("top_ontologies") or {}
    if isinstance(top, dict) and top:
        top_sorted = sorted(top.items(), key=lambda kv: kv[1], reverse=True)[:3]
        resolved = []
        for oid, cnt in top_sorted:
            name = await _resolve_ontology_id_to_name(oid) or oid
            resolved.append(f"{name}({cnt}次)")
        seg.append("常用本体: " + ", ".join(resolved))
    return ("【用户偏好】" + "；".join(seg)) if seg else ""


async def _build_memory_context_block(session_id: str, username, mem_cfg: dict, user_msg: str = "", scope: str = "") -> str:
    """回合开始时构建要注入系统提示词的记忆块（摘要 + 事实 + 画像 + 跨会话相关记忆）。可空。"""
    parts = []
    if mem_cfg.get("summary_enabled", False):
        s = _get_session_summary_text(session_id)
        if s:
            parts.append("【本会话历史摘要】\n" + s)
    if mem_cfg.get("facts_enabled", False):
        facts = _get_session_facts(session_id)
        if facts:
            lines = [f"- [{f.get('type')}] {f.get('subject')}: {f.get('value')}" for f in facts[-20:]]
            parts.append("【本会话已知事实】\n" + "\n".join(lines))
    if mem_cfg.get("profile_enabled", False):
        ns = _memory_namespace(username, scope)
        if ns:
            block = await _build_profile_context_block(ns)
            if block:
                parts.append(block)
    if mem_cfg.get("episodic_enabled", True) and user_msg:
        frags = await _retrieve_episodic(username, user_msg, mem_cfg, scope=scope)
        if frags:
            lines = [f"- [{_FACT_TYPE_LABELS.get(f.get('type'), f.get('type'))}] {f.get('subject')}: {f.get('value')}"
                     for f in frags]
            parts.append("【跨会话相关记忆】\n" + "\n".join(lines))
    return "\n\n".join(parts)


# 正在运行的任务存储：task_id -> { process, cancelled, session_id }
_running_tasks: dict[str, dict] = {}

# ── 任务取消标志 Redis 跨副本（多副本水平扩展：cancel 可路由到任意 pod）────────
# _running_tasks 是进程内存，多副本下 /cancel 请求可能经粘滞失效/重启落到非 owner pod，
# 本地找不到任务就 404。这里把取消标志同步到 Redis，owner pod 的取消检查节流轮询 Redis
# 即可捕捉其它 pod 写入的取消，无需跨 pod HTTP 转发。
_TASK_CANCEL_KEY_PREFIX = "ontomind:task:"
_TASK_CANCEL_TTL = 3600                      # 与 _SESSION_MAX_AGE_SECONDS 对齐，任务结束自动过期
_task_cancel_redis_last_check: dict[str, float] = {}
_TASK_CANCEL_REDIS_POLL_INTERVAL = 0.5      # 节流：最多每 0.5s 轮询一次 Redis


def _task_cancel_key(task_id: str) -> str:
    return f"{_TASK_CANCEL_KEY_PREFIX}{task_id}:cancelled"


def _set_task_cancel_redis(task_id: str, cancelled: bool) -> None:
    """把取消标志写入/清除 Redis（fire-and-forget，失败静默降级为本地）。"""
    try:
        r = _get_session_redis()
        if not r:
            return
        key = _task_cancel_key(task_id)
        if cancelled:
            r.set(key, "1", ex=_TASK_CANCEL_TTL)
        else:
            r.delete(key)
    except Exception:
        pass


def _is_task_cancelled(task_id: str) -> bool:
    """任务是否被取消：本地 _running_tasks 优先，辅以 Redis 跨副本标志（节流轮询）。

    多副本下取消可能由非 owner pod 写入 Redis；本函数在本地未取消时按 0.5s 节流
    轮询 Redis，命中即回写本地，后续检查直接走本地快路径。本 pod 未持有该任务时
    直接返回 False（不碰 Redis）。
    """
    info = _running_tasks.get(task_id)
    if info is None:
        return False
    if info.get("cancelled"):
        return True
    now = time.time()
    if now - _task_cancel_redis_last_check.get(task_id, 0.0) >= _TASK_CANCEL_REDIS_POLL_INTERVAL:
        _task_cancel_redis_last_check[task_id] = now
        try:
            r = _get_session_redis()
            if r and r.get(_task_cancel_key(task_id)):
                info["cancelled"] = True
                return True
        except Exception:
            pass
    return False


def _cleanup_running_task(task_id: str) -> None:
    """任务结束清理：内存登记 + Redis 取消标志 + 节流记录一并清除。"""
    _running_tasks.pop(task_id, None)
    _task_cancel_redis_last_check.pop(task_id, None)
    _set_task_cancel_redis(task_id, False)


# Hermes CLI 可用性缓存（带过期时间，避免首次检测失败后永久缓存）
_hermes_available: Optional[bool] = None
_hermes_available_check_time: float = 0
_HERMES_CACHE_TTL = 60  # 缓存60秒后重新检测

# Hermes CLI 技能名称缓存（用于判断哪些技能是 CLI 认识的）
_cli_skill_names: Optional[set] = None
_cli_skill_names_check_time: float = 0
_CLI_SKILL_CACHE_TTL = 3600  # 缓存1小时后重新检测（技能列表极少变化）


def _is_hermes_available() -> bool:
    """检查 Hermes CLI 是否可用（带缓存，60秒过期）"""
    global _hermes_available, _hermes_available_check_time
    now = time.time()
    if _hermes_available is not None and (now - _hermes_available_check_time) < _HERMES_CACHE_TTL:
        return _hermes_available
    hermes_path = _find_hermes_path()
    _hermes_available = hermes_path is not None
    _hermes_available_check_time = now
    if _hermes_available:
        logger.info(f"Hermes CLI found at: {hermes_path}")
    else:
        logger.warning("Hermes CLI not found in PATH or common locations")
    return _hermes_available


def _get_cli_skill_names(force_refresh: bool = False) -> set:
    """获取 Hermes CLI 认识的技能名称集合（缓存5分钟）

    Hermes CLI 的 `-s` 参数只认 builtin / MCP servers / hub-installed 技能。
    通过网页上传到 ~/.hermes/skills/ 的磁盘技能 CLI 不认识，需要排除。
    """
    global _cli_skill_names, _cli_skill_names_check_time
    now = time.time()
    if not force_refresh and _cli_skill_names is not None and (now - _cli_skill_names_check_time) < _CLI_SKILL_CACHE_TTL:
        return _cli_skill_names

    cli_skills = _fetch_hermes_skills_via_cli()
    _cli_skill_names = {s.name for s in cli_skills}
    _cli_skill_names_check_time = now
    logger.info(f"CLI 技能名称缓存已刷新: {len(_cli_skill_names)} 个技能")
    return _cli_skill_names


def _invalidate_cli_skill_cache():
    """使 CLI 技能缓存失效（上传新技能后调用）"""
    global _cli_skill_names
    _cli_skill_names = None
    try:
        _skill_catalog_cache.clear()
    except Exception:
        pass
    logger.info("CLI 技能名称缓存已失效")


def _resolve_skill_dir_by_identity(skills_dir: str, skill_name: str) -> Optional[str]:
    """按 SKILL.md 内部的 name+version 兜底解析技能目录。

    目录名可能与技能标识（name_v{version}）不一致——典型如浏览器重复下载
    把 zip 重命名为 `xxx (6).zip`，导入时目录名被 sanitize 成 `xxx_v1_0_0__6_`。
    此时按目录名匹配会失败，但 SKILL.md frontmatter 里的 name/version 仍是正确的，
    据此计算真实标识与请求名精确匹配，返回目录路径；无匹配返回 None。
    """
    if not os.path.isdir(skills_dir):
        return None

    req_prefix = re.sub(r'_v\d+[_.]\d+.*$', '', skill_name)

    exact_dir = None
    base_candidates: List[str] = []
    for root, dirs, files in os.walk(skills_dir):
        dirs[:] = [d for d in dirs if not d.startswith('.')]
        if 'SKILL.md' not in files:
            continue
        metadata = _parse_skill_markdown(os.path.join(root, 'SKILL.md'))
        if not metadata or not metadata.get('name'):
            continue
        identity = _compose_skill_identity(metadata)
        if not identity:
            continue
        if identity == skill_name:
            exact_dir = root
            break
        ident_prefix = re.sub(r'_v\d+[_.]\d+.*$', '', identity)
        if ident_prefix == req_prefix:
            base_candidates.append(root)

    if exact_dir:
        return exact_dir
    # 仅当基础名唯一匹配时才返回，避免同名多版本的歧义
    if len(base_candidates) == 1:
        return base_candidates[0]
    return None


def _resolve_skill_dir(skills_dir: str, skill_name: str) -> str:
    """根据技能名称解析技能目录路径

    查找策略（按优先级）：
    1. 直接匹配: skills_dir/{skill_name}/
    2. 目录名前缀匹配: skill_name 为 "name_v1_7_0" 时，也尝试匹配 "name" 目录
    3. 嵌套结构: skills_dir/{category}/{skill_name}/ 或 skills_dir/{category}/{name}/
    4. 目录名本身就是技能名（无子目录，直接包含 SKILL.md）

    安全：技能名必须是单段目录名，禁止 . / .. / 路径分隔符，防止经
    读内容/删除接口穿越到其他用户目录（用户技能隔离的关键一环）。
    """
    if (
        not skill_name
        or skill_name in (".", "..")
        or "/" in skill_name
        or "\\" in skill_name
        or "\x00" in skill_name
    ):
        return os.path.join(skills_dir, "__invalid_skill_name__")

    # 1. 直接匹配
    direct_dir = os.path.join(skills_dir, skill_name)
    if os.path.isdir(direct_dir):
        return direct_dir

    # 2. 目录名前缀匹配：合成名 "product-recommendation-process_v1_7_0" → 尝试 "product-recommendation-process"
    prefix_name = re.sub(r'_v\d+[_.]\d+.*$', '', skill_name)
    if prefix_name != skill_name:
        prefix_dir = os.path.join(skills_dir, prefix_name)
        if os.path.isdir(prefix_dir):
            return prefix_dir

    # 3. 嵌套结构遍历
    if os.path.isdir(skills_dir):
        for category_name in os.listdir(skills_dir):
            if category_name.startswith('.'):
                continue
            category_path = os.path.join(skills_dir, category_name)
            if not os.path.isdir(category_path):
                continue
            # 直接子目录匹配
            nested_dir = os.path.join(category_path, skill_name)
            if os.path.isdir(nested_dir):
                return nested_dir
            # 前缀子目录匹配
            if prefix_name != skill_name:
                nested_prefix_dir = os.path.join(category_path, prefix_name)
                if os.path.isdir(nested_prefix_dir):
                    return nested_prefix_dir
            # category 本身就是技能目录
            if category_name == skill_name or category_name == prefix_name:
                direct_md = os.path.join(category_path, "SKILL.md")
                if os.path.isfile(direct_md):
                    return category_path

    # 5. 兜底：按 SKILL.md 内部 name+version 解析（目录名被浏览器重名下载污染时）
    by_identity = _resolve_skill_dir_by_identity(skills_dir, skill_name)
    if by_identity:
        return by_identity

    # 未找到，返回直接路径（后续操作会检测到不存在）
    return direct_dir


# ── 技能按用户隔离 ───────────────────────────────────────────────────────────
# 默认/内置技能（共享，所有用户可见）仍存 ~/.hermes/skills/ 与旧路径；
# 用户上传技能（隔离）改存 ~/.hermes/user-skills/{username_key}/。username_key 为
# 「可读前缀 + md5 摘要」，防止不同用户名 sanitize 后同名碰撞，且 MinIO 对象键同样按用户分前缀。
_USER_SKILLS_ROOT = os.path.join(os.path.expanduser("~"), ".hermes", "user-skills")
_DEFAULT_SKILLS_DIRS = [
    os.path.expanduser("~/.hermes/skills"),
    os.path.expanduser("~/.local/share/hermes/skills"),
]


def _username_key(username: str) -> str:
    """把用户名转成安全的目录/对象键段：可读前缀 + 前 16 位 md5（防 sanitize 碰撞）。"""
    safe = re.sub(r'[^\w一-鿿\-]', '_', username).strip('_') or 'u'
    digest = hashlib.md5(username.encode('utf-8')).hexdigest()
    return f"{safe}_{digest[:16]}"


def _user_skills_dir(username: Optional[str]) -> Optional[str]:
    """当前用户的技能根目录 ~/.hermes/user-skills/{username_key}；无身份返回 None（回退共享目录）。"""
    if not username:
        return None
    return os.path.join(_USER_SKILLS_ROOT, _username_key(username))


def _skill_persist_key(username: Optional[str], skill_name: str) -> str:
    """MinIO/「非结构化数据管理」登记用的技能标识：用户技能 {username_key}/{name}，默认技能 {name}。"""
    if not username:
        return skill_name
    return f"{_username_key(username)}/{skill_name}"


def _resolve_skill_dir_scoped(username: Optional[str], skill_name: str) -> str:
    """按用户作用域解析技能目录：优先当前用户技能目录，其次默认共享目录。

    未找到时返回默认共享目录下的直接路径（与 _resolve_skill_dir 约定一致，由调用方检测存在性）。
    """
    user_dir = _user_skills_dir(username)
    if user_dir:
        resolved = _resolve_skill_dir(user_dir, skill_name)
        if os.path.isdir(resolved):
            return resolved
    for default_dir in _DEFAULT_SKILLS_DIRS:
        resolved = _resolve_skill_dir(default_dir, skill_name)
        if os.path.isdir(resolved):
            return resolved
    return _resolve_skill_dir(_DEFAULT_SKILLS_DIRS[0], skill_name)


def _has_shared_skill(skill_name: str) -> bool:
    """判断技能名是否命中某个共享技能目录（含 name_v{version} 前缀/身份匹配）。"""
    for default_dir in _DEFAULT_SKILLS_DIRS:
        resolved = _resolve_skill_dir(default_dir, skill_name)
        if os.path.isfile(os.path.join(resolved, "SKILL.md")):
            return True
    return False


def _is_admin_or_operator(auth: Optional[dict]) -> bool:
    """判断当前请求是否管理员/操作员（JWT role 为小写 admin/operator；内部旁路/API Token 无角色）。"""
    role = ((auth or {}).get("role") or "").lower()
    return role in ("admin", "operator")


def _write_owner_marker(user_dir: str, username: str, persist_key: Optional[str] = None) -> None:
    """在用户技能目录写入 .owner 归属标记（记录原始用户名），供管理员合流时识别归属人。

    在 MinIO 上传与「非结构化数据管理」登记之后调用，避免 .owner 被当成技能文件
    登记到 tm_file_upload；若给出 persist_key，则单独把 .owner 对象补传到 MinIO
    （agent-skills/{persist_key}/.owner），使归属标记在容器重建/卷丢失后也能恢复。
    """
    try:
        os.makedirs(user_dir, exist_ok=True)
        owner_path = os.path.join(user_dir, ".owner")
        with open(owner_path, "w", encoding="utf-8") as f:
            f.write(username)
        if persist_key:
            try:
                minio_client.upload_file(
                    owner_path, f"{minio_client.SKILL_PREFIX}/{persist_key}/.owner"
                )
            except Exception as e:  # noqa: BLE001 - 归属标记非致命
                logger.warning(f"持久化用户技能归属标记到 MinIO 失败（非致命）: {e}")
    except OSError as e:
        logger.warning(f"写入用户技能归属标记失败 {user_dir}: {e}")


# ── 待合流候选队列 ───────────────────────────────────────────────────────────
# 用户每次自演进（新建/修改共享技能）时登记一条候选，供管理员在 SOP 编辑器一键合流。
# 本地存 ~/.hermes/merge_candidates.json，镜像到 MinIO agent-config/，容器重建后懒恢复。
_MERGE_CANDIDATES_PATH = os.path.join(os.path.expanduser("~"), ".hermes", "merge_candidates.json")
_MERGE_CANDIDATES_OBJ = f"{minio_client.CONFIG_PREFIX}/merge_candidates.json"


def _load_merge_candidates() -> dict:
    """读取待合流候选（本地缺失时先从 MinIO 懒恢复）。键为 {username_key}/{skill_name}。"""
    if not os.path.isfile(_MERGE_CANDIDATES_PATH):
        try:
            minio_client.download_file(_MERGE_CANDIDATES_OBJ, _MERGE_CANDIDATES_PATH)
        except Exception:
            pass
    try:
        if os.path.isfile(_MERGE_CANDIDATES_PATH):
            with open(_MERGE_CANDIDATES_PATH, "r", encoding="utf-8") as f:
                data = json.load(f)
                return data if isinstance(data, dict) else {}
    except (OSError, ValueError) as e:
        logger.warning(f"读取待合流候选失败: {e}")
    return {}


def _save_merge_candidates(candidates: dict) -> None:
    """保存待合流候选到本地并镜像 MinIO（失败静默降级，候选不丢失主流程）。"""
    try:
        os.makedirs(os.path.dirname(_MERGE_CANDIDATES_PATH), exist_ok=True)
        with open(_MERGE_CANDIDATES_PATH, "w", encoding="utf-8") as f:
            json.dump(candidates, f, ensure_ascii=False, indent=2)
        try:
            minio_client.upload_file(_MERGE_CANDIDATES_PATH, _MERGE_CANDIDATES_OBJ)
        except Exception as e:  # noqa: BLE001 - 镜像非致命
            logger.warning(f"镜像待合流候选到 MinIO 失败（非致命）: {e}")
    except OSError as e:
        logger.warning(f"保存待合流候选失败: {e}")


def _upsert_merge_candidate(skill_name: str, username: str, username_key: str) -> None:
    """登记/刷新一条待合流候选（自演进发生时调用）。"""
    candidates = _load_merge_candidates()
    candidates[f"{username_key}/{skill_name}"] = {
        "skillName": skill_name,
        "usernameKey": username_key,
        "username": username,
        "updatedAt": now_cn().isoformat(timespec="seconds"),
    }
    _save_merge_candidates(candidates)


def _remove_merge_candidate(skill_name: str, username_key: str) -> None:
    """清除某用户的待合流候选（合流完成后调用）。按基础名（去版本后缀）匹配。"""
    candidates = _load_merge_candidates()
    base = re.sub(r"_v\d+[_.]\d+.*$", "", skill_name)
    removed = False
    for key in list(candidates.keys()):
        entry = candidates[key]
        if entry.get("usernameKey") != username_key:
            continue
        if re.sub(r"_v\d+[_.]\d+.*$", "", entry.get("skillName", "")) != base:
            continue
        candidates.pop(key, None)
        removed = True
    if removed:
        _save_merge_candidates(candidates)


def _file_mtime_iso(path: str) -> str:
    """返回文件 mtime 的北京时间 ISO 字符串（不存在/失败返回空串）。"""
    try:
        return fromtimestamp_cn(os.path.getmtime(path)).isoformat(timespec="seconds")
    except OSError:
        return ""


def _read_owner_label(skill_dir: str, username_key: str) -> str:
    """读取用户技能归属人：优先 .owner 标记（精确），回退从目录键反向解析可读前缀。"""
    owner_file = os.path.join(skill_dir, ".owner")
    try:
        if os.path.isfile(owner_file):
            with open(owner_file, "r", encoding="utf-8") as f:
                v = f.read().strip()
                if v:
                    return v
    except OSError:
        pass
    m = re.match(r"^(.*)_[0-9a-f]{16}$", username_key)
    return m.group(1) if m else username_key


def _list_skill_owners(skill_name: str) -> list[dict]:
    """列出某技能的所有用户工作副本归属人，返回 [{usernameKey, username, updatedAt, pending}]。

    扫描 ~/.hermes/user-skills/{username_key}/{name}/SKILL.md，按「目录名 == 技能名
    或去掉 _vX.Y.Z 版本后缀后相等」匹配目标技能，覆盖 name 与 name_v{version} 两种目录形态。
    pending 表示该副本仍在待合流候选队列中（尚未被合流清除）。
    """
    owners: list[dict] = []
    if not os.path.isdir(_USER_SKILLS_ROOT):
        return owners
    candidates = _load_merge_candidates()
    target_base = re.sub(r"_v\d+[_.]\d+.*$", "", skill_name)
    try:
        for key in os.listdir(_USER_SKILLS_ROOT):
            key_dir = os.path.join(_USER_SKILLS_ROOT, key)
            if not os.path.isdir(key_dir):
                continue
            for name in os.listdir(key_dir):
                skill_dir = os.path.join(key_dir, name)
                skill_md = os.path.join(skill_dir, "SKILL.md")
                if not os.path.isdir(skill_dir) or not os.path.isfile(skill_md):
                    continue
                if re.sub(r"_v\d+[_.]\d+.*$", "", name) != target_base:
                    continue
                owners.append({
                    "usernameKey": key,
                    "username": _read_owner_label(skill_dir, key),
                    "updatedAt": _file_mtime_iso(skill_md),
                    "pending": f"{key}/{name}" in candidates,
                })
    except OSError as e:
        logger.warning(f"扫描用户技能归属人失败: {e}")
    return owners


# ── 技能正文/参考文档内联预算 ──────────────────────────────────────────
# 大模型上下文已普遍到 1M token，正常技能正文（最大约 16 万字符）全量注入毫无压力。
# 这里只保留「病理输入防呆」上限：拦截误传的几 MB 级 SKILL.md / references，
# 防止单个异常文件把上下文撑爆。正常技能永不触发，等价于不再截断正文。
_SKILL_BODY_MAX_CHARS = 300_000        # SKILL.md 正文防呆上限（超限截断 + 注明）
_SKILL_REFS_MAX_TOTAL = 20_000         # references 内联总预算（字符）
_SKILL_REFS_MAX_PER_FILE = 10_000      # 单个参考文档内联上限（字符）


def _read_skill_full_body(skill_name: str, username: Optional[str] = None) -> Optional[str]:
    """读取一个技能的完整 SKILL.md 正文内容（去掉 YAML frontmatter）

    返回正文全文，如果技能不存在或读取失败则返回 None。
    """
    skill_dir = _resolve_skill_dir_scoped(username, skill_name)
    skill_md = os.path.join(skill_dir, "SKILL.md")

    if not os.path.isfile(skill_md):
        return None

    try:
        with open(skill_md, 'r', encoding='utf-8') as f:
            content = f.read()

        # 去掉 YAML frontmatter
        if content.startswith('---'):
            parts = content.split('---', 2)
            if len(parts) >= 3:
                return parts[2].strip()
        return content.strip()
    except Exception as e:
        logger.warning(f"读取技能文件失败 {skill_md}: {e}")
        return None


def _read_skill_references(skill_dir: str, max_total: int = _SKILL_REFS_MAX_TOTAL, max_per_file: int = _SKILL_REFS_MAX_PER_FILE) -> str:
    """内联技能 references/ 目录下的 .md 参考文档。

    SKILL.md 常把表格结构/详细步骤放在 references/*.md，模型需 skill_view 现场加载，
    多一次往返。这里把体积可控的参考文档直接内联进系统提示词，省掉该往返。
    按文件逐个截断，超预算整体截断并注明，避免撑爆上下文。
    """
    refs_dir = os.path.join(skill_dir, "references")
    if not os.path.isdir(refs_dir):
        return ""
    try:
        names = sorted(os.listdir(refs_dir))
    except OSError:
        return ""

    chunks = []
    total = 0
    for fname in names:
        if not fname.lower().endswith(".md"):
            continue
        fpath = os.path.join(refs_dir, fname)
        if not os.path.isfile(fpath):
            continue
        if total >= max_total:
            chunks.append("...（其余参考文档超出内联预算，如需可 skill_view 加载）")
            break
        try:
            with open(fpath, "r", encoding="utf-8") as f:
                content = f.read()
        except OSError as e:
            logger.warning(f"读取技能参考文档失败 {fpath}: {e}")
            continue
        if not content.strip():
            continue
        if len(content) > max_per_file:
            content = content[:max_per_file] + "\n... (文档过长已截断)"
        remaining = max_total - total
        if len(content) > remaining:
            content = content[:remaining] + "\n... (超出内联预算已截断)"
        total += len(content)
        chunks.append(f"--- {fname} ---\n{content}")
    return "\n\n".join(chunks)


def _extract_skill_ontology_names(skill_names: List[str], username: Optional[str] = None) -> Optional[List[str]]:
    """从技能 SKILL.md 的 YAML frontmatter 中提取绑定的本体实例名（metadata.hermes.ontology_name）。

    SOP 生成的技能会在 frontmatter 中声明 `ontology_name`（与「关联本体库」一致）。
    这里解析 ontology_name 值，用于用户加载该技能时自动限定查询范围，无需再手动选择本体。

    只有显式声明了绑定本体的技能才会返回名字；普通技能 / 内置技能（如 ontomind-kb）不含
    该声明，返回 None，此时回退到前端手动选择的本体（resolved_ontology_ids）。

    Returns:
        去重后的本体实例名列表；没有任何技能声明绑定则返回 None。
    """
    if not skill_names:
        return None

    bound_names: list = []
    seen: set = set()

    for name in skill_names:
        skill_dir = _resolve_skill_dir_scoped(username, name)
        skill_md = os.path.join(skill_dir, "SKILL.md")
        if not os.path.isfile(skill_md):
            continue
        try:
            with open(skill_md, 'r', encoding='utf-8') as f:
                content = f.read()
        except Exception as e:
            logger.warning(f"读取技能文件失败 {skill_md}: {e}")
            continue
        for line in content.splitlines():
            stripped = line.strip()
            if stripped.startswith("ontology_name:"):
                val = stripped.split(":", 1)[1].strip().strip('"').strip("'")
                # 过滤模板占位符（如示例里的 "your-ontology-name"）
                if not val or "your-ontology" in val:
                    continue
                if val not in seen:
                    seen.add(val)
                    bound_names.append(val)
    return bound_names or None


def _get_disk_skill_context(skill_names: List[str], include_cli_skills: bool = False, username: Optional[str] = None) -> str:
    """读取技能的 SKILL.md，构建系统消息上下文

    默认仅处理 CLI 不认识的磁盘技能（subprocess 路径中 CLI 技能由 `-s` 参数管理）。
    当 include_cli_skills=True 时（Pool 路径），读取全部技能的完整 SKILL.md 正文，
    并以强制指令的形式注入，确保 LLM 必须调用技能。

    Args:
        skill_names: 技能名称列表
        include_cli_skills: 是否包含 CLI 已认识的技能（Pool 路径需要）
        username: 当前用户（按用户作用域解析技能目录；None 表示内部直连回退共享目录）
    """
    if not skill_names:
        return ""

    cli_names = _get_cli_skill_names()
    if include_cli_skills:
        target_skills = list(skill_names)  # 全部技能
    else:
        target_skills = [s for s in skill_names if s not in cli_names]  # 仅磁盘技能

    if not target_skills:
        return ""

    parts = []

    for name in target_skills:
        # ontomind-kb 是内置 MCP 知识库技能（无 SKILL.md，其工具已通过 MCP 配置注入），
        # 不是磁盘技能：跳过 SKILL.md 读取，避免误报「找不到 SKILL.md」并注入误导性回退提示。
        if name == "ontomind-kb":
            continue
        skill_dir = _resolve_skill_dir_scoped(username, name)

        if include_cli_skills:
            # Pool 路径：读取完整 SKILL.md 正文，以强制指令注入
            full_body = _read_skill_full_body(name, username)
            if full_body:
                # 全量注入：1M token 上下文下单技能正文无需截断（最大 ~16 万字符）；
                # 仅对病理级超长文件（几 MB 误传）保留防呆截断，防止单个文件撑爆上下文。
                body_text = full_body
                if len(full_body) > _SKILL_BODY_MAX_CHARS:
                    body_text = full_body[:_SKILL_BODY_MAX_CHARS] + "\n\n... (技能文档异常过长已截断，请用 skill_view 查看完整内容)"

                # 内联技能 references/*.md 参考文档，省掉模型 skill_view 现场加载的往返
                refs_text = _read_skill_references(skill_dir)
                refs_block = ""
                if refs_text:
                    refs_block = (
                        f"\n--- 技能参考文档（已内联）---\n"
                        f"{refs_text}\n"
                    )

                parts.append(
                    f"### 技能: {name}\n"
                    f"技能目录: {skill_dir}\n"
                    f"--- 技能指令开始 ---\n"
                    f"{body_text}\n"
                    f"{refs_block}"
                    f"--- 技能指令结束 ---\n"
                    f"★ 你必须按照上述技能指令执行，在技能要求的步骤完成之前，不得跳过技能直接回答用户问题。\n"
                    f"★ 本技能（{name}）的正文与 references 参考文档已内联在上方（未内联部分下方会显式标注），"
                    f"直接按内联内容执行；正文里的「load with read_file / skill_view 读全文」之类的提示可忽略。"
                )
            else:
                # 回退：找不到 SKILL.md，只注入技能名和提示
                logger.warning(f"找不到技能 {name} 的 SKILL.md，仅注入技能名提示")
                parts.append(
                    f"### 技能: {name}\n"
                    f"★ 用户要求使用此技能，请在技能目录 {skill_dir} 中查找可用脚本并执行。"
                )
        else:
            # Subprocess 路径：只注入描述摘要（CLI 技能由 -s 管理）
            skill_md = os.path.join(skill_dir, "SKILL.md")
            if os.path.isfile(skill_md):
                parsed = _parse_skill_markdown(skill_md)
                if parsed:
                    desc = parsed.get("description", "")
                    if desc:
                        parts.append(
                            f"## 可用技能: {name}\n"
                            f"描述: {desc}\n"
                            f"技能目录: {skill_dir}\n"
                            f"使用终端执行该技能目录下的脚本即可调用。"
                        )

    if parts:
        if include_cli_skills:
            # Pool 路径：使用强制性系统指令前缀
            header = (
                "\n\n"
                "══════════════════════════════════════════════════════\n"
                "★★★ 系统指令：以下技能是用户明确选择并必须使用的 ★★★\n"
                "你必须在回答用户问题之前，严格按照技能指令执行。\n"
                "禁止跳过技能直接回答、禁止用模型自身知识替代技能执行。\n"
                "技能的「核心动作」（SOP 的 THEN/输出步骤，如「求和并输出总成绩」）是必须达成的最终结果："
                "只要用户请求落在该技能主题范围内（措辞与触发条件原话不完全一致也视为触发，例如用「汇总/统计/列举/看看成绩」代替「求和」），"
                "就必须执行核心动作并给出结果，而不是只罗列原始数据后反问用户是否要执行核心动作。\n"
                "如果技能需要调用终端执行脚本，你必须调用终端执行。\n"
                "如果技能需要调用 MCP 工具，你必须先调用 MCP 工具。\n"
                "══════════════════════════════════════════════════════\n"
                + "\n\n".join(parts)
            )
        else:
            header = "\n\n" + "\n\n".join(parts)
        return header

    return ""


class HermesChatRequest(BaseModel):
    message: str
    session_id: Optional[str] = None
    """可选：传入上一次返回的 session_id 以恢复上下文"""
    skills: Optional[List[str]] = None
    """可选：要加载的技能列表"""
    ontology_names: Optional[List[str]] = None
    """可选：本体实例名列表（对外 API 用「实例名」或「租户名 / 实例名」，自动映射为本体实例 ID）"""
    ontology_ids: Optional[List[str]] = None
    """可选（兼容旧字段/前端内部）：本体ID列表"""
    model: Optional[str] = None
    """可选：模型名（如 deepseek-chat），从平台模型管理中选择"""
    scope: Optional[str] = None
    """可选：记忆隔离命名空间（watch=主动值守 / modeling=交互式本体建模；空=本体智能体，保持旧版画像 key）"""
    datasource_names: Optional[List[str]] = None
    """可选：本会话勾选的数据库（数据源名称）列表；空列表=显式不查库，None=不收口（旧行为）"""
    datasource_ids: Optional[List[str]] = None
    """可选：本会话勾选的数据库（数据源 ID）列表；优先于 datasource_names 做精确匹配（名字可重名/改名，ID 稳定）"""
    mcp_server_names: Optional[List[str]] = None
    """可选：本会话勾选的外部 MCP 服务名称列表；空列表=不挂载任何外部 MCP，None=挂载全部（旧行为）"""


class HermesChatResponse(BaseModel):
    reply: str
    session_id: str
    cached: bool = False
    """结果缓存命中（同「技能+问题」短 TTL 内复用上次回答，未重新执行）"""


class HermesSkill(BaseModel):
    name: str
    category: str
    source: str
    description: Optional[str] = None
    updated_at: Optional[str] = None  # 磁盘技能的 SKILL.md 修改时间（北京时间 ISO），用于「最新上传优先」排序


def parse_skills_from_message(message: str) -> tuple[str, List[str]]:
    """从消息中解析技能调用

    支持格式：
    - 使用【xxx】技能：
    - 使用【xxx,yyy】技能：

    返回：(清理后的消息, 技能列表)
    """
    # 匹配 "使用【xxx】技能：" 格式
    pattern = r'使用【([^】]+)】技能[：:]'
    match = re.search(pattern, message)

    if match:
        skills_str = match.group(1)
        # 支持逗号分隔的多个技能
        skills = [s.strip() for s in skills_str.split(',') if s.strip()]
        # 移除技能标记行
        cleaned_message = re.sub(pattern, '', message, count=1).strip()
        return cleaned_message, skills

    return message, []


def _tool_name_is(te, tool_name: str) -> bool:
    """判断单个工具事件是否为指定工具（MCP 工具名已拆去 mcp__server__ 前缀）。"""
    name = (te or {}).get("name", "") or ""
    return name == tool_name or name.endswith("__" + tool_name)


def _tool_events_contain(tool_events, tool_name: str) -> bool:
    """判断本轮工具事件里是否出现过指定工具（MCP 工具名已拆去 mcp__server__ 前缀）。"""
    return any(_tool_name_is(te, tool_name) for te in (tool_events or []))


_REST_DELETE_RESPONSE_MARKER = "removedTriples"


def _tool_events_deleted_rule_via_rest(tool_events) -> bool:
    """判断本轮是否通过 REST/终端直连删除了 SWRL 规则（而非 MCP delete_swrl_rule 工具）。

    ontomind-kb-ops 等旧技能会引导智能体用 curl 直连 POST .../delete-swrl-rule 删除规则，
    此时后端 MCP 不会上报 DELETE 决策。delete-swrl-rule 端点响应必含 removedTriples 字段，
    以此作为「确实执行了删除」的精确判据（api-docs 只列路径、不含该字段，不会误判）。"""
    return any(_REST_DELETE_RESPONSE_MARKER in str((te or {}).get("output_context") or "")
               for te in (tool_events or []))


def _report_hermes_decision(
    instance_ids: Optional[List[str]],
    skills: List[str],
    user_message: str,
    reply: str,
    duration_ms: int = 0,
    actor_id: Optional[str] = None,
    task_id: Optional[str] = None,
    model: Optional[str] = None,
    provider: Optional[str] = None,
    tool_events: Optional[List[dict]] = None,
):
    """决策埋点：记录本体智能体（Hermes）对话（任务流程的根决策）。

    - 选中 SOP 生成的 Skill（非内置 ontomind-kb）→ ACTION（SOP 执行）
    - 删除规则（MCP delete_swrl_rule 或 REST 直连 delete-swrl-rule）→ DELETE
    - 普通问答（仅内置 ontomind-kb / 无技能）→ QUERY
    fire-and-forget，失败静默吞掉，绝不阻塞对话主链路。
    作用域与「决策审计」一致：绑定了本体实例库的对话记录实例库；未绑定的对话同样记录，instanceId 为空。
    task_id：一次智能体运行 = 一个 task；根决策与各步骤决策共享同一 task_id。

    知识写入（本轮调用了 knowledge_update 工具）或删除规则（delete_swrl_rule）时跳过根决策：
    这两类写操作已由后端 MCP 工具（McpToolService.recordKnowledgeDecision /
    recordSwrlRuleDeleteDecision）上报为 INSERT/UPDATE/DELETE 决策，含 facts/ruleIri/outcome 等更完整信息，
    此处再报 QUERY 会与它重复（一次写入/删除出现「问答 + 知识新增/删除」两条记录）。
    若删除走 REST/终端直连（旧技能引导的 curl POST .../delete-swrl-rule），后端不会上报 DELETE，
    此处按 output_context 里的 removedTriples 响应把根决策判为 DELETE，避免显示成「问答」。
    """
    if _tool_events_contain(tool_events, "knowledge_update") or _tool_events_contain(tool_events, "delete_swrl_rule"):
        return
    sop_skills = [s for s in (skills or []) if s and s != "ontomind-kb"]
    if _tool_events_deleted_rule_via_rest(tool_events):
        decision_type = "DELETE"
    elif sop_skills:
        decision_type = "ACTION"
    else:
        decision_type = "QUERY"

    async def _do():
        try:
            settings = get_settings()
            client = ServerApiClient(settings)
            try:
                instance_id = instance_ids[0] if instance_ids else None
                instance_graph_uri = None
                tenant_id = None
                instance_name = None
                if instance_id:
                    try:
                        inst = await client.get_instance(instance_id)
                        instance_graph_uri = inst.get("graphUri") or inst.get("instanceGraphUri")
                        tenant_id = inst.get("tenantId")
                        instance_name = inst.get("name")
                    except Exception as e:
                        logger.debug(f"[Decision] 解析实例元数据失败（忽略）: {e}")

                # ACTION：把 Skill 记作 Activity；绑定的实例库记作目标 Entity
                entities = []
                if decision_type == "ACTION":
                    entities = [
                        {
                            "provEntityUri": f"skill:{s}",
                            "entityType": "ACTIVITY",
                            "label": f"技能:{s}",
                            "iri": f"skill:{s}",
                        }
                        for s in sop_skills
                    ]
                if instance_graph_uri:
                    entities.append({
                        "provEntityUri": instance_graph_uri,
                        "entityType": "INSTANCE",
                        "label": instance_name or instance_id,
                        "iri": instance_graph_uri,
                    })

                if decision_type == "DELETE":
                    scenario = {"instruction": user_message}
                elif decision_type == "ACTION":
                    scenario = {"skills": sop_skills, "message": user_message}
                else:
                    scenario = {"question": user_message}
                payload = {
                    "instanceId": instance_id,
                    "type": decision_type,
                    "scenario": scenario,
                    "reasoning": {"executor": "hermes-agent", "ontologyIds": (instance_ids or [])[:3]},
                    "outcome": {
                        "status": "success" if reply else "empty",
                        "answer": reply or "",
                    },
                    "confidence": 1.0 if reply else 0.5,
                    "actorType": "user" if actor_id else "agent",
                    "actorId": actor_id or "hermes",
                    "durationMs": duration_ms,
                    "entities": entities,
                }
                if task_id:
                    payload["taskId"] = task_id
                if model:
                    payload["model"] = model
                if provider:
                    payload["provider"] = provider
                if instance_graph_uri:
                    payload["instanceGraphUri"] = instance_graph_uri
                if tenant_id:
                    payload["tenantId"] = tenant_id
                await client.post_decision(payload)
            finally:
                await client.close()
        except Exception as e:
            logger.debug(f"[Decision] {decision_type} 决策上报失败（忽略）: {e}")

    try:
        asyncio.create_task(_do())
    except Exception as e:
        logger.debug(f"[Decision] {decision_type} 决策上报任务创建失败（忽略）: {e}")


# 工具事件/决策审计/trace 截断上限（字符，默认 50000）。二者为模块级变量：运行时由
# _resolve_agent_memory_config 从系统配置 agent.chat/dots.tool-trace-max-chars 覆盖（60s 缓存生效），
# 故 _truncate_decision_text 等须运行时读取、勿用默认参数绑定。三处展示口径须同源一致。
_DECISION_TEXT_LIMIT = 50000  # 决策审计工具步骤 input/output 上限；「结果输出」已不截断
_TRACE_DETAIL_MAX_CHARS = 50000  # 「查看流程」trace input_data/output_data 详情上限
# 熔断前连续无响应次数（默认 1）：供同步 CLI 路径（_get_hermes_env → Hermes 子进程）注入
# HERMES_STREAM_STALE_GIVEUP 使用；运行时由 _resolve_agent_memory_config 从
# agent.chat.stale-giveup-attempts 覆盖（与进程池桥路径同源）。
_STALE_GIVEUP_ATTEMPTS = 1


def _truncate_decision_text(text, limit: Optional[int] = None):
    """截断决策审计里的 input/output 全文，避免单个 JSON payload 到几十 KB。

    limit 缺省时运行时读取模块级 _DECISION_TEXT_LIMIT（由 _resolve_agent_memory_config 从
    系统配置 agent.chat/dots.tool-trace-max-chars 覆盖），故不能用默认参数绑定常量值。
    """
    if limit is None:
        limit = _DECISION_TEXT_LIMIT
    if isinstance(text, str) and len(text) > limit:
        return text[:limit] + "…(截断)"
    return text


def _report_step_decisions(
    instance_ids: Optional[List[str]],
    task_id: str,
    tool_events: List[dict],
    actor_id: Optional[str] = None,
    question: str = "",
    final_answer: str = "",
    phase_timing: Optional[dict] = None,
    model: Optional[str] = None,
    provider: Optional[str] = None,
    datasource_names: Optional[List[str]] = None,
    mcp_server_names: Optional[List[str]] = None,
    datasource_ids: Optional[List[str]] = None,
    session_token: Optional[str] = None,
):
    """步骤决策埋点：把一次智能体运行内的「意图识别与任务规划 → 各轮工具调用 → 各轮中间 LLM → 结果输出」逐条记为「TOOL」步骤决策。

    tool_events 元素来自 Hermes Bridge 的 tool_start/tool_end 回调，含
    name / server / input_context / output_context / _start_time / _end_time /
    _round（触发本工具的 LLM 轮次，用于按轮交错排序）/ _duration_ms（子进程兜底路径的预计算耗时）。
    fire-and-forget，失败静默吞掉，绝不阻塞对话主链路。未绑定本体实例时 instanceId 为空，仍记录步骤。
    """
    if not task_id:
        return

    async def _do():
        try:
            settings = get_settings()
            client = ServerApiClient(settings)
            try:
                instance_id = instance_ids[0] if instance_ids else None
                instance_graph_uri = None
                tenant_id = None
                if instance_id:
                    try:
                        inst = await client.get_instance(instance_id)
                        instance_graph_uri = inst.get("graphUri") or inst.get("instanceGraphUri")
                        tenant_id = inst.get("tenantId")
                    except Exception as e:
                        logger.debug(f"[Decision] 解析实例元数据失败（忽略）: {e}")

                planning_ms = (phase_timing or {}).get("planning_ms")
                result_ms = (phase_timing or {}).get("result_ms")
                # 选择摘要（本体库/数据库/外部 MCP）——与 trace「会话准备」同源，供「查看流程」定位切错库
                selection_summary = await _build_selection_summary(
                    instance_ids, datasource_names, mcp_server_names,
                    datasource_ids=datasource_ids, username=actor_id, session_token=session_token,
                )
                selection_compact = selection_summary.replace("\n", "；")

                def _tool_step(te: dict) -> dict:
                    name = te.get("name", "unknown")
                    duration_ms = int(te.get("_duration_ms", 0) or 0)
                    start = te.get("_start_time")
                    end = te.get("_end_time")
                    if start and end:
                        duration_ms = int((end - start).total_seconds() * 1000)
                    return {
                        "toolName": name,
                        "server": te.get("server"),
                        "input": te.get("input_context", ""),
                        "output": te.get("output_context", ""),
                        "durationMs": duration_ms,
                    }

                def _llm_step(lr: dict, triggered: list, prev_triggered: list) -> dict:
                    round_no = lr.get("round")
                    if triggered:
                        labels = list(dict.fromkeys(_tool_cn_label(t.get("name", "unknown")) for t in triggered))
                        output = f"触发 {len(labels)} 个工具：{'、'.join(labels)}"
                    else:
                        output = "本轮无工具调用"
                    if prev_triggered:
                        input_summary = f"综合第 {round_no - 1} 轮 {len(prev_triggered)} 个工具结果"
                    else:
                        input_summary = ""
                    return {
                        "toolName": f"LLM 第 {round_no} 轮",
                        "server": None,
                        "input": input_summary,
                        "output": output,
                        "durationMs": lr.get("duration_ms", 0),
                    }

                # 组装步骤序列：会话准备 → 意图识别与任务规划（第 1 轮）→ 各轮工具 → 各轮中间 LLM → 结果输出。
                # 工具与中间轮 LLM 按真实 round 交错，而非把所有 LLM 轮整体堆到工具之后。
                llm_rounds = [lr for lr in (phase_timing or {}).get("llm_rounds", [])
                              if isinstance(lr, dict) and lr.get("round") is not None]
                llm_round_by_no = {lr.get("round"): lr for lr in llm_rounds}

                tools_by_round: dict = {}
                unrouted_tools: list = []
                # 知识写入工具（knowledge_update）与删除规则（delete_swrl_rule）已由后端 MCP 工具
                # 上报为 INSERT/UPDATE/DELETE 根决策（含 facts/ruleIri/outcome），此处从步骤序列中剔除，
                # 避免与根决策重复（一次写入/删除出现「根：知识新增/删除 + 步：知识写入/删除」两条）。
                step_tool_events = [te for te in tool_events
                                    if not _tool_name_is(te, "knowledge_update")
                                    and not _tool_name_is(te, "delete_swrl_rule")]
                for te in step_tool_events:
                    r = te.get("_round")
                    if r is None:
                        unrouted_tools.append(te)
                    else:
                        tools_by_round.setdefault(r, []).append(te)

                round_nos = set(tools_by_round.keys()) | set(llm_round_by_no.keys())
                max_round = max(round_nos) if round_nos else 1

                # 答案轮 = 最高轮次的 LLM 且未触发任何工具（第 1 轮是「意图识别与任务规划」单独步骤，
                # 从第 2 轮起才由 _llm_step 发出）。答案轮不再单独发一条「LLM 第 N 轮 · 本轮无工具调用」，
                # 否则与「结果输出」冗余；其「综合上一轮工具结果」上下文折叠进结果输出的 input。
                answer_round_no = max(llm_round_by_no.keys()) if llm_round_by_no else None
                answer_is_leaf = (
                    answer_round_no is not None
                    and answer_round_no >= 2
                    and not tools_by_round.get(answer_round_no)
                )
                answer_input = ""
                if answer_is_leaf:
                    _answer_prev = tools_by_round.get(answer_round_no - 1, [])
                    if _answer_prev:
                        answer_input = f"综合第 {answer_round_no - 1} 轮 {len(_answer_prev)} 个工具结果"

                steps = [
                    {
                        "toolName": "会话准备",
                        "server": None,
                        "input": "",
                        "output": "智能体已就绪 ｜ " + selection_compact,
                        "durationMs": (phase_timing or {}).get("init_ms", 0),
                    },
                    {
                        "toolName": "意图识别与任务规划",
                        "server": None,
                        "input": question,
                        "output": "",
                        "durationMs": planning_ms,
                    },
                ]
                # 无 _round 的工具（旧路径 / 子进程兜底）按原顺序紧跟规划之后
                steps.extend(_tool_step(te) for te in unrouted_tools)
                for r in range(1, max_round + 1):
                    steps.extend(_tool_step(te) for te in tools_by_round.get(r, []))
                    nxt = llm_round_by_no.get(r + 1)
                    if nxt is not None and not (answer_is_leaf and nxt.get("round") == answer_round_no):
                        steps.append(_llm_step(nxt, tools_by_round.get(r + 1, []), tools_by_round.get(r, [])))
                steps.append({
                    "toolName": "结果输出",
                    "server": None,
                    "input": answer_input,
                    "output": final_answer,
                    "durationMs": result_ms,
                })

                payloads = []
                for idx, s in enumerate(steps):
                    # 「结果输出」步骤的 output 是最终完整回答，决策审计需展示全文，
                    # 后端 outcome 列为 TEXT 无长度限制，故不截断；其余工具步骤的
                    # input/output 已在 bridge 侧截到 500 字符，此处仅保留护栏。
                    is_final_output = s["toolName"] == "结果输出"
                    input_text = s["input"] if is_final_output else _truncate_decision_text(s["input"])
                    output_text = s["output"] if is_final_output else _truncate_decision_text(s["output"])
                    payload = {
                        "instanceId": instance_id,
                        "type": "TOOL",
                        "toolName": s["toolName"],
                        "taskId": task_id,
                        "stepIndex": idx,
                        "scenario": {
                            "tool": s["toolName"],
                            "server": s["server"],
                            "input": input_text,
                        },
                        "reasoning": {"executor": "hermes-agent"},
                        "outcome": {
                            "output": output_text,
                        },
                        "confidence": 1.0,
                        "actorType": "user" if actor_id else "agent",
                        "actorId": actor_id or "hermes",
                        "durationMs": s["durationMs"],
                    }
                    if model:
                        payload["model"] = model
                    if provider:
                        payload["provider"] = provider
                    if instance_graph_uri:
                        payload["instanceGraphUri"] = instance_graph_uri
                    if tenant_id:
                        payload["tenantId"] = tenant_id
                    payloads.append(payload)
                # 并发上报（单条失败不影响其余）。stepIndex 已固化在 payload 里，
                # 后端按 stepIndex 排序还原执行顺序，createdAt 仅作兜底，不再依赖并发写入顺序。
                await asyncio.gather(
                    *(client.post_decision(p) for p in payloads),
                    return_exceptions=True,
                )
            finally:
                await client.close()
        except Exception as e:
            logger.debug(f"[Decision] 步骤决策上报失败（忽略）: {e}")

    try:
        asyncio.create_task(_do())
    except Exception as e:
        logger.debug(f"[Decision] 步骤决策上报任务创建失败（忽略）: {e}")


def _run_hermes_sync(cmd: list[str], timeout: int | None = None, ontology_ids: Optional[List[str]] = None, model_config: Optional[dict] = None, external_servers: Optional[list[dict]] = None, disabled_toolsets: Optional[list] = None, max_iterations: Optional[int] = None, disabled_skills: Optional[list] = None, task_id: Optional[str] = None, kb_enabled: bool = True, username: Optional[str] = None, session_token: Optional[str] = None) -> tuple[str, str, int]:
    """同步调用 Hermes CLI

    Args:
        cmd: Hermes CLI 命令
        timeout: 超时时间（秒），None 时回退硬编码兜底 _HERMES_TIMEOUT_DEFAULT
        ontology_ids: 可选的本体ID列表，用于知识库查询技能
        model_config: 可选的模型配置（api_key, api_base, model 等）
        disabled_toolsets: 可选的禁用工具集列表（源自系统配置 agent.hermes.enabled-toolsets 的补集），None 时回退默认列表
        disabled_skills: 可选的禁用默认技能名单（源自系统配置 agent.hermes.disabled-skills），None 时回退空（全部启用）
    """
    if timeout is None:
        timeout = _HERMES_TIMEOUT_DEFAULT
    hermes_path = _find_hermes_path()
    if not hermes_path:
        raise RuntimeError("未找到 Hermes CLI，请确认已安装并添加到 PATH")

    # 使用找到的完整路径替换 cmd[0]（确保使用正确的 hermes 二进制文件）
    if cmd and cmd[0] == "hermes":
        cmd = [hermes_path] + cmd[1:]

    # 为子进程准备一次性独立配置目录（含 per-request 身份 header），消除全局 config.yaml 并发覆盖
    bridge_dir = _prepare_subprocess_config(model_config, external_servers, kb_enabled,
                                            disabled_toolsets, max_iterations, disabled_skills,
                                            task_id, username, session_token)

    try:
        # 获取环境变量配置，并指向独立 HERMES_HOME
        env = _get_hermes_env(ontology_ids, model_config, username, session_token)
        env["HERMES_HOME"] = bridge_dir

        # 设置工作目录
        home_dir = os.path.expanduser("~")
        work_dir = home_dir if os.path.isdir(home_dir) else "/tmp"

        logger.info(f"Hermes CLI 执行: cmd={' '.join(cmd)}, cwd={work_dir}")

        result = subprocess.run(
            cmd,
            capture_output=True,
            timeout=timeout,
            env=env,
            cwd=work_dir,
        )

        stdout = result.stdout.decode('utf-8', errors='replace').strip() if result.stdout else ''
        stderr = result.stderr.decode('utf-8', errors='replace').strip() if result.stderr else ''
        returncode = result.returncode

        logger.info(f"Hermes CLI 结果: returncode={returncode}, stdout_len={len(stdout)}, stderr_len={len(stderr)}")

        # 始终将 stderr 写入调试文件（便于排查 Hermes 初始化耗时等问题）
        if stderr:
            logger.warning(f"Hermes CLI stderr: {stderr[:500]}")
        try:
            debug_path = os.path.join(os.path.dirname(__file__), '..', '..', 'hermes_stderr_debug.txt')
            with open(debug_path, 'w', encoding='utf-8') as f:
                f.write(f"TIMESTAMP: {now_cn().isoformat()}\n")
                f.write(f"CMD: {' '.join(cmd)}\nRC: {returncode}\n")
                f.write(f"STDERR ({len(stderr)} chars):\n{stderr}\n\n")
                f.write(f"STDOUT ({len(stdout)} chars):\n{stdout[:5000]}\n")
        except Exception:
            pass

        return stdout, stderr, returncode

    except subprocess.TimeoutExpired as e:
        # 超时时捕获部分输出，定位卡在 MCP 工具调用还是 LLM API（否则 stderr 随异常丢失）
        partial_stdout = (e.stdout or b"").decode("utf-8", errors="replace").strip()
        partial_stderr = (e.stderr or b"").decode("utf-8", errors="replace").strip()
        logger.error(
            f"Hermes CLI 超时: {timeout}s, "
            f"partial_stdout={partial_stdout[:500] if partial_stdout else '(空)'}, "
            f"partial_stderr={partial_stderr[-500:] if partial_stderr else '(空)'}"
        )
        raise RuntimeError(f"Hermes 调用超时（{timeout}秒）")
    except Exception as e:
        logger.error(f"subprocess.run 异常: {e}")
        raise
    finally:
        _cleanup_subprocess_config(bridge_dir)


def _run_hermes_streaming(task_id: str, cmd: list[str], ontology_ids: Optional[List[str]] = None, model_config: Optional[dict] = None, external_servers: Optional[list[dict]] = None, disabled_toolsets: Optional[list] = None, max_iterations: Optional[int] = None, disabled_skills: Optional[list] = None, kb_enabled: bool = True, username: Optional[str] = None, session_token: Optional[str] = None) -> subprocess.Popen:
    """启动 Hermes CLI 进程用于流式输出

    流式执行的总超时由 _stream_hermes_output 的 timeout 参数控制（默认读系统配置）。

    Args:
        task_id: 任务ID
        cmd: Hermes CLI 命令
        ontology_ids: 可选的本体ID列表，用于知识库查询技能
        model_config: 可选的模型配置（api_key, api_base, model 等）
        disabled_toolsets: 可选的禁用工具集列表（源自系统配置 agent.hermes.enabled-toolsets 的补集），None 时回退默认列表
        disabled_skills: 可选的禁用默认技能名单（源自系统配置 agent.hermes.disabled-skills），None 时回退空（全部启用）
    """
    hermes_path = _find_hermes_path()
    if not hermes_path:
        raise RuntimeError("未找到 Hermes CLI，请确认已安装并添加到 PATH")

    # 使用找到的完整路径替换 cmd[0]
    if cmd and cmd[0] == "hermes":
        cmd = [hermes_path] + cmd[1:]

    # 为子进程准备一次性独立配置目录（含 per-request 身份 header），消除全局 config.yaml 并发覆盖
    bridge_dir = _prepare_subprocess_config(model_config, external_servers, kb_enabled,
                                            disabled_toolsets, max_iterations, disabled_skills,
                                            task_id, username, session_token)

    try:
        # 获取环境变量配置，并指向独立 HERMES_HOME
        env = _get_hermes_env(ontology_ids, model_config, username, session_token)
        env["HERMES_HOME"] = bridge_dir
        work_dir = os.path.expanduser("~")

        logger.info(f"Hermes CLI 流式执行: task_id={task_id}, cmd={' '.join(cmd)}, ontology_ids={ontology_ids}, model={model_config.get('model') if model_config else 'default'}")

        # 使用 Popen 进行流式输出
        # start_new_session=True 让 Hermes 进程成为新进程组的组长，
        # 清理时可以用 os.killpg 终止整个进程组（含 MCP client 等子进程），
        # 避免 Hermes 父进程被 terminate 后 MCP client 孤儿进程继续发 ping
        process = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            env=env,
            cwd=work_dir,
            text=True,
            encoding='utf-8',
            errors='replace',
            start_new_session=True,
        )
    except Exception:
        # 环境构建或 Popen 失败时清理已建目录，避免泄漏（启动清空 bridges/ 仅是兜底）
        _cleanup_subprocess_config(bridge_dir)
        raise
    # 把一次性配置目录挂到进程对象上，供 _stream_hermes_output 在进程结束后清理
    process._ontomind_bridge_dir = bridge_dir

    return process


def _parse_tool_call_line(line: str) -> Optional[dict]:
    """解析 Hermes 工具调用输出行，返回 trace 事件或 None

    Hermes 非静默模式下的工具调用输出格式：
    ┊ 🔍 search    xxx  1.2s
    ┊ 💻 $         command  0.5s
    ┊ ⚡ toolname  preview  3.0s
    ┊ 📄 fetch     domain  2.1s

    也可以匹配带 error 标记的：
    ┊ 💻 $         command  0.2s [error]

    以及 "preparing" 等中间状态行：
    ┊ 💻 preparing terminal…
    """
    # 去除 ANSI 转义码
    clean_line = re.sub(r'\x1b\[[0-9;]*[mGKHJf]', '', line).strip()

    # 匹配工具完成行格式: ┊ <emoji> <verb> <detail> <duration> [error]
    # 也匹配不带 emoji 的格式
    tool_done_pattern = re.compile(
        r'^[┊│|]\s*'
        r'(?:[\U0001F300-\U0001F9FF\u2600-\u26FF\u2700-\u27BF⚡🔧🔍📄💻🧠🕸️📨⏰🧪🐍🔀👁️🔊🌐📁✏️🎯📝💾🤖💬📦🛠️🧰🗂️📊🖼️]\s*)?'
        r'(\S+)\s+'                # verb (e.g., $, search, exec, preparing)
        r'(.*?)\s*'
        r'(\d+\.?\d*s)'           # duration (e.g., 1.2s)
        r'(\s+\[error\])?'        # optional error marker
        r'$'
    )

    m = tool_done_pattern.match(clean_line)
    if m:
        verb = m.group(1)
        detail = m.group(2).strip()
        duration_str = m.group(3)
        is_error = bool(m.group(4))

        # 去掉 detail 末尾的时长和错误标记（可能残留）
        detail = re.sub(r'\s+\d+\.?\d*s\s*(\[error\])?\s*$', '', detail).strip()

        category, event_type = _map_tool_to_category(verb, detail)
        duration_ms = int(float(duration_str.rstrip('s')) * 1000) if duration_str else None

        return {
            "event_id": f"trace_{uuid.uuid4().hex[:8]}",
            "event_type": event_type,
            "timestamp": now_cn().isoformat(),
            "parent_id": None,
            "depth": 0,
            "name": verb[:50],
            "status": "failed" if is_error else "success",
            "message": detail[:200] if detail else None,
            "input_data": detail[:_TRACE_DETAIL_MAX_CHARS] if detail else None,
            "duration_ms": duration_ms,
            "category": category,
            "collapsible": True,
            "collapsed": True,
        }

    # 匹配工具开始/准备行格式: ┊ <emoji> preparing xxx… (无时长)
    tool_start_pattern = re.compile(
        r'^[┊│|]\s*'
        r'(?:[\U0001F300-\U0001F9FF\u2600-\u26FF\u2700-\u27BF⚡🔧🔍📄💻🧠🕸️📨⏰🧪🐍🔀👁️🔊🌐📁✏️🎯📝💾🤖💬📦🛠️🧰🗂️📊🖼️]\s*)?'
        r'(\S+)\s+'
        r'(.+?)\s*…\s*$'          # 以 … 结尾表示进行中
    )

    m2 = tool_start_pattern.match(clean_line)
    if m2:
        verb = m2.group(1)
        detail = m2.group(2).strip()
        category, event_type = _map_tool_to_category(verb, detail)

        return {
            "event_id": f"trace_{uuid.uuid4().hex[:8]}",
            "event_type": event_type.replace("_end", "_start"),
            "timestamp": now_cn().isoformat(),
            "parent_id": None,
            "depth": 0,
            "name": verb[:50],
            "status": "running",
            "message": detail[:200] if detail else None,
            "input_data": detail[:_TRACE_DETAIL_MAX_CHARS] if detail else None,
            "category": category,
            "collapsible": True,
            "collapsed": True,
        }

    return None


def _map_tool_to_category(verb: str, detail: str) -> tuple:
    """将工具动词映射到 trace 类别和事件类型"""
    verb_lower = verb.lower()
    detail_lower = detail.lower()

    # MCP 工具调用
    if 'mcp' in verb_lower or 'mcp' in detail_lower or 'ontomind' in detail_lower:
        return "mcp", "trace_mcp_end"

    # Skill 调用
    if verb_lower in ('skill', 'use') or 'skill' in detail_lower:
        return "skill", "trace_skill_end"

    # LLM 调用
    if verb_lower in ('think', 'reason', 'llm', 'chat'):
        return "llm", "trace_llm_output_end"

    # 搜索/Web
    if verb_lower in ('search', 'fetch', 'crawl', 'web', '🔍', '📄', '🕸️'):
        return "tool", "trace_tool_end"

    # 终端/代码执行
    if verb_lower in ('$', 'exec', 'run', 'terminal', 'code', '💻', '🐍', 'proc'):
        return "tool", "trace_tool_end"

    # 文件操作
    if verb_lower in ('read', 'write', 'edit', 'file', 'patch', '✏️', '📁'):
        return "tool", "trace_tool_end"

    # 默认
    return "tool", "trace_tool_end"


def _is_banner_or_decorative_line(line: str) -> bool:
    """判断是否是 Hermes banner/装饰性行，应该被过滤掉

    需要过滤的行：
    - Banner 框: ╭──...──╮, │, ╰──...──╯
    - Query 行: "Query: xxx"
    - Initializing 行: "Initializing agent..."
    - 分隔线: ────────
    - Resume 提示: "Resume this session with:"
    - Session 信息: "Session: xxx", "Duration: xxx", "Messages: xxx"
    - 工具预览行（不带 ┊ 前缀的）
    - [thinking] 标记（由专门的逻辑处理）
    """
    clean = re.sub(r'\x1b\[[0-9;]*[mGKHJf]', '', line).strip()

    # Banner 框
    if clean.startswith('╭') or clean.startswith('╰') or clean.startswith('│'):
        return True
    if clean.startswith('┌') or clean.startswith('└') or clean.startswith('├'):
        return True

    # Query 行
    if clean.startswith('Query:'):
        return True

    # Initializing / 分隔线
    if clean.startswith('Initializing'):
        return True
    if re.match(r'^[─━─\-]{10,}$', clean):
        return True

    # Resume 提示
    if clean.startswith('Resume this session'):
        return True
    if clean.startswith('hermes --resume'):
        return True

    # Session 统计信息
    if clean.startswith('Session:') and '20' in clean:
        return True
    if clean.startswith('Duration:'):
        return True
    if clean.startswith('Messages:'):
        return True

    # 工具初始化信息（verbose 模式）
    if clean.startswith('🤖 AI Agent initialized') or clean.startswith('🔗 Using') or clean.startswith('🔑 Using'):
        return True
    if clean.startswith('✅ Enabled toolset') or clean.startswith('🛠️'):
        return True
    if clean.startswith('⚠️  Some tools') or clean.startswith('📊 Context'):
        return True

    # Rate limit / API retry 信息
    if clean.startswith('⚠️  API call failed') or clean.startswith('🔌 Provider') or clean.startswith('🌐 Endpoint'):
        return True
    if clean.startswith('📝 Error:') or clean.startswith('📋 Details:'):
        return True
    if clean.startswith('⏱️ Rate limited') or clean.startswith('⚡ Interrupted'):
        return True

    # Available Tools / Skills 文字
    if clean.startswith('Available Tools') or clean.startswith('Available Skills'):
        return True

    # 空行只包含 unicode 填充字符
    if re.match(r'^[\s⠀\u200b\u200c\u200d\ufeff]+$', clean):
        return True

    # 只包含 unicode block 元素的装饰行
    if re.match(r'^[\s⠀⢀⣀⡀⣤⣶⠿⠋⣩⡿⣿⠟⢿⣍⠙⣦⣄⡀⠉⠶⠟⣈⣁⡈⠛⠘⢷⠃⢠⠦⠈⡿⠳⣡➂⠄⠂⠈]+$', clean):
        return True

    return False


def _extract_content_from_box(line: str) -> Optional[str]:
    """从 Hermes 的回答框中提取内容

    Hermes 的回答格式：
    ╭─ ⚕ Hermes ──...──╮
        回答内容
    ╰──...──╯

    返回内容行（不含框线），非内容行返回 None
    """
    clean = re.sub(r'\x1b\[[0-9;]*[mGKHJf]', '', line).strip()

    # 跳过框线
    if clean.startswith('╭─') or clean.startswith('╰─'):
        return None

    # 内容行（有4个空格缩进）
    if line.startswith('    ') or line.startswith('\t'):
        content = clean
        if content:
            return content

    return None


def _is_harmless_stderr(line: str) -> bool:
    """判断 stderr 行是否是无害的警告/通知，不应展示给用户"""
    harmless_patterns = [
        r'npm WARN',
        r'WARN\s+deprecated',
        r'node:\d+\)\s+ExperimentalWarning',
        r'ExperimentalWarning',
        r'Warning:',
        r'\(node:\d+\)',
        r'^\s*at\s+',
        r'^\s*\.\.\.',
        r'DeprecationWarning',
        r'UnhandledPromiseRejection',
        r'^$',
    ]
    for pattern in harmless_patterns:
        if re.search(pattern, line, re.IGNORECASE):
            return True
    return False


async def _stream_hermes_output(
    task_id: str,
    process: subprocess.Popen,
    session_id: str,
    before_snapshot: dict[str, float] = None,
    user_message: str = "",
    timeout: int | None = None,
    username: Optional[str] = None,
    collected_tool_events: Optional[List] = None,
    scope: str = "",
    selection_summary: str = "",
) -> AsyncGenerator[str, None]:
    """流式读取 Hermes 输出，只发送关键 trace 事件，回答内容在完成时一次性发送

    策略：最小化 SSE 事件数量，防止前端 OOM
    - Banner 区域：完全过滤，不发送任何事件
    - 工具调用行（┊ 前缀）：解析为 trace 事件（流式发送，给用户过程感知）
    - 思维链（<thinking>）：缓冲，结束时发送摘要
    - 回答框内容：缓冲到 output_buffer，回答框关闭时一次性发送 content 事件
    - 其他行：严格过滤，只有关键内容才作为 content 发送
    - done 事件：包含完整回答内容
    """

    if timeout is None:
        timeout = _HERMES_TIMEOUT_DEFAULT

    process_start_time = now_cn()
    output_buffer = []       # 回答内容缓冲
    thinking_buffer = []     # 思维链内容缓冲
    in_thinking = False
    in_response_box = False  # 是否在回答框内
    in_banner = True         # 初始在 Banner 区域
    banner_depth = 0         # 嵌套框深度
    trace_counter = 0
    output_trace_counter = 0  # "其他关键内容"trace计数（限制数量防OOM）
    response_box_buffer = [] # 回答框内容行缓冲（框关闭时一次性发送）
    response_box_final = []  # 最终回答框内容（用于 done 事件兜底）
    llm_thinking_start_time = None  # LLM 推理开始时间
    llm_invoke_start_time = None    # LLM API 调用开始时间（分隔线→响应框）
    llm_output_start_time = None    # 回答生成开始时间
    result_end_mono = None          # 结果生成 trace 结束时刻（决策埋点终点，不含收尾文件处理）
    # 步骤决策相位计时（会话准备/意图识别/结果输出），在 done 事件里汇总给 _drive_subprocess 还原步骤
    init_duration_ms = 0            # 会话准备耗时（进程启动 → 初始化完成）
    invoke_duration_ms = 0          # 意图识别耗时（分隔线 → 响应框打开）
    output_duration_ms = 0          # 结果生成耗时（响应框打开 → 关闭）

    # 紧凑单行版选择摘要（放「会话准备」message 行尾，折叠态可扫一眼；完整多行版在 output_data）
    selection_compact = selection_summary.replace("\n", "；") if selection_summary else ""
    init_ready_message = "智能体已就绪" + (" ｜ " + selection_compact if selection_compact else "")

    def _make_trace_event(event_type: str, name: str, category: str,
                          status: str = "running", message: str = None,
                          duration_ms: int = None,
                          input_data: str = None, output_data: str = None) -> dict:
        """快速创建 trace 事件"""
        event = {
            "event_id": f"trace_{uuid.uuid4().hex[:8]}",
            "event_type": event_type,
            "timestamp": now_cn().isoformat(),
            "parent_id": None,
            "depth": 0,
            "name": name[:80],
            "status": status,
            "message": message[:200] if message else None,
            "duration_ms": duration_ms,
            "category": category,
            "collapsible": True,
            "collapsed": True,
        }
        if input_data:
            event["input_data"] = input_data[:_TRACE_DETAIL_MAX_CHARS] if len(input_data) > _TRACE_DETAIL_MAX_CHARS else input_data
        if output_data:
            event["output_data"] = output_data[:_TRACE_DETAIL_MAX_CHARS] if len(output_data) > _TRACE_DETAIL_MAX_CHARS else output_data
        return event

    def read_stdout_line():
        """同步读取一行 stdout"""
        try:
            return process.stdout.readline()
        except:
            return None

    async def _read_line_with_timeout(timeout: int) -> str | None:
        """带超时的异步行读取，超时时返回 None 而非永久阻塞"""
        try:
            return await asyncio.wait_for(
                asyncio.get_running_loop().run_in_executor(None, read_stdout_line),
                timeout=timeout
            )
        except asyncio.TimeoutError:
            return None

    # 启动 stderr 排空任务（防止管道阻塞），共享列表用于获取错误信息
    stderr_lines: list[str] = []
    stderr_task = asyncio.create_task(_collect_stderr(process, stderr_lines))

    # 追踪是否已发送初始化完成事件
    agent_initialized = False
    first_stdout_logged = False  # 首字节到达打点
    no_output_since = now_cn()  # 上次有输出的时间
    total_stuck_warnings = 0
    # 超时阈值：首字节 60s，后续 120s（LLM 推理可能需要较长时间）
    READ_TIMEOUT_FIRST = 60
    READ_TIMEOUT_IDLE = 120
    MAX_STUCK_WARNINGS = 5  # 连续超时 5 次（10分钟）后强制终止

    try:
        while True:
            # 检查任务是否被取消
            if _is_task_cancelled(task_id):
                logger.info(f"任务 {task_id} 被取消，终止进程")
                _terminate_process_group(process)
                yield json.dumps({"type": "cancelled", "message": "任务已取消"}, ensure_ascii=False) + "\n"
                return

            # 总超时保护：超过 timeout 秒强制终止（与进程池路径的 Chat timeout 对齐）
            if (now_cn() - process_start_time).total_seconds() > timeout:
                logger.error(f"[Hermes] 总超时({timeout}s)，强制终止, task_id={task_id}")
                _terminate_process_group(process)
                yield json.dumps({
                    "type": "error",
                    "message": f"Hermes 智能体响应超时（{timeout}秒），请简化问题或检查模型 API 连接后重试"
                }, ensure_ascii=False) + "\n"
                return

            # 动态选择超时：首字节前较短，后续放宽
            read_timeout = READ_TIMEOUT_FIRST if not first_stdout_logged else READ_TIMEOUT_IDLE
            line = await _read_line_with_timeout(read_timeout)

            if line is None:
                # 超时或 readline 异常
                process_alive = process.poll() is None
                if not process_alive:
                    break  # 进程已结束
                # 进程还活着但长时间无输出 — 可能 LLM API 调用挂起
                stuck_seconds = int((now_cn() - no_output_since).total_seconds())
                total_stuck_warnings += 1
                logger.warning(
                    f"[Hermes] stdout 读取超时({read_timeout}s), task_id={task_id}, "
                    f"已卡住{stuck_seconds}s, 连续警告{total_stuck_warnings}/{MAX_STUCK_WARNINGS}"
                )
                if total_stuck_warnings >= MAX_STUCK_WARNINGS:
                    logger.error(f"[Hermes] 进程卡住超过{stuck_seconds}s，强制终止, task_id={task_id}")
                    _terminate_process_group(process)
                    yield json.dumps({
                        "type": "error",
                        "message": f"Hermes 智能体响应超时（已等待 {stuck_seconds}s），请检查模型 API 连接或简化问题重试"
                    }, ensure_ascii=False) + "\n"
                    return
                # 发送心跳保持 SSE 连接，同时提醒用户
                yield json.dumps({
                    "type": "heartbeat",
                    "message": f"Hermes 正在处理中（已等待 {stuck_seconds}s）..."
                }, ensure_ascii=False) + "\n"
                continue

            if not line:
                # 检查进程是否结束
                if process.poll() is not None:
                    break
                await asyncio.sleep(0.05)
                continue

            line = line.rstrip('\n\r')
            if not line.strip():
                continue

            # 有实际输出，重置卡住追踪
            no_output_since = now_cn()
            total_stuck_warnings = 0

            # 耗时打点：首字节到达时间（Hermes进程启动到第一次输出）
            if not first_stdout_logged:
                first_stdout_logged = True
                _first_byte_ms = int((now_cn() - process_start_time).total_seconds() * 1000)
                logger.info(f"[计时] Hermes进程首字节到达: {_first_byte_ms}ms")

            # 去除 ANSI 转义码用于检测
            clean_line = re.sub(r'\x1b\[[0-9;]*[mGKHJf]', '', line)

            # === 1. 过滤 Banner 和装饰性行 ===
            if _is_banner_or_decorative_line(clean_line):
                stripped = clean_line.strip()
                if stripped.startswith('╭'):
                    banner_depth += 1
                    # 回答框（包含 "⚕ Hermes" 的框），表示 LLM 已返回首 token
                    if '⚕ Hermes' in stripped:
                        in_banner = False
                        in_response_box = True
                        response_box_buffer = []
                        # 如果仍未初始化完成（无分隔线的极端情况），在此兜底
                        if not agent_initialized:
                            agent_initialized = True
                            init_duration_ms = int((now_cn() - process_start_time).total_seconds() * 1000)
                            logger.info(f"[计时] Hermes初始化完成(响应框兜底): {init_duration_ms}ms")
                            yield json.dumps({
                                "type": "trace",
                                "event": _make_trace_event("trace_orchestrate_step_end", "会话准备", "orchestrate", "success", init_ready_message, duration_ms=init_duration_ms, output_data=selection_summary)
                            }, ensure_ascii=False) + "\n"
                        # 结束意图识别trace，开始结果生成trace
                        if llm_invoke_start_time:
                            invoke_duration_ms = int((now_cn() - llm_invoke_start_time).total_seconds() * 1000)
                            yield json.dumps({
                                "type": "trace",
                                "event": _make_trace_event("trace_llm_invoke_end", "意图识别与任务规划", "llm", "success", "规划完成", duration_ms=invoke_duration_ms)
                            }, ensure_ascii=False) + "\n"
                            llm_invoke_start_time = None
                        llm_output_start_time = now_cn()
                        yield json.dumps({
                            "type": "trace",
                            "event": _make_trace_event("trace_llm_output_start", "结果生成", "llm", "running", "正在生成回答...")
                        }, ensure_ascii=False) + "\n"
                elif stripped.startswith('╰'):
                    if in_response_box:
                        # 回答框关闭，一次性发送完整内容
                        in_response_box = False
                        if response_box_buffer:
                            full_response = "\n".join(response_box_buffer)
                            output_buffer.extend(response_box_buffer)
                            response_box_final = list(response_box_buffer)  # 保存最终回答内容
                            # 一次性发送完整回答内容
                            yield json.dumps({
                                "type": "content",
                                "content": full_response,
                                "status": "response_complete"
                            }, ensure_ascii=False) + "\n"
                        # 发送 LLM 完成 trace
                        output_duration_ms = int((now_cn() - llm_output_start_time).total_seconds() * 1000) if llm_output_start_time else None
                        # 决策审计耗时终点：与最后一个 trace 事件（结果生成）对齐，不含后续文件处理
                        result_end_mono = time.monotonic()
                        yield json.dumps({
                            "type": "trace",
                            "event": _make_trace_event("trace_llm_output_end", "结果生成", "llm", "success",
                                                      message=f"回答完成，{len(response_box_buffer)} 行",
                                                      duration_ms=output_duration_ms,
                                                      output_data=full_response[:_TRACE_DETAIL_MAX_CHARS] if full_response else None)
                        }, ensure_ascii=False) + "\n"
                        # ★ 回答已完成，立即终止 Hermes 进程并退出循环，
                        # 避免 Hermes 进程残留导致 MCP client 持续发 ping。
                        # 用 SIGKILL 强制终止（SIGTERM 会让 Hermes 优雅退出，期间 MCP client 继续发 ping）
                        logger.info(f"[Hermes] 回答完成，立即终止 Hermes 进程, task_id={task_id}, pid={process.pid}")
                        if process.poll() is None:
                            try:
                                pgid = os.getpgid(process.pid)
                                os.killpg(pgid, signal.SIGKILL)
                            except (ProcessLookupError, OSError):
                                pass
                            try:
                                process.wait(timeout=3)
                            except subprocess.TimeoutExpired:
                                pass
                        break
                        response_box_buffer = []
                    banner_depth -= 1
                    if banner_depth <= 0:
                        banner_depth = 0
                        # Banner 区域结束
                        if in_banner:
                            in_banner = False
                            # 如果仍未发送初始化完成事件（极端情况兜底）
                            if not agent_initialized:
                                agent_initialized = True
                                init_duration_ms = int((now_cn() - process_start_time).total_seconds() * 1000)
                                logger.info(f"[计时] Hermes初始化完成(banner结束兜底): {init_duration_ms}ms")
                                yield json.dumps({
                                    "type": "trace",
                                    "event": _make_trace_event("trace_orchestrate_step_end", "会话准备", "orchestrate", "success", init_ready_message, duration_ms=init_duration_ms, output_data=selection_summary)
                                }, ensure_ascii=False) + "\n"
                # 分隔线（────）：工具初始化完成，即将调用 LLM，在此结束初始化阶段
                elif in_banner and not agent_initialized and re.match(r'^[─━\-]{10,}$', stripped):
                    agent_initialized = True
                    init_duration_ms = int((now_cn() - process_start_time).total_seconds() * 1000)
                    logger.info(f"[计时] Hermes初始化完成(工具就绪): {init_duration_ms}ms")
                    yield json.dumps({
                        "type": "trace",
                        "event": _make_trace_event("trace_orchestrate_step_end", "会话准备", "orchestrate", "success", init_ready_message, duration_ms=init_duration_ms, output_data=selection_summary)
                    }, ensure_ascii=False) + "\n"
                    # 启动意图识别trace，覆盖 LLM API 等待时间
                    llm_invoke_start_time = now_cn()
                    yield json.dumps({
                        "type": "trace",
                        "event": _make_trace_event("trace_llm_invoke_start", "意图识别与任务规划", "llm", "running",
                                                  "正在分析问题...", input_data=user_message[:2000] if user_message else None)
                    }, ensure_ascii=False) + "\n"
                continue

            # 在 Banner 区域内，所有非框线行也过滤掉
            if in_banner:
                continue

            # === 2. 解析思维链 ===
            line_lower = clean_line.lower()
            if "<thinking>" in line_lower or "🤔" in clean_line or "[thinking]" in line_lower:
                in_thinking = True
                thinking_buffer = []
                llm_thinking_start_time = now_cn()
                # 发送一个 LLM thinking 开始事件
                yield json.dumps({
                    "type": "trace",
                    "event": _make_trace_event("trace_llm_thinking_start", "LLM 推理", "llm", "running", "模型正在思考...")
                }, ensure_ascii=False) + "\n"
                continue

            if "</thinking>" in line_lower or "[/thinking]" in line_lower:
                in_thinking = False
                # 思维链结束，将摘要作为单个 thinking 事件发送
                thinking_summary = "\n".join(thinking_buffer[:20])  # 最多20行
                if len(thinking_buffer) > 20:
                    thinking_summary += f"\n... (省略 {len(thinking_buffer) - 20} 行)"
                yield json.dumps({
                    "type": "thinking",
                    "content": thinking_summary,
                    "status": "thinking_end"
                }, ensure_ascii=False) + "\n"
                # 发送 LLM thinking 结束事件
                thinking_duration_ms = int((now_cn() - llm_thinking_start_time).total_seconds() * 1000) if llm_thinking_start_time else None
                yield json.dumps({
                    "type": "trace",
                    "event": _make_trace_event("trace_llm_thinking_end", "LLM 推理", "llm", "success",
                                              message=f"思考了 {len(thinking_buffer)} 行",
                                              duration_ms=thinking_duration_ms)
                }, ensure_ascii=False) + "\n"
                continue

            if in_thinking:
                thinking_buffer.append(clean_line.strip())
                continue

            # === 3. 解析工具调用行 → trace 事件 ===
            # 在第一个有效输出时，发送"初始化完成"trace 事件
            if not agent_initialized:
                agent_initialized = True
                init_duration_ms = int((now_cn() - process_start_time).total_seconds() * 1000)
                logger.info(f"[计时] Hermes初始化完成(首个有效输出): {init_duration_ms}ms")
                yield json.dumps({
                    "type": "trace",
                    "event": _make_trace_event("trace_orchestrate_step_end", "会话准备", "orchestrate", "success", init_ready_message, duration_ms=init_duration_ms, output_data=selection_summary)
                }, ensure_ascii=False) + "\n"

            trace_event = _parse_tool_call_line(line)
            if trace_event:
                trace_counter += 1
                # 限制工具调用trace总数为30，防止前端OOM
                if trace_counter <= 30:
                    yield json.dumps({
                        "type": "trace",
                        "event": trace_event
                    }, ensure_ascii=False) + "\n"
                # 收集工具事件（仅完成行，带时长）供步骤决策埋点：子进程路径无桥回调，
                # 只能从 CLI 输出行解析出工具名 + 输入参数 + 耗时，输出/server 不可得。
                if collected_tool_events is not None and trace_event.get("duration_ms") is not None:
                    collected_tool_events.append({
                        "name": trace_event.get("name", "unknown"),
                        "server": None,
                        "input_context": trace_event.get("input_data") or "",
                        "output_context": "",
                        "_round": None,
                        "_duration_ms": trace_event.get("duration_ms") or 0,
                    })
                continue

            # === 4. Session ID ===
            if clean_line.strip().startswith("session_id:"):
                hermes_session_id = clean_line.strip().split(":", 1)[1].strip()
                yield json.dumps({
                    "type": "session_id",
                    "session_id": hermes_session_id
                }, ensure_ascii=False) + "\n"
                continue

            # === 5. 回答框内的内容 - 只缓冲，不逐行发送 ===
            if in_response_box:
                content = _extract_content_from_box(line)
                if content is not None:
                    response_box_buffer.append(content)
                continue

            # === 6. [thinking] 标记（verbose 模式下） ===
            thinking_match = re.match(r'^\s*\[thinking\]\s*(.*)', clean_line)
            if thinking_match:
                thinking_content = thinking_match.group(1).strip()
                if thinking_content:
                    thinking_buffer.append(thinking_content)
                continue

            # === 7. 其他行 - 完全忽略，不再发送trace事件 ===
            # 之前此处会对"关键内容"发送trace_tool_output事件，导致前端OOM
            # 现在完全关闭，只保留output_buffer用于最终文件路径检测
            stripped = clean_line.strip()
            if stripped:
                # 只缓存用于文件路径检测，不发送trace
                if re.search(r'[\u4e00-\u9fff]', stripped) or len(stripped) > 50:
                    output_buffer.append(stripped)

    except Exception as e:
        logger.error(f"流式输出异常: {e}")
        yield json.dumps({"type": "error", "message": str(e)}, ensure_ascii=False) + "\n"
    finally:
        # 等待 stderr 收集完成
        stderr_task.cancel()
        try:
            await stderr_task
        except asyncio.CancelledError:
            pass

        # 清理任务记录
        _cleanup_running_task(task_id)

        # 如果进程还在运行，确保终止（含子进程）
        if process.poll() is None:
            _terminate_process_group(process)

        # 清理子进程回退路径的一次性独立配置目录（进程已终止/退出，config 已读，可安全回收）
        _cleanup_subprocess_config(getattr(process, "_ontomind_bridge_dir", ""))

        # 回答内容过长（前端会截断显示）时，把完整内容生成 Word 文档供下载。
        # 文件处理整体防御化：Word 生成 / 目录扫描 / MinIO 上传都是阻塞 I/O，丢线程池执行；
        # 且任何一步失败只降级，绝不让 done 事件因之丢失或卡住（与 pool 路径对齐）。
        full_answer = "\n".join(response_box_final) if response_box_final else "\n".join(output_buffer)
        generated_files: list = []
        try:
            word_doc = None
            if len(full_answer) > WORD_GENERATION_THRESHOLD:
                logger.info(f"回答内容过长({len(full_answer)} 字符)，生成 Word 文档")
                word_doc = await asyncio.to_thread(_generate_response_word, session_id, full_answer, before_snapshot)

            # 汇总本次会话生成的文件（仅本会话输出文本引用的路径 + 显式传入的 Word 文档）
            generated_files = await asyncio.to_thread(
                _collect_generated_files, session_id, before_snapshot, "\n".join(output_buffer),
                [word_doc] if word_doc else None,
            )

            # 将生成的文件上传到 MinIO（{prefix}/{username}/{session_id}/{filename}），失败自动降级为本地路径
            await asyncio.to_thread(_upload_generated_files_to_minio, session_id, generated_files, username, scope)
            # 登记到后端「非结构化数据管理」（tm_file_upload），失败静默降级
            await _register_generated_files(session_id, generated_files, username, scope)
        except Exception as e:
            logger.warning(f"生成文件处理失败（降级，不影响主流程）: {e}")

        # 获取进程退出码
        process_exit_code = process.poll()

        # 发送完成事件 - content 只包含回答框内容作为兜底
        # "其他关键内容"已在流式中作为 trace 事件发送，done 不重复发送
        # 如果没有回答框内容，用 output_buffer 兜底
        if response_box_final:
            response_content = "\n".join(response_box_final)
        else:
            response_content = "\n".join(output_buffer)

        # 如果回答内容为空，检查 stderr 和进程退出码，将错误信息注入响应
        if not response_content and process_exit_code != 0:
            # 收集 stderr 中的错误行（过滤掉无害的警告）
            error_lines = [l for l in stderr_lines if l.strip() and not _is_harmless_stderr(l)]
            if error_lines:
                # 取最后 10 行作为错误摘要
                error_summary = "\n".join(error_lines[-10:])
                response_content = f"Hermes 智能体异常退出（退出码: {process_exit_code}）\n\n错误详情:\n{error_summary}"
                logger.error(f"Hermes 进程异常退出, exit_code={process_exit_code}, stderr_lines={len(stderr_lines)}")
            else:
                response_content = f"Hermes 智能体异常退出（退出码: {process_exit_code}），未获取到错误详情。请检查模型 API 配置和网络连接。"
                logger.error(f"Hermes 进程异常退出, exit_code={process_exit_code}, 无 stderr 输出")
        elif not response_content and process_exit_code == 0:
            # 进程正常退出但没有内容，可能是模型返回空或解析问题
            if stderr_lines:
                error_lines = [l for l in stderr_lines if l.strip() and not _is_harmless_stderr(l)]
                if error_lines:
                    response_content = f"Hermes 智能体返回为空。stderr 输出:\n" + "\n".join(error_lines[-10:])
                    logger.warning(f"Hermes 返回空内容, exit_code=0, stderr有{len(error_lines)}条可疑输出")
            if not response_content:
                response_content = "Hermes 智能体未返回任何内容，请确认模型 API 配置正确或稍后重试。"

        done_event = {
            "type": "done",
            "content": response_content,
            "session_id": session_id,
        }
        if generated_files:
            done_event["generated_files"] = generated_files
        if result_end_mono is not None:
            done_event["result_end_mono"] = result_end_mono
        # 步骤决策相位计时：把「会话准备/意图识别/结果输出」三段耗时汇总进 done 事件，
        # 供 _drive_subprocess 还原步骤决策（子进程兜底路径此前 phase_timing=None 导致步骤全是 0）
        done_event["phase_timing"] = {
            "init_ms": int(init_duration_ms or 0),
            "planning_ms": int(invoke_duration_ms or 0),
            "result_ms": int(output_duration_ms or 0),
        }
        yield json.dumps(done_event, ensure_ascii=False) + "\n"


async def _collect_stderr(process: subprocess.Popen, shared_lines: list[str] | None = None):
    """持续读取 stderr 防止管道阻塞，同时收集到缓冲区供最终日志输出

    使用 run_in_executor + timeout 防止 readline 永久阻塞（与 stdout 读取一致）。

    Args:
        process: Hermes 子进程
        shared_lines: 可选的共享列表，stderr 行会同步追加到此列表供调用方检查
    """
    local_lines: list[str] = []
    try:
        while process.poll() is None:
            try:
                line = await asyncio.wait_for(
                    asyncio.get_running_loop().run_in_executor(
                        None, lambda: process.stderr.readline()
                    ),
                    timeout=30
                )
            except asyncio.TimeoutError:
                continue
            if not line:
                await asyncio.sleep(0.05)
                continue
            line = line.rstrip('\n\r')
            if line.strip():
                local_lines.append(line)
                if shared_lines is not None:
                    shared_lines.append(line)
                logger.info(f"Hermes stderr: {line}")
    except Exception as e:
        logger.debug(f"stderr 读取异常（正常忽略）: {e}")

    # 进程结束后排空管道中剩余的 stderr 数据
    try:
        while True:
            line = await asyncio.wait_for(
                asyncio.get_running_loop().run_in_executor(
                    None, lambda: process.stderr.readline()
                ),
                timeout=2
            )
            if not line:
                break
            line = line.rstrip('\n\r')
            if line.strip():
                local_lines.append(line)
                if shared_lines is not None:
                    shared_lines.append(line)
                logger.info(f"Hermes stderr (drain): {line}")
    except (asyncio.TimeoutError, Exception):
        pass

    # 进程结束后将完整 stderr 写入调试文件
    if local_lines:
        try:
            debug_path = os.path.join(os.path.dirname(__file__), '..', '..', 'hermes_stderr_stream.txt')
            with open(debug_path, 'w', encoding='utf-8') as f:
                f.write(f"TIMESTAMP: {now_cn().isoformat()}\n")
                f.write(f"TOTAL LINES: {len(local_lines)}\n")
                f.write("\n".join(local_lines))
        except Exception:
            pass


def _parse_hermes_batch_output(output: str) -> tuple[str, list[dict]]:
    """解析非流式子进程（去掉 -Q 后）的完整 stdout，拆出最终回答 + 工具调用事件。

    非流式子进程与流式路径共用同一套 CLI 输出格式（banner / 工具预览行 ┊ / ⚕ Hermes 回答框 / session_id），
    但子进程用 capture_output 一次性拿全量，无法逐行流式解析。此处按流式路径相同的规则批量解析：
    - ⚕ Hermes 回答框内的内容（4 空格缩进行）→ 最终回答
    - 工具预览行（带时长）→ 步骤决策工具事件（子进程路径无桥回调，_round 不可得置 None）
    - banner / 分隔线 / session_id / thinking / 装饰行 → 忽略
    无回答框时回退到「含中文或超长行」的兜底内容，与流式路径 output_buffer 语义一致。
    """
    if not output:
        return "", []

    in_response_box = False
    answer_lines: list[str] = []
    fallback_lines: list[str] = []
    tool_events: list[dict] = []

    for raw_line in output.split("\n"):
        line = raw_line.rstrip("\r")
        if not line.strip():
            continue
        clean = re.sub(r'\x1b\[[0-9;]*[mGKHJf]', '', line).strip()

        # session_id 行：跳过
        if clean.startswith("session_id:"):
            continue

        # 回答框开始（╭ ... ⚕ Hermes）
        if clean.startswith("╭") and "⚕ Hermes" in clean:
            in_response_box = True
            answer_lines = []
            continue
        # 回答框结束
        if clean.startswith("╰") and in_response_box:
            in_response_box = False
            continue

        if in_response_box:
            content = _extract_content_from_box(line)
            if content is not None:
                answer_lines.append(content)
            continue

        # 工具预览行（仅完成行带时长）
        te = _parse_tool_call_line(line)
        if te is not None:
            if te.get("duration_ms") is not None:
                tool_events.append({
                    "name": te.get("name", "unknown"),
                    "server": None,
                    "input_context": te.get("input_data") or "",
                    "output_context": "",
                    "_round": None,
                    "_duration_ms": te.get("duration_ms") or 0,
                })
            continue

        # thinking 标记（verbose 模式）
        if "<thinking>" in clean.lower() or "</thinking>" in clean.lower() or re.match(r'^\s*\[thinking\]', clean):
            continue

        # banner / 装饰行
        if _is_banner_or_decorative_line(line):
            continue

        # 兜底内容（与流式路径 output_buffer 一致：含中文或超长行）
        if re.search(r'[一-鿿]', clean) or len(clean) > 50:
            fallback_lines.append(clean)

    answer = "\n".join(answer_lines) if answer_lines else "\n".join(fallback_lines)
    return answer.strip(), tool_events


async def _call_hermes_cli(query: str, resume_session: Optional[str] = None, skills: Optional[List[str]] = None, ontology_ids: Optional[List[str]] = None, model_config: Optional[dict] = None, external_servers: Optional[list[dict]] = None, username: Optional[str] = None, scope: Optional[str] = None, kb_system_rules: str = "", task_id: Optional[str] = None, kb_enabled: bool = True, session_token: Optional[str] = None) -> tuple[str, Optional[str], list[dict]]:
    """调用本地 Hermes CLI 进行单次对话

    Args:
        query: 用户查询
        resume_session: 恢复的会话ID
        skills: 要加载的技能列表
        ontology_ids: 本体ID列表，用于知识库查询技能
        model_config: 模型配置（从平台模型管理解析）

    注意：Hermes 的 --resume 参数在非交互式终端下会崩溃，
    因此不使用 --resume。上下文由前端管理。
    """
    # --yolo: 自动批准工具调用（避免非交互式模式下审批超时）
    # 不指定 -t 限制工具集，让 Hermes 使用默认配置（包含 mcp_servers 中的工具）

    # 如果有 ontology_ids，自动添加 ontomind-kb 技能
    final_skills = list(skills) if skills else []
    if ontology_ids and "ontomind-kb" not in final_skills:
        final_skills.append("ontomind-kb")

    # 分离 CLI 认识的技能和磁盘技能
    # CLI 认识的技能（builtin/MCP/hub）通过 -s 参数传递
    # 磁盘技能（网页上传）通过系统消息注入，否则 CLI 会报 "Unknown skill"
    cli_names = await asyncio.to_thread(_get_cli_skill_names)
    cli_skills = [s for s in final_skills if s in cli_names]
    disk_context = await asyncio.to_thread(
        _get_disk_skill_context, final_skills, username=username)

    # 解析当前服务（本体智能体 / Dots）执行参数（60s 缓存），供下方系统提示块与
    # _run_hermes_sync（禁用工具集/超时）共用，避免重复拉取。
    mem_cfg = await _resolve_agent_memory_config(scope or "")

    # 组装系统提示块：KB 稳定规则（如有）+ 磁盘技能上下文（如有）+ 文件落盘/数据获取/回答末尾引导规则
    system_blocks = []
    if kb_system_rules:
        system_blocks.append(kb_system_rules)
    if disk_context:
        system_blocks.append(
            f"[系统提示] 以下是通过平台上传的本地技能，请根据用户需求调用:\n{disk_context}"
        )
        logger.info(f"注入了 {len([s for s in final_skills if s not in cli_names])} 个磁盘技能上下文")
    system_blocks.append(
        f"[系统提示] {_turn_instruction_suffix(scope or '', bool(mem_cfg.get('direct_db_access_enabled', True)))}"
    )

    # 注入本会话此前已生成的文件清单 + 小文件内容（MinIO，跨重建可用），与 pool 路径一致：
    # 让「把如上报告转 word」这类追问能直接回读之前生成的报告，不再「找不到文件」。
    if resume_session:
        files_ctx = await _build_session_files_context(resume_session, username, scope or "")
        if files_ctx:
            system_blocks.append(files_ctx)

    effective_query = query
    if system_blocks:
        effective_query = "\n\n".join(system_blocks) + f"\n\n[用户消息] {query}"

    # 不使用 -Q 静默模式：静默会压制工具预览行，导致无法采集工具事件上报步骤决策。
    # 工具预览行/回答框会在下方 _parse_hermes_batch_output 中拆出最终回答，回复内容不受影响。
    cmd = ["hermes", "chat", "-q", effective_query, "--yolo"]

    # 每次调用前确保 MCP Server 已注册（兜底 config.yaml 加载 bug，缓存命中几乎零开销）。
    # KB 关闭（工具开关全禁）时跳过注册，Hermes 不连接 KB MCP。
    settings = get_settings()
    if kb_enabled:
        await _ensure_hermes_mcp_registered_async(settings.ontomind_mcp_url)

    # 如果有模型配置，添加 -m 参数
    if model_config and model_config.get("model"):
        cmd.extend(["-m", model_config["model"]])
        logger.info(f"Hermes CLI 使用模型: {model_config['model']}")

    # 添加技能参数（仅 CLI 认识的技能）
    if cli_skills:
        skills_str = ",".join(cli_skills)
        cmd.extend(["-s", skills_str])
        logger.info(f"Hermes CLI 调用: query={query[:50]}..., cli_skills={skills_str}, ontology_ids={ontology_ids}, model={model_config.get('model') if model_config else 'default'}")
    else:
        logger.info(f"Hermes CLI 调用: query={query[:50]}..., model={model_config.get('model') if model_config else 'default'}")

    _timeout = int(mem_cfg.get("hermes_timeout_seconds", _HERMES_TIMEOUT_DEFAULT))

    try:
        output, err_output, returncode = await asyncio.get_running_loop().run_in_executor(
            None, lambda: _run_hermes_sync(cmd, timeout=_timeout, ontology_ids=ontology_ids, model_config=model_config, external_servers=external_servers, disabled_toolsets=mem_cfg.get("disabled_toolsets"), max_iterations=mem_cfg.get("max_iterations"), disabled_skills=mem_cfg.get("disabled_skills"), task_id=task_id, kb_enabled=kb_enabled, username=username, session_token=session_token)
        )
    except RuntimeError:
        raise
    except Exception as e:
        logger.error(f"Hermes CLI 执行异常: {e}")
        raise RuntimeError(f"Hermes CLI 执行失败: {str(e)}")

    # Hermes CLI 有时返回 rc=1 但实际上有有效输出（可能是 pyenv 的干扰输出）
    # 只要有 session_id，就认为调用成功
    hermes_session_id = None
    lines = output.rsplit("\n", 5) if output else []
    for line in lines:
        stripped = line.strip()
        if stripped.startswith("session_id:"):
            hermes_session_id = stripped.split(":", 1)[1].strip()
            break

    # 拆出最终回答 + 工具调用事件（去掉 -Q 后 stdout 含 banner/工具预览/回答框/session_id）
    reply, tool_events = _parse_hermes_batch_output(output)

    # 如果找到 session_id，说明 Hermes 执行成功，忽略 returncode
    if hermes_session_id:
        logger.info(f"Hermes CLI 成功: session_id={hermes_session_id}, reply_len={len(reply)}, tool_events={len(tool_events)}")
        return reply, hermes_session_id, tool_events

    # 没有 session_id 的情况
    if returncode != 0:
        # 检查 stdout 中是否有 Hermes 的有效回复内容（排除 traceback）
        # 有效输出的判断：非空且不完全是 traceback
        has_valid_output = output and not output.startswith("Traceback") and len(output) > 10
        if has_valid_output:
            logger.warning(f"Hermes CLI 返回非零但有有效输出(rc={returncode}): {reply[:200]}")
            return reply, None, tool_events

        # stderr 中可能有有用的错误信息
        error_msg = err_output[:500] if err_output else f"返回码={returncode}，无有效输出"
        # 截断过长的错误信息，保留尾部（最有用的错误信息在 traceback 尾部）
        if len(error_msg) > 300:
            error_msg = "..." + error_msg[-300:]
        logger.error(f"Hermes CLI 真正失败: rc={returncode}, stderr={err_output[:500] if err_output else '(空)'}, stdout={output[:200] if output else '(空)'}")
        raise RuntimeError(f"Hermes 调用失败: {error_msg}")

    # returncode == 0 但没有 session_id，返回解析后的输出
    logger.warning(f"Hermes CLI 返回成功但无 session_id: reply={reply[:200] if reply else '(空)'}")
    return reply, None, tool_events


# ── 本体智能体结果缓存：同「技能+问题」在短 TTL 内复用上次回答 ──────────
# 治「同一问题问三次每次都重跑 120s」：命中直接返回上次回答，跳过 LLM 推理 + 工具执行。
# 开关/命中窗口/屏蔽名单均来自系统配置（agent.chat.result-cache-* / agent.dots.result-cache-*），
# 经 _resolve_agent_memory_config 的 mem_cfg 传入；默认开启、TTL 300s、不屏蔽任何技能。
_result_cache: dict = {}


def _result_cache_key(username, scope, model, skills, message):
    """结果缓存键：用户 + 作用域 + 模型 + 技能集 + 归一化问题（单事件循环，dict 操作原子）。"""
    norm = re.sub(r"\s+", " ", (message or "").strip())
    return (username or "", scope or "", model or "", tuple(sorted(skills or [])), norm)


def _result_cache_blocked_skills(mem_cfg) -> list[str]:
    """从 mem_cfg 解析结果缓存屏蔽名单（逗号分隔技能名子串）。"""
    raw = (mem_cfg or {}).get("result_cache_blocked_skills") or ""
    return [s.strip() for s in str(raw).split(",") if s.strip()]


def _result_cache_blocked(skills, mem_cfg):
    """命中屏蔽名单（写库/跑批技能需每次重跑）时返回 True，禁用结果缓存。"""
    blocked = _result_cache_blocked_skills(mem_cfg)
    return any(b and b in s for s in skills for b in blocked)


def _result_cache_store(username, scope, model, skills, message, reply, mem_cfg):
    """写入结果缓存，带轻量上限清理（防止长进程缓存无界增长）。"""
    if not ((mem_cfg or {}).get("result_cache_enabled", True) and reply and not _result_cache_blocked(skills, mem_cfg)):
        return
    _result_cache[_result_cache_key(username, scope, model, skills, message)] = (time.monotonic(), reply)
    if len(_result_cache) > 512:
        cutoff = time.monotonic() - float((mem_cfg or {}).get("result_cache_ttl_seconds", 300))
        for k in [k for k, (ts, _) in _result_cache.items() if ts < cutoff]:
            _result_cache.pop(k, None)


@router.post("/chat", response_model=HermesChatResponse)
async def hermes_chat(req: HermesChatRequest, request: Request, auth: dict = Depends(require_auth)):
    """
    与 Hermes 智能体对话
    - 前端可传入 session_id 恢复上下文
    - 支持通过 skills 参数或消息格式 "使用【xxx】技能：" 加载技能
    - 支持传入 ontology_ids 启用本体知识库查询技能（支持多个知识库）
    - 支持传入 model 选择平台模型管理中配置的模型
    - 返回 Hermes 回复和新的 session_id
    - 必须从前端选择模型，不从其他来源读取模型配置
    - Hermes CLI 必须可用
    """
    if not req.message.strip():
        raise HTTPException(status_code=400, detail="消息不能为空")

    # 检查 Hermes CLI 是否可用
    if not _is_hermes_available():
        raise HTTPException(status_code=503, detail="Hermes CLI 不可用，请检查服务配置")

    # 登录用户身份（JWT sub = username）；内部直连旁路时为 None，回落 agent 兜底
    username = (auth or {}).get("sub")
    session_id = req.session_id or _new_session_id()
    # 短时会话 token（服务端签发、不可伪造），供 terminal/execute_code 直连平台 REST 携带身份；
    # scopeRef 登记到会话，供会话结束/删除时撤销作用域
    minted = await _mint_session_token(request, req.datasource_ids)
    session_token = minted[0] if minted else None
    if minted and minted[1]:
        _session_scope_refs[session_id] = minted[1]
    # 单轮唯一 id：用于 chat-session 回写的 clientId（pool 失败回退子进程时两路共用，保证幂等不重复）
    turn_id = uuid.uuid4().hex

    # 解析模型配置：必须从前端传递的 model 参数读取
    if not req.model:
        raise HTTPException(status_code=400, detail="请先选择模型")

    model_config = await _resolve_model_config(req.model)
    if not model_config or not model_config.get("api_key"):
        raise HTTPException(status_code=400, detail=f"模型配置无效: {req.model}，请检查模型管理中的配置")

    logger.info(f"使用用户选择的模型: {model_config.get('model')}, provider_type={model_config.get('provider_type')}")

    # 把对外传入的本体名字解析成本体 ID（名字 → ID；已是 ID 则原样保留）
    resolved_ontology_ids = await _resolve_ontology_ids(req.ontology_names or req.ontology_ids)

    external_servers = await _fetch_external_mcp_servers(username, session_token)
    # 精准控制上下文：仅勾选的外部 MCP 才挂载/注入；mcp_server_names 为 None 时保持旧行为（挂载全部）
    external_servers = _filter_external_servers_by_names(external_servers, req.mcp_server_names)

    # 解析当前服务执行参数（60s 缓存）：并发/记忆/超时/结果缓存/工具 memoization 等。
    # 后续结果缓存、Hermes 池/子进程都复用这一份 mem_cfg，避免重复拉取。
    mem_cfg = await _resolve_agent_memory_config(req.scope or "")
    model_config = {**model_config, "default_reasoning_effort": mem_cfg.get("default_reasoning_effort", _DEFAULT_AGENT_REASONING_EFFORT)}

    # KB 启用状态（后端从工具开关派生：禁用名单覆盖全集=关闭）。关闭时不挂载 ontomind-kb、
    # 不注入 KB 规则——trace 不展示 KB 技能、LLM 不生成 sparql。
    kb_enabled = mem_cfg.get("kb_enabled", True)

    # 解析消息中的技能
    cleaned_message, parsed_skills = parse_skills_from_message(req.message)

    # 合并显式传入的技能和消息中解析的技能
    all_skills = list(set((req.skills or []) + parsed_skills))

    # 若上一轮 agent 发起过澄清，本轮消息即为澄清答案：包装后注入，直接继续上一轮任务
    _pending_clarify_req = _pending_clarify.pop(session_id, None)
    if _pending_clarify_req:
        final_message = (
            f"[系统] 用户对你上一轮澄清问题「{_pending_clarify_req['question']}」的回答是："
            f"「{req.message}」。请结合对话历史中用户上一轮的原始请求，直接按此回答继续执行，"
            f"不要再就同一问题发起澄清。"
        )
    else:
        # 如果有技能，使用清理后的消息；否则使用原始消息
        final_message = cleaned_message if parsed_skills else req.message

    # 当使用技能但没有具体消息内容时，传递默认任务描述
    if all_skills and not final_message.strip():
        final_message = "请根据技能定义开始执行任务"

    # 技能声明的本体绑定（SKILL.md frontmatter 的 metadata.hermes.ontology_name）优先；
    # 否则用前端手动选择的本体（对外 API ontology_names / 前端底部选择器）
    # 读取 SKILL.md 是同步文件 IO，丢线程池避免阻塞事件循环（并发会话不再互相拖慢）。
    skill_bound_names = await asyncio.to_thread(
        _extract_skill_ontology_names, all_skills, username)
    skill_bound_ids = await _resolve_ontology_ids(skill_bound_names)
    effective_ontology_ids = skill_bound_ids or resolved_ontology_ids

    # 本体库是否实际挂载：工具级开关（mcp.kb.enabled / disabled-tools 全禁）开 且 本会话选定了本体。
    # 未选本体时不挂载 ontomind-kb MCP，避免 LLM 在只勾选数据库/外部 MCP 时仍调
    # list_ontologies / sparql_query 查本体库。
    kb_active = kb_enabled and bool(effective_ontology_ids)

    # 只要最终确定了本体库（技能绑定或手动选择）且 KB 启用（工具开关未全部关闭），
    # 就自动添加 ontomind-kb 技能（保证知识库工具可用）。
    if effective_ontology_ids and kb_enabled and "ontomind-kb" not in all_skills:
        all_skills.append("ontomind-kb")

    # KB 关闭（工具全关）时剔除 all_skills 里残留的 ontomind-kb，避免 trace 仍展示 KB 技能、
    # LLM 仍生成 sparql 查询。
    if not kb_enabled and "ontomind-kb" in all_skills:
        all_skills.remove("ontomind-kb")

    # 构建带 MCP 状态提示的消息（KB 关闭时传入 None 跳过 KB 规则注入，外部 MCP schema 仍注入）
    final_message, kb_system_rules = await _build_mcp_aware_message(
        final_message, all_skills, effective_ontology_ids if kb_active else None,
        scope=req.scope or "",
        username=username,
        external_servers=external_servers,
        datasource_names=req.datasource_names,
        datasource_ids=req.datasource_ids,
        session_token=session_token,
    )

    # 清理过期会话（防止内存泄漏）
    _cleanup_expired_sessions()

    # 内存中保存会话历史（先尝试从 Redis 恢复重启前的历史）
    if session_id not in _sessions:
        if not _restore_session(session_id):
            _sessions[session_id] = []
    # 越权防护：会话已归属他人时拒绝写入，防止向他人会话注入消息、借 agent 回复窥探其历史
    _owner = _session_owner.get(session_id)
    if _owner is not None and _owner != "" and _owner != username:
        raise HTTPException(status_code=404, detail="会话不存在")
    _session_owner.setdefault(session_id, username or "")

    _sessions[session_id].append({"role": "user", "content": req.message})
    _session_last_active[session_id] = time.time()
    _persist_session(session_id, req.scope or "")

    # 拍摄技能目录快照，会话结束后对比出自演进新生成/修改的技能，同步到 MinIO
    # （os.walk + stat 全部技能文件，同步执行会阻塞事件循环，丢线程池）
    skills_before = await asyncio.to_thread(_snapshot_skills_dir)

    # ── 结果缓存：同「技能+问题」短 TTL 内复用上次回答，跳过 LLM 推理 + 工具执行 ──
    # 澄清续答（_pending_clarify_req 非空）与屏蔽名单技能不缓存，保证写库/跑批每次真跑。
    if mem_cfg.get("result_cache_enabled", True) and not _pending_clarify_req and not _result_cache_blocked(all_skills, mem_cfg):
        _ck = _result_cache_key(username, req.scope or "", req.model, all_skills, req.message)
        _hit = _result_cache.get(_ck)
        if _hit is not None and time.monotonic() - _hit[0] < float(mem_cfg.get("result_cache_ttl_seconds", 300)):
            _cached_reply = _hit[1]
            if session_id in _sessions:
                _sessions[session_id].append({"role": "assistant", "content": _cached_reply})
                _session_last_active[session_id] = time.time()
                _persist_session(session_id, req.scope or "")
            logger.info(f"[Cache] 结果缓存命中: {len(_cached_reply)} 字符 (skills={all_skills})")
            await _sync_turn_to_chat_session(username, session_id, req.message, _cached_reply,
                                             turn_id)
            return HermesChatResponse(
                reply="（缓存命中：本回答复用自上次同请求结果，TTL 内未重新执行）\n\n" + _cached_reply,
                session_id=session_id,
                cached=True,
            )

    # ── v2 优化路径：持久化 AIAgent 进程池（消除子进程冷启动 ~70s） ──
    if _USE_HERMES_POOL:
        try:
            # 依据上面的 mem_cfg 准备 per-bridge 独立配置目录（provider + MCP Server + 禁用技能名单），
            # 消除全局 config.yaml 并发覆盖：桥进程 AIAgent 的 provider/技能解析依赖 config.yaml，须先写入。
            # 写 config.yaml + 软链 + 扫描 SKILL.md 全是同步文件 IO，丢线程池执行，
            # 避免每轮对话阻塞事件循环、拖慢同进程内其它并发会话。
            bridge_dir = await asyncio.to_thread(
                _prepare_bridge_config, model_config, external_servers, kb_active,
                disabled_skills=mem_cfg.get("disabled_skills"))

            # 构建技能系统提示词（与流式 pool 路径一致，通过 ephemeral_system_prompt 注入）
            skill_system_prompt = kb_system_rules + _current_time_note() + _turn_instruction_suffix(req.scope or "", bool(mem_cfg.get("direct_db_access_enabled", True)))
            if all_skills:
                skill_ctx = await asyncio.to_thread(
                    _get_disk_skill_context, all_skills,
                    include_cli_skills=True, username=username)
                if skill_ctx:
                    skill_system_prompt = kb_system_rules + _current_time_note() + skill_ctx + _turn_instruction_suffix(req.scope or "", bool(mem_cfg.get("direct_db_access_enabled", True)))
            elif (req.scope or "") != "modeling":
                _skill_catalog = await asyncio.to_thread(
                    _build_skill_catalog_hint, username, mem_cfg.get("disabled_skills"))
                if _skill_catalog:
                    skill_system_prompt += "\n\n" + _skill_catalog

            # 注入本会话此前已生成的文件清单 + 小文件内容（MinIO，跨重建可用），
            # 让「把如上报告转 word」这类追问能直接回读之前生成的报告，不再「找不到文件」。
            files_ctx = await _build_session_files_context(session_id, username, req.scope or "")
            if files_ctx:
                skill_system_prompt += "\n\n" + files_ctx

            _pool_tool_events: List = []
            _pool_phase_timing: dict = {}
            # 决策审计 taskId（单次运行 = 一个 uuid），须在对话前生成并随 chat 下发，
            # 让 MCP 写工具决策（INSERT/UPDATE/DELETE）与根/步骤决策共享同一任务流程。
            _pool_run_id = str(uuid.uuid4())
            # 注入分层记忆（摘要 + 萃取事实 + 用户画像 + 跨会话相关记忆）到系统提示词
            _memory_ctx = await _build_memory_context_block(session_id, username, mem_cfg, user_msg=req.message, scope=req.scope or "")
            if _memory_ctx:
                skill_system_prompt += "\n\n" + _memory_ctx
            async with _dots_concurrency_guard(req.scope or ""):
                _pool_chat_start = time.monotonic()  # 决策审计耗时起点：Hermes 实际执行开始（不含前置预处理）
                reply = await _chat_hermes_pool(
                    model_key=req.model,
                    model_config=model_config,
                    message=final_message,
                    session_id=session_id,
                    timeout=int(mem_cfg.get("hermes_timeout_seconds", _HERMES_TIMEOUT_DEFAULT)),
                    ephemeral_system_prompt=skill_system_prompt,
                    mcp_signature=_mcp_signature_with_kb(external_servers, kb_active),
                    disabled_toolsets=mem_cfg.get("disabled_toolsets"),
                    disabled_skills=mem_cfg.get("disabled_skills"),
                    max_iterations=mem_cfg.get("max_iterations"),
                    tool_memoization=(bool(mem_cfg.get("tool_memoization_enabled", True)),
                                     int(mem_cfg.get("tool_memoization_ttl_seconds", 300)),
                                     int(mem_cfg.get("tool_memoization_max_result_chars", 50000))),
                    tool_result_max_chars=int(mem_cfg.get("tool_result_max_chars", _DEFAULT_TOOL_RESULT_MAX_CHARS)),
                    collected_tool_events=_pool_tool_events,
                    phase_timing=_pool_phase_timing,
                    conversation_history=_build_history_for_llm(
                        session_id,
                        max_turns=mem_cfg["max_turns"],
                        max_total_chars=mem_cfg["max_total_chars"],
                        max_single_chars=mem_cfg["max_single_chars"],
                    ),
                    task_id=_pool_run_id,
                    username=username,
                    session_token=session_token or "",
                    hermes_dir=bridge_dir,
                )

            _pool_chat_end = time.monotonic()  # 对话结束时刻（决策埋点用，不含收尾后处理）

            # 结果缓存写入（非空回答才缓存；命中路径已提前返回，此处仅写未命中）
            _result_cache_store(username, req.scope or "", req.model, all_skills, req.message, reply, mem_cfg)

            if session_id in _sessions:
                _sessions[session_id].append({"role": "assistant", "content": reply})
                _session_last_active[session_id] = time.time()
                _persist_session(session_id, req.scope or "")

            # 对外 API 调用方（session_id = 平台 chat-session id）回写历史消息
            await _sync_turn_to_chat_session(username, session_id, req.message, reply,
                                             turn_id)

            # 回合结束：异步折叠摘要 → 萃取事实 → 聚合画像（fire-and-forget，失败降级）
            asyncio.create_task(_post_turn_memory(session_id, username, req.message, reply, effective_ontology_ids, mem_cfg, model_config, scope=req.scope or ""))

            await _sync_skills_to_minio(skills_before, username)

            logger.info(f"[Pool] 非流式对话完成: {len(reply)} 字符")

            # ACTION 决策埋点：记录 SOP 生成的 Skill 在本体智能体中的执行情况（任务流程根决策 + 步骤决策）
            _report_hermes_decision(
                effective_ontology_ids, all_skills, req.message, reply,
                duration_ms=int((_pool_chat_end - _pool_chat_start) * 1000),
                actor_id=username,
                task_id=_pool_run_id,
                model=model_config.get("model"),
                provider=model_config.get("provider") or model_config.get("provider_type"),
                tool_events=_pool_tool_events,
            )
            _report_step_decisions(
                effective_ontology_ids, _pool_run_id, _pool_tool_events, actor_id=username,
                question=req.message, final_answer=reply, phase_timing=_pool_phase_timing,
                datasource_names=req.datasource_names, mcp_server_names=req.mcp_server_names,
                datasource_ids=req.datasource_ids, session_token=session_token,
                model=model_config.get("model"),
                provider=model_config.get("provider") or model_config.get("provider_type"),
            )

            return HermesChatResponse(reply=reply, session_id=session_id)
        except RuntimeError as e:
            logger.error(f"[Pool] 非流式 pool 路径失败，回退子进程: {e}")
        except Exception as e:
            logger.error(f"[Pool] 非流式 pool 异常，回退子进程: {e}", exc_info=True)

    _subproc_chat_start = time.monotonic()  # 决策审计耗时起点：Hermes 实际执行开始（不含前置预处理）
    # 决策审计 taskId（单次运行 = 一个 uuid），须在子进程启动前生成并随 config 头下发，
    # 让 MCP 写工具决策（INSERT/UPDATE/DELETE）与根/步骤决策共享同一任务流程。
    subprocess_run_id = str(uuid.uuid4())
    try:
        reply, hermes_session_id, subprocess_tool_events = await _call_hermes_cli(
            final_message,
            req.session_id,
            all_skills if all_skills else None,
            effective_ontology_ids if kb_active else None,
            model_config,
            external_servers,
            username,
            req.scope or "",
            kb_system_rules,
            task_id=subprocess_run_id,
            kb_enabled=kb_active,
            session_token=session_token,
        )
    except RuntimeError as e:
        logger.error(f"Hermes 调用异常: {e}")
        raise HTTPException(status_code=500, detail=str(e))
    except Exception as e:
        logger.error(f"Hermes 未知异常: {e}", exc_info=True)
        raise HTTPException(status_code=500, detail=f"Hermes 调用失败: {str(e)}")

    _subproc_chat_end = time.monotonic()  # 对话结束时刻（决策埋点用，不含收尾后处理）

    # 结果缓存写入（子进程回退路径与 pool 路径一致）
    _result_cache_store(username, req.scope or "", req.model, all_skills, req.message, reply, mem_cfg)

    if session_id in _sessions:
        _sessions[session_id].append({"role": "assistant", "content": reply})
        _session_last_active[session_id] = time.time()
        _persist_session(session_id, req.scope or "")

    # 对外 API 调用方（session_id = 平台 chat-session id）回写历史消息
    await _sync_turn_to_chat_session(username, session_id, req.message, reply,
                                     turn_id)

    await _sync_skills_to_minio(skills_before, username)

    # ACTION 决策埋点：记录 SOP 生成的 Skill 在本体智能体中的执行情况（任务流程根决策 + 步骤决策）
    _report_hermes_decision(
        effective_ontology_ids, all_skills, req.message, reply,
        duration_ms=int((_subproc_chat_end - _subproc_chat_start) * 1000),
        actor_id=username,
        task_id=subprocess_run_id,
        model=model_config.get("model"),
        provider=model_config.get("provider") or model_config.get("provider_type"),
        tool_events=subprocess_tool_events,
    )
    _report_step_decisions(
        effective_ontology_ids, subprocess_run_id, subprocess_tool_events, actor_id=username,
        question=req.message, final_answer=reply, phase_timing=None,
        datasource_names=req.datasource_names, mcp_server_names=req.mcp_server_names,
        datasource_ids=req.datasource_ids, session_token=session_token,
        model=model_config.get("model"),
        provider=model_config.get("provider") or model_config.get("provider_type"),
    )

    return HermesChatResponse(
        reply=reply,
        session_id=hermes_session_id or session_id,
    )




@router.get("/sessions/{session_id}")
async def get_session(session_id: str, auth: dict = Depends(require_auth)):
    """获取会话历史（仅会话归属人可读，防止越权读取他人对话内容）"""
    if session_id not in _sessions and not _restore_session(session_id):
        raise HTTPException(status_code=404, detail="会话不存在")
    # 越权防护：会话已记录归属人时，仅归属人可读；无归属记录（内部直连/进程重启后未恢复）回退旧行为
    owner = _session_owner.get(session_id)
    requester = (auth or {}).get("sub")
    if owner is not None and owner != "" and owner != requester:
        raise HTTPException(status_code=404, detail="会话不存在")
    return {"session_id": session_id, "messages": _sessions[session_id]}


@router.delete("/sessions/{session_id}")
async def delete_session(session_id: str, auth: dict = Depends(require_auth), scope: Optional[str] = None):
    """删除会话（含 agent 侧分层记忆 + 画像溯源清理）；仅归属人可删，防止跨用户删除"""
    # 越权防护：与 get_session 一致，会话存在且已记录归属人时，仅归属人可删除
    if session_id in _sessions or _restore_session(session_id):
        owner = _session_owner.get(session_id)
        requester = (auth or {}).get("sub")
        if owner is not None and owner != "" and owner != requester:
            raise HTTPException(status_code=404, detail="会话不存在")
    _sessions.pop(session_id, None)
    _session_last_active.pop(session_id, None)
    _session_owner.pop(session_id, None)
    # 撤销会话数据源作用域（使已签发范围化 token 立即失效）；fire-and-forget，不阻断删除
    scope_ref = _session_scope_refs.pop(session_id, None)
    if scope_ref:
        try:
            await _get_server_client().revoke_session_scope(scope_ref)
        except Exception:
            pass
    _delete_session_from_redis(session_id)
    _pending_clarify.pop(session_id, None)
    _session_files_cache.pop(session_id, None)
    _session_summaries.pop(session_id, None)
    _session_facts.pop(session_id, None)
    # 删除 Redis 中的摘要与事实（fire-and-forget）
    try:
        r = _get_session_redis()
        if r:
            r.delete(_summary_redis_key(session_id), _facts_redis_key(session_id))
    except Exception:
        pass
    # 画像溯源：移除该会话对画像偏好/事实条目的贡献
    _purge_session_from_profile((auth or {}).get("sub"), session_id, scope=scope or "")
    # 长期记忆溯源：移除该会话写入的跨会话片段
    _purge_session_from_episodic((auth or {}).get("sub"), session_id, scope=scope or "")
    return {"ok": True}


@router.get("/profile")
async def get_agent_profile(auth: dict = Depends(require_auth), scope: Optional[str] = None):
    """查看当前用户画像：语义偏好（含冲突备查）+ 常用本体 + 最近活跃时间。"""
    username = (auth or {}).get("sub")
    ns = _memory_namespace(username, scope or "")
    if not ns:
        return {"username": username, "preferences": [], "top_ontologies": {}, "last_active": None}
    p = _get_user_profile(ns)
    prefs = []
    raw_prefs = p.get("preferences") or {}
    if isinstance(raw_prefs, dict):
        for key, e in raw_prefs.items():
            if not isinstance(e, dict):
                continue
            # 冲突归档：新版为 conflicts 列表，旧版单槽 conflict 兼容迁移
            conflicts = e.get("conflicts")
            if not isinstance(conflicts, list):
                conflicts = [e.get("conflict")] if e.get("conflict") else []
            ftype, _, subject = key.partition(":")
            prefs.append({
                "type": ftype,
                "subject": subject,
                "value": e.get("value"),
                "confidence": e.get("confidence"),
                "count": int(e.get("count", 0) or 0),
                "sessions": (list(e["sessions"].keys()) if isinstance(e.get("sessions"), dict)
                             else e.get("sessions") or []),
                "updated_at": e.get("updated_at"),
                "conflicts": conflicts,
            })
    prefs.sort(key=lambda x: int(x.get("updated_at") or 0), reverse=True)
    # 常用本体：键是 instanceId（UUID），对外展示前解析成「租户 / 名称」人类可读名；未命中回退原 ID
    top_display: dict = {}
    raw_top = p.get("top_ontologies") or {}
    if isinstance(raw_top, dict):
        for oid, cnt in raw_top.items():
            name = await _resolve_ontology_id_to_name(oid) or oid
            top_display[name] = int(cnt or 0)
    return {
        "username": username,
        "preferences": prefs,
        "top_ontologies": top_display,
        "last_active": p.get("last_active"),
    }


@router.delete("/profile")
async def delete_agent_profile(auth: dict = Depends(require_auth), scope: Optional[str] = None):
    """删除当前用户画像（清空语义偏好 + 常用本体 + 跨会话片段），用于隐私清除。"""
    ns = _memory_namespace((auth or {}).get("sub"), scope or "")
    if ns:
        _user_profiles.pop(ns, None)
        _clear_episodic((auth or {}).get("sub"), scope=scope or "")
        try:
            r = _get_session_redis()
            if r:
                r.delete(_profile_redis_key(ns))
        except Exception:
            pass
    return {"ok": True}


@router.delete("/profile/preferences/{subject}")
async def delete_agent_profile_preference(subject: str, auth: dict = Depends(require_auth), scope: Optional[str] = None):
    """删除画像中的某条偏好/事实（按 subject 匹配，可含 type 前缀），用于纠正/撤回记忆。"""
    ns = _memory_namespace((auth or {}).get("sub"), scope or "")
    subject = (subject or "").strip()
    if not ns or not subject:
        raise HTTPException(status_code=400, detail="subject 不能为空")
    p = _get_user_profile(ns)
    prefs = p.get("preferences") or {}
    removed = 0
    if isinstance(prefs, dict):
        for key in list(prefs.keys()):
            if key == subject or key.partition(":")[2] == subject:
                prefs.pop(key, None)
                removed += 1
    p["preferences"] = prefs
    _user_profiles[ns] = p
    _persist_user_profile(ns, scope or "")
    return {"ok": True, "removed": removed}


@router.put("/profile/preferences/{subject}")
async def update_agent_profile_preference(subject: str, payload: dict = Body(...),
                                          auth: dict = Depends(require_auth), scope: Optional[str] = None):
    """编辑画像条目内容（手动纠正记忆）：按 type+subject 精确定位，改值并清空冲突归档。"""
    ns = _memory_namespace((auth or {}).get("sub"), scope or "")
    subject = (subject or "").strip()
    if not ns or not subject:
        raise HTTPException(status_code=400, detail="subject 不能为空")
    ftype = str((payload or {}).get("type") or "").strip()
    new_value = str((payload or {}).get("value") or "").strip()
    if not new_value:
        raise HTTPException(status_code=400, detail="value 不能为空")
    p = _get_user_profile(ns)
    prefs = p.get("preferences") or {}
    updated = 0
    if isinstance(prefs, dict):
        want_key = f"{ftype}:{subject}" if ftype else None
        for key in list(prefs.keys()):
            match = (key == want_key) if want_key else (key == subject or key.partition(":")[2] == subject)
            if not match:
                continue
            entry = prefs[key]
            if not isinstance(entry, dict):
                continue
            entry["value"] = new_value
            entry.pop("conflict", None)   # 手动纠正后清空冲突归档（兼容旧版单槽）
            entry.pop("conflicts", None)
            entry["updated_at"] = int(time.time())
            updated += 1
    p["preferences"] = prefs
    _user_profiles[ns] = p
    _persist_user_profile(ns, scope or "")
    return {"ok": True, "updated": updated}


async def _get_first_active_model_config() -> Optional[dict]:
    """获取平台第一个活跃模型提供商的配置（用于初始化 Hermes 默认模型）"""
    try:
        config = get_settings()
        client = ServerApiClient(config)
        result = await client._request("GET", "/model-providers")
        providers = result.get("data", result) if isinstance(result, dict) else result

        if not isinstance(providers, list):
            return None

        for provider in providers:
            status = provider.get("status", "").upper()
            if status != "ACTIVE":
                continue

            api_url = provider.get("apiUrl", "").rstrip("/")
            api_key = provider.get("apiKey", "")
            provider_id = provider.get("id", "")
            auth_scheme = provider.get("authScheme", "BEARER")

            if not api_key:
                continue

            # 清理 API URL：去掉 /chat/completions 或 /responses 接口后缀，统一归一到 OpenAI 兼容 base URL
            for _suffix in ("/chat/completions", "/responses"):
                if api_url.endswith(_suffix):
                    api_url = api_url[: -len(_suffix)]
                    break

            # 获取该 provider 的第一个模型（跳过 embedding 模型，避免被误当默认对话模型）
            models_result = await client._request("GET", f"/model-providers/{provider_id}/models")
            models = models_result.get("data", models_result) if isinstance(models_result, dict) else models_result

            if isinstance(models, list) and len(models) > 0:
                chosen = next(
                    (m for m in models if isinstance(m, dict) and not _is_embedding_model(m)),
                    None,
                )
                if chosen is None:
                    continue  # 该供应商只有 embedding 模型，不作为默认对话模型候选
                model_id = chosen.get("modelId", chosen.get("model_id", ""))

                # 思考开关/强度 + 温度/最大输出，来自模型管理页（camelCase 字段，与 Java ModelConfig 对齐）
                _max_tokens = chosen.get("maxTokens")
                try:
                    _max_tokens = int(_max_tokens) if _max_tokens is not None else None
                except (TypeError, ValueError):
                    _max_tokens = None
                _temperature = chosen.get("temperature")
                try:
                    _temperature = float(_temperature) if _temperature is not None else None
                except (TypeError, ValueError):
                    _temperature = None
                _thinking_enabled = chosen.get("thinkingEnabled")
                _reasoning_effort = str(chosen.get("reasoningEffort") or "").strip() or None

                logger.info(f"获取默认模型配置: provider={provider.get('name')}, model={model_id}")
                return {
                    "model": model_id,
                    "api_key": api_key,
                    "api_base": api_url,
                    "provider_type": provider.get("type", "CUSTOM"),
                    "auth_scheme": auth_scheme,
                    "model_key": f"{provider_id}::{model_id}",
                    "ignore_ssl_errors": bool(provider.get("ignoreSslErrors", False)),
                    "max_tokens": _max_tokens,
                    "temperature": _temperature,
                    "thinking_enabled": _thinking_enabled,
                    "reasoning_effort": _reasoning_effort,
                }

        return None

    except Exception as e:
        logger.error(f"获取默认模型配置失败: {e}")
        return None


# Hermes 是否已初始化默认模型
_hermes_initialized = False
_hermes_init_lock = asyncio.Lock()  # 防止并发重复初始化


def _cleanup_expired_sessions():
    """清理过期会话，防止内存泄漏。

    按 _session_last_active 精确判断会话是否空闲超过 _SESSION_MAX_AGE_SECONDS（1 小时）。
    原实现 `now - _SESSION_MAX_AGE_SECONDS > 0`（now 为 Unix 时间戳，恒为真）会把所有
    非空会话（含并发请求中、尚未回写 assistant 回复的会话）误删，导致 hermes_chat 里
    `_sessions[session_id]` 追加 assistant 回复时 KeyError。改为依赖最后活跃时间。
    """
    now = time.time()
    expired = [
        sid for sid, ts in _session_last_active.items()
        if now - ts > _SESSION_MAX_AGE_SECONDS
    ]
    for sid in expired:
        _sessions.pop(sid, None)
        _session_last_active.pop(sid, None)
        _session_owner.pop(sid, None)
        _pending_clarify.pop(sid, None)
        _session_files_cache.pop(sid, None)
        _session_summaries.pop(sid, None)
        _session_facts.pop(sid, None)
    # 简单策略：超过最大数量的会话直接清理最久未活跃的
    if len(_sessions) > 100:
        sorted_sessions = sorted(
            _session_last_active.items(),
            key=lambda x: x[1],
            reverse=True,
        )
        for sid, _ in sorted_sessions[100:]:
            _sessions.pop(sid, None)
            _session_last_active.pop(sid, None)
            _session_owner.pop(sid, None)
            _pending_clarify.pop(sid, None)
            _session_files_cache.pop(sid, None)
            _session_summaries.pop(sid, None)
            _session_facts.pop(sid, None)
    if expired:
        logger.info(f"[Session] 清理了 {len(expired)} 个过期会话，剩余 {len(_sessions)} 个")


async def _init_hermes_default_model() -> bool:
    """初始化 Hermes 默认模型配置（从平台模型管理读取）

    在服务启动时调用，包含：
    1. 检查 Hermes 版本（过旧则输出升级指南）
    2. 写入模型配置到 config.yaml
    3. 注册 MCP Server（兜底 config.yaml 解析 bug）
    4. 预热 CLI 技能缓存
    5. 预热 Agent 进程池

    使用 asyncio.Lock 防止并发重复初始化（如 startup warmup 和 /status 同时触发）。
    """
    global _hermes_initialized

    if _hermes_initialized:
        return True

    # 使用 lock 防止并发重复初始化
    async with _hermes_init_lock:
        # Double-check：获取锁后可能已被其他协程初始化
        if _hermes_initialized:
            return True

        if not _is_hermes_available():
            logger.warning("Hermes CLI 未安装，跳过默认模型初始化")
            return False

        model_config = await _get_first_active_model_config()
        if not model_config:
            logger.warning("未找到活跃的模型提供商，无法初始化 Hermes 默认模型")
            return False
        try:
            _cfg_for_warmup = await _resolve_agent_memory_config("")
            model_config = {**model_config,
                            "default_reasoning_effort": _cfg_for_warmup.get("default_reasoning_effort", _DEFAULT_AGENT_REASONING_EFFORT)}
        except Exception:
            pass

        # 默认不挂载任何外部 MCP（精准控制上下文：仅当用户在 chat 勾选后才挂载，避免启动即加载全部外部服务），
        # 本体库也未选择 → 不挂载 ontomind-kb（与请求路径 kb_active=False 同口径）。
        _write_hermes_config(model_config, [], kb_enabled=False)

        # 清空上次运行残留的 per-bridge 配置目录（bridges/ 下按签名生成的隔离目录，terminate 不主动删，
        # 启动时统一回收，避免跨重启积累 + 残留过期 api_key 的 config）。
        _bridges_root = os.path.join(os.path.expanduser("~"), ".hermes", "bridges")
        if os.path.isdir(_bridges_root):
            try:
                shutil.rmtree(_bridges_root)
            except Exception:
                pass

        # 预热 CLI 技能缓存（避免首次请求时触发 hermes skills list 阻塞）
        t0 = time.monotonic()
        _get_cli_skill_names(force_refresh=True)
        t1 = time.monotonic()
        logger.info(f"[启动] Hermes 技能缓存预热完成: {(t1 - t0)*1000:.0f}ms")

        # 预热持久化 Agent 进程池：提前初始化 AIAgent，避免首次请求等待 6-10s
        if _USE_HERMES_POOL:
            try:
                t_pool = time.monotonic()
                # 使用与请求路径一致的 model_key 格式（providerId::modelId）
                model_key = model_config.get('model_key', f"{model_config.get('model', '')}@{model_config.get('api_base', '')}")
                pool = get_hermes_pool()
                _warmup_dir = _prepare_bridge_config(model_config, [], False)
                init_result = await pool.init_agent(model_key, model_config, mcp_signature=_mcp_signature_with_kb([], False),
                                                    hermes_dir=_warmup_dir)
                t_pool2 = time.monotonic()
                cached = init_result.get("cached", False)
                logger.info(
                    f"[启动] Agent 进程池预热完成: {int((t_pool2 - t_pool) * 1000)}ms, "
                    f"tools={init_result.get('tool_count', 0)}, cached={cached}"
                )
            except Exception as e:
                logger.warning(f"[启动] Agent 进程池预热失败（非致命，首次请求时将懒初始化）: {e}")

        _hermes_initialized = True
        logger.info(f"Hermes 默认模型已初始化: {model_config.get('model')}")
        return True


@router.get("/status")
async def hermes_status():
    """检查 Hermes 是否可用

    只有两种状态：
    - 可用：Hermes CLI 已安装 且 平台有活跃的模型提供商
    - 不可用：否则

    注意：此端点不再阻塞等待 Agent 进程池预热。
    预热在后台进行，首次对话请求时会自动懒初始化。
    """
    # 检查平台模型管理是否有活跃的模型提供商
    model_config = await _get_first_active_model_config()
    if not model_config:
        return {
            "available": False,
            "error": "平台模型管理中没有活跃的模型提供商，请先在「模型管理」中配置模型"
        }

    # 检查 Hermes CLI 是否可用
    if not _is_hermes_available():
        return {
            "available": False,
            "error": "Hermes CLI 未安装，请检查 Docker 构建配置"
        }

    # 触发初始化（非阻塞：如果已在初始化中则跳过，如果已初始化则立即返回）
    if not _hermes_initialized and not _hermes_init_lock.locked():
        # 后台启动初始化，不阻塞 status 响应
        asyncio.create_task(_init_hermes_default_model())

    return {
        "available": True
    }


def _parse_skill_markdown(file_path: str) -> Optional[dict]:
    """解析 SKILL.md 文件，提取元数据和描述

    提取策略：
    1. 从 YAML frontmatter 提取 name 和 description
    2. 如果 frontmatter 中没有 description 或为空，从正文中提取第一个段落作为描述
    3. 正文提取优先级：第一个 ## 之前的段落 > 第一个非标题非空行
    """
    try:
        with open(file_path, 'r', encoding='utf-8') as f:
            content = f.read()

        # 解析 YAML frontmatter
        frontmatter_desc = ''
        body_content = content
        metadata = {}
        if content.startswith('---'):
            parts = content.split('---', 2)
            if len(parts) >= 3:
                frontmatter = parts[1].strip()
                body_content = parts[2].strip()

                # 简单解析 YAML frontmatter
                for line in frontmatter.split('\n'):
                    stripped = line.strip()
                    if not stripped or stripped.startswith('#'):
                        continue
                    # 跳过嵌套属性行（缩进的行）
                    if line.startswith('  ') or line.startswith('\t'):
                        continue
                    if ':' in line:
                        key, value = line.split(':', 1)
                        metadata[key.strip()] = value.strip().strip('"').strip("'")

                frontmatter_desc = metadata.get('description', '')

        # 如果 frontmatter 有描述，直接使用
        if frontmatter_desc:
            result = {
                'name': metadata.get('name', ''),
                'description': frontmatter_desc,
            }
            if metadata.get('version'):
                result['version'] = metadata['version']
            if metadata.get('category'):
                result['category'] = metadata['category']
            return result

        # 否则从正文中提取描述
        body_desc = _extract_description_from_body(body_content)
        if metadata.get('name') or body_desc:
            result = {
                'name': metadata.get('name', ''),
                'description': body_desc,
            }
            if metadata.get('version'):
                result['version'] = metadata['version']
            if metadata.get('category'):
                result['category'] = metadata['category']
            return result

        return None
    except Exception as e:
        logger.warning(f"解析技能文件失败 {file_path}: {e}")
        return None


def _extract_description_from_body(body: str) -> str:
    """从 SKILL.md 正文中提取描述摘要

    提取逻辑：
    1. 收集第一个 ## 之前的所有段落文本
    2. 跳过一级标题（# 开头的行）
    3. 跳过代码块、列表等非段落内容
    4. 取前 200 字符作为描述
    """
    lines = body.split('\n')
    paragraphs = []
    current_paragraph = []
    in_code_block = False

    for line in lines:
        # 遇到第一个 ## 标题就停止
        if line.startswith('## ') and not in_code_block:
            break

        # 代码块标记
        if line.strip().startswith('```'):
            in_code_block = not in_code_block
            continue
        if in_code_block:
            continue

        stripped = line.strip()

        # 跳过一级标题
        if stripped.startswith('# ') and not stripped.startswith('## '):
            # 如果当前有段落内容，先保存
            if current_paragraph:
                text = ' '.join(current_paragraph).strip()
                if text:
                    paragraphs.append(text)
                current_paragraph = []
            continue

        # 跳过空行（段落分隔符）
        if not stripped:
            if current_paragraph:
                text = ' '.join(current_paragraph).strip()
                if text:
                    paragraphs.append(text)
                current_paragraph = []
            continue

        # 跳过纯列表项行
        if stripped.startswith('- ') or stripped.startswith('* ') or re.match(r'^\d+\.', stripped):
            continue

        # 收集段落文本
        # 去掉行内代码标记，保留文字
        clean_line = re.sub(r'`[^`]+`', lambda m: m.group(0)[1:-1], stripped)
        current_paragraph.append(clean_line)

    # 处理最后一个段落
    if current_paragraph:
        text = ' '.join(current_paragraph).strip()
        if text:
            paragraphs.append(text)

    # 合并所有段落，取前 200 字符
    if paragraphs:
        full_desc = ' '.join(paragraphs)
        if len(full_desc) > 200:
            return full_desc[:197] + '...'
        return full_desc

    return ''


def _enrich_cli_skills_with_descriptions(skills: List[HermesSkill]):
    """为 CLI 获取的技能补充真实描述（从磁盘 SKILL.md 文件提取）

    CLI skills list 只返回 name/category/source，description 是占位符。
    此函数遍历 Hermes skills 目录，按技能名匹配 SKILL.md 并提取描述。
    """
    # 建立 skills 目录到 SKILL.md 的映射
    skills_paths = [
        os.path.expanduser("~/.hermes/skills"),
        os.path.expanduser("~/.local/share/hermes/skills"),
    ]

    # 收集所有 SKILL.md 文件路径
    skill_md_map: dict[str, str] = {}  # skill_name -> file_path
    for skills_dir in skills_paths:
        if not os.path.isdir(skills_dir):
            continue
        for root, _dirs, files in os.walk(skills_dir):
            for fname in files:
                if fname.upper() == 'SKILL.MD':
                    skill_path = os.path.join(root, fname)
                    # 从目录名或 SKILL.md 内容推断技能名
                    metadata = _parse_skill_markdown(skill_path)
                    if metadata and metadata.get('name'):
                        skill_md_map[metadata['name']] = skill_path
                    else:
                        # 回退：用父目录名作为技能名
                        parent_dir = os.path.basename(os.path.dirname(skill_path))
                        if parent_dir:
                            skill_md_map[parent_dir] = skill_path

    # 为 CLI 技能补充描述
    for skill in skills:
        if skill.description and not skill.description.startswith('Hermes '):
            continue  # 已有真实描述，跳过

        skill_path = skill_md_map.get(skill.name)
        if skill_path:
            metadata = _parse_skill_markdown(skill_path)
            if metadata and metadata.get('description'):
                skill.description = metadata['description']


def _fetch_hermes_skills_via_cli() -> List[HermesSkill]:
    """通过 Hermes CLI 获取已安装的技能列表"""
    skills = []
    try:
        # 检查 hermes 是否可用
        hermes_path = _find_hermes_path()
        if not hermes_path:
            logger.warning("未找到 Hermes CLI，跳过 CLI 技能获取")
            return skills

        # 调用 hermes skills list 命令
        result = subprocess.run(
            [hermes_path, "skills", "list"],
            capture_output=True,
            text=True,
            timeout=30,
        )

        if result.returncode != 0:
            logger.warning(f"Hermes skills list 命令失败: {result.stderr}")
            return skills

        output = result.stdout
        # 解析表格格式的输出
        # Hermes 使用 Unicode 表格: ┃ 作为表头分隔, │ 作为数据行分隔
        # 也兼容 ASCII | 格式
        lines = output.strip().split('\n')
        in_table = False
        for line in lines:
            line = line.strip()
            # 检测表格开始 (Unicode ┃ 或 ASCII | )
            if ('┃' in line and 'Name' in line) or ('| Name' in line):
                in_table = True
                continue
            # 跳过分隔行 (━ 或 ---)
            if in_table and ('━' in line or '|---' in line or '┡' in line or '┗' in line):
                continue
            # 跳过统计行 (最后一行 "0 hub-installed, 68 builtin, 1 local")
            if 'hub-installed' in line:
                continue
            # 解析数据行 (│ 或 | 分隔)
            if in_table and ('│' in line or (line.startswith('|') and line.endswith('|'))):
                # 使用 │ 或 | 作为分隔符
                sep = '│' if '│' in line else '|'
                parts = [p.strip() for p in line.split(sep)]
                if len(parts) >= 5:
                    name = parts[1]
                    category = parts[2] if parts[2] else "其他"
                    source = parts[3] if parts[3] else "builtin"
                    if name and name != "Name":
                        skills.append(HermesSkill(
                            name=name,
                            category=category,
                            source=source,
                            description=f"Hermes {category} 技能 ({source})",
                        ))

        logger.info(f"通过 Hermes CLI 获取到 {len(skills)} 个技能")

        # 补充 CLI 技能的描述（从磁盘 SKILL.md 提取真实描述）
        if skills:
            _enrich_cli_skills_with_descriptions(skills)

    except subprocess.TimeoutExpired:
        logger.warning("Hermes skills list 命令超时")
    except Exception as e:
        logger.warning(f"获取 Hermes CLI 技能失败: {e}")

    return skills


async def _fetch_mcp_tools_from_server() -> List[HermesSkill]:
    """从 Java 后端获取 MCP 工具列表作为 Hermes 技能"""
    skills = []
    try:
        config = get_settings()
        mcp_base_url = config.server_api_url.replace("/api/v1", "")
        mcp_timeout = httpx.Timeout(15.0, connect=5.0)
        async with httpx.AsyncClient(
            base_url=mcp_base_url,
            timeout=mcp_timeout,
        ) as http_client:
            response = await http_client.get("/mcp/tools/list")
            if response.status_code == 200:
                data = response.json()
                tools = data.get("tools", [])
                for tool in tools:
                    skill_name = tool.get("name", "")
                    if skill_name:
                        skills.append(HermesSkill(
                            name=skill_name,
                            category="MCP工具",
                            source="mcp_server",
                            description=tool.get("description", ""),
                        ))
                logger.info(f"从 MCP Server 获取到 {len(skills)} 个工具")
    except Exception as e:
        logger.warning(f"获取 MCP 工具失败: {e}")

    return skills


def _compose_skill_identity(metadata: dict) -> str:
    """将 SKILL.md 的 name + version 合成为唯一标识名

    规则：
    - 如果 YAML 中有 version 字段，返回 name_v{version}（如 product-recommendation-process_v1_7_0）
    - 如果 YAML 中没有 version 字段，返回原始 name
    - 如果 name 本身已包含版本后缀（如 _v1_7_0），则不再追加
    """
    name = metadata.get('name', '')
    version = metadata.get('version', '')
    if not name:
        return name
    # name 中已包含版本后缀（如 _v1_7_0 / _v1.7.0），或重命名计数后缀（如 _v2），直接返回
    if re.search(r'_v\d+[_.]\d+', name) or re.search(r'_v\d+$', name):
        return name
    # 有 version 字段时，追加版本后缀
    if version:
        # 将 version 中的点号替换为下划线以匹配目录命名风格（1.7.0 -> 1_7_0）
        version_suffix = version.replace('.', '_')
        return f"{name}_v{version_suffix}"
    return name


def _scan_hermes_skills_from_disk(username: Optional[str] = None) -> List[HermesSkill]:
    """从磁盘扫描 Hermes 技能（按名称+版本去重，同名不同版本视为不同技能）。

    默认/内置技能（共享）+ 当前用户上传技能（隔离）一并扫描：
    - 共享目录：~/.hermes/skills、~/.local/share/hermes/skills
    - 用户目录：~/.hermes/user-skills/{username_key}（仅当 username 非空）
    """
    skills: List[HermesSkill] = []
    seen_keys: set = set()  # 用于去重：key = name 或 name_v{version}

    user_dir = _user_skills_dir(username)
    # 用户目录优先扫描：同名时用户上传副本应覆盖共享副本（与执行期 _resolve_skill_dir_scoped
    # 「先用户目录后共享目录」的解析顺序一致），否则用户上传会被共享技能遮挡
    scan_dirs = ([user_dir] if user_dir else []) + list(_DEFAULT_SKILLS_DIRS)

    any_exists = False
    for skills_dir in scan_dirs:
        if not os.path.isdir(skills_dir):
            continue
        any_exists = True
        # 用户目录下的是本人通过网页上传的技能，标记 source=user 供前端在「技能市场」单独归类
        is_user_dir = bool(user_dir) and os.path.abspath(skills_dir) == os.path.abspath(user_dir)
        source = 'user' if is_user_dir else 'builtin'
        logger.info(f"扫描 Hermes skills 目录: {skills_dir} (source={source})")

        # 存量自愈：历史 ZIP 若因根级杂项未扁平化，SKILL.md 会落在子目录导致按上传名搜不到。
        # 扫描前尝试提升到技能根目录（幂等，仅在唯一候选时动作）。
        if is_user_dir:
            try:
                for entry in os.listdir(skills_dir):
                    if entry.startswith('.'):
                        continue
                    entry_path = os.path.join(skills_dir, entry)
                    root_skill_md = os.path.join(entry_path, "SKILL.md")
                    if os.path.isdir(entry_path) and not os.path.isfile(root_skill_md):
                        _flatten_skill_dir_if_needed(entry_path)
                        # 提升成功后把 name 对齐目录名（与上传口径一致），确保按上传名可搜
                        if os.path.isfile(root_skill_md):
                            try:
                                original_mtime = os.path.getmtime(root_skill_md)
                            except OSError:
                                original_mtime = None
                            _update_skill_md_name(entry_path, entry)
                            # 改名会刷新 mtime，还原为原始上传时间，避免自愈把旧技能顶到「最新上传」
                            if original_mtime is not None:
                                try:
                                    os.utime(root_skill_md, (original_mtime, original_mtime))
                                except OSError:
                                    pass
            except OSError as e:
                logger.warning(f"用户技能目录自愈扁平化失败: {e}")

        # 遍历目录结构: skills/{category}/{skill_name}/SKILL.md
        try:
            for category_name in os.listdir(skills_dir):
                if category_name.startswith('.'):
                    continue

                category_path = os.path.join(skills_dir, category_name)
                if not os.path.isdir(category_path):
                    continue

                # 检查是否是技能目录（直接包含 SKILL.md）
                skill_md = os.path.join(category_path, 'SKILL.md')
                if os.path.exists(skill_md):
                    metadata = _parse_skill_markdown(skill_md)
                    if metadata and metadata.get('name'):
                        skill_name = _compose_skill_identity(metadata)
                        # 去重：如果已存在同名同版本技能，跳过
                        if skill_name not in seen_keys:
                            seen_keys.add(skill_name)
                            # 用户目录是扁平结构（user-skills/{name}/SKILL.md），目录名不是分类：
                            # 优先用 SKILL.md frontmatter 的 category，缺省归入「其他」
                            category = (metadata.get('category') or '其他') if is_user_dir else category_name
                            skills.append(HermesSkill(
                                name=skill_name,
                                category=category,
                                source=source,
                                description=metadata.get('description', ''),
                                updated_at=_file_mtime_iso(skill_md),
                            ))
                        else:
                            logger.debug(f"跳过重复技能: {skill_name} (目录: {category_name})")
                    continue

                # 否则遍历子目录
                for sub_skill_name in os.listdir(category_path):
                    if sub_skill_name.startswith('.'):
                        continue

                    skill_path = os.path.join(category_path, sub_skill_name)
                    if not os.path.isdir(skill_path):
                        continue

                    skill_md = os.path.join(skill_path, 'SKILL.md')
                    if os.path.exists(skill_md):
                        metadata = _parse_skill_markdown(skill_md)
                        if metadata and metadata.get('name'):
                            skill_name = _compose_skill_identity(metadata)
                            # 去重：如果已存在同名同版本技能，跳过
                            if skill_name not in seen_keys:
                                seen_keys.add(skill_name)
                                category = (metadata.get('category') or '其他') if is_user_dir else category_name
                                skills.append(HermesSkill(
                                    name=skill_name,
                                    category=category,
                                    source=source,
                                    description=metadata.get('description', ''),
                                    updated_at=_file_mtime_iso(skill_md),
                                ))
                            else:
                                logger.debug(f"跳过重复技能: {skill_name} (目录: {category_name}/{sub_skill_name})")
        except Exception as e:
            logger.error(f"扫描技能目录失败: {e}")

    if not any_exists:
        logger.warning("Hermes skills 目录不存在")

    logger.info(f"扫描完成，共发现 {len(skills)} 个唯一技能")
    return skills


_skill_catalog_cache: dict = {}
_SKILL_CATALOG_CACHE_TTL = 60


def _build_skill_catalog_hint(username: Optional[str] = None,
                              disabled_skills: Optional[list] = None,
                              max_skills: int = 100,
                              max_chars: int = 6000) -> str:
    """构建紧凑的磁盘技能目录提示（名称+分类+短描述+相对 SKILL.md 路径）。

    解决 Hermes skills_list 只看到 CLI 技能、模型被迫用 terminal `ls` 逐轮翻技能目录的问题。
    仅在用户本轮未显式选技能时注入（选技能时已注入完整 SKILL.md 正文）。结果 60s 缓存，
    避免每轮重复解析几十个技能目录。
    """
    disabled_tuple = tuple(sorted(str(x).strip() for x in (disabled_skills or []) if str(x).strip()))
    cache_key = (username or "", disabled_tuple, max_skills, max_chars)
    _now = time.monotonic()
    _hit = _skill_catalog_cache.get(cache_key)
    if _hit is not None and (_now - _hit[0]) < _SKILL_CATALOG_CACHE_TTL:
        return _hit[1]
    _result = _build_skill_catalog_hint_uncached(username, disabled_tuple, max_skills, max_chars)
    _skill_catalog_cache[cache_key] = (_now, _result)
    return _result


def _build_skill_catalog_hint_uncached(username: Optional[str],
                                       disabled_skills: tuple,
                                       max_skills: int,
                                       max_chars: int) -> str:
    try:
        skills = _scan_hermes_skills_from_disk(username)
    except Exception as e:
        logger.warning(f"[技能目录] 扫描磁盘技能失败，跳过注入: {e}")
        return ""
    if not skills:
        return ""
    home = os.path.expanduser("~")
    try:
        ordered = sorted(skills, key=lambda x: ((x.category or ""), x.name or ""))
    except Exception:
        ordered = list(skills)
    lines = [
        "【可用技能目录（紧凑索引）】需要某技能时按下列相对路径用 read_file 读取 SKILL.md"
        "（路径相对 $HOME：`~/.hermes/skills/<分类>/<技能>/SKILL.md`），也可直接使用技能里的脚本；"
        "不要用 terminal `ls` 遍历技能目录。未列出时用 search_files 查找 SKILL.md。"
    ]
    disabled_set = set(disabled_skills or ())
    total = len(lines[0])
    shown = 0
    for sk in ordered:
        name = str(getattr(sk, "name", "") or "").strip()
        if not name or name == "ontomind-kb":
            continue
        base_name = re.sub(r"_v\d+[_.]\d+.*$", "", name)
        if name in disabled_set or base_name in disabled_set:
            continue
        category = str(getattr(sk, "category", "") or "").strip()
        desc = str(getattr(sk, "description", "") or "").replace("\n", " ").strip()
        if len(desc) > 60:
            desc = desc[:60] + "…"
        try:
            skill_dir = _resolve_skill_dir_scoped(username, name)
            rel_dir = os.path.relpath(skill_dir, home).replace(os.sep, "/")
            if rel_dir.startswith(".."):
                rel_dir = os.path.join(".hermes", "skills", category, name).replace(os.sep, "/")
        except Exception:
            rel_dir = os.path.join(".hermes", "skills", category, name).replace(os.sep, "/")
        line = f"- [{category or '未分类'}] {name}: {desc} | ~/{rel_dir}/SKILL.md"
        if shown >= max_skills or total + len(line) + 1 > max_chars:
            lines.append(f"- …其余 {max(0, len(ordered) - shown)} 个技能未列出，用 search_files 定位。")
            break
        lines.append(line)
        total += len(line) + 1
        shown += 1
    if shown == 0:
        return ""
    return "\n".join(lines)


def _scan_default_skills_for_config() -> List[dict]:
    """扫描共享默认技能目录，返回可供「系统配置参数 → 系统默认技能」勾选的清单。

    只扫共享目录（~/.hermes/skills、~/.local/share/hermes/skills），不含用户自建技能；
    每项返回 SKILL.md frontmatter 的原始 name（与 Hermes config.yaml skills.disabled 的
    匹配口径一致，即按 name 匹配，而非 _compose_skill_identity 的带版本标识）。
    ontomind-kb（无 SKILL.md 的内置 MCP 知识库技能）与 MCP 工具天然不会出现在此清单。
    """
    skills: List[dict] = []
    seen_names: set = set()
    for skills_dir in _DEFAULT_SKILLS_DIRS:
        if not os.path.isdir(skills_dir):
            continue
        try:
            categories = sorted(os.listdir(skills_dir))
        except Exception:
            continue
        for category_name in categories:
            if category_name.startswith('.'):
                continue
            category_path = os.path.join(skills_dir, category_name)
            if not os.path.isdir(category_path):
                continue

            # 技能目录可能直接含 SKILL.md（skills/{name}/SKILL.md），也可能是
            # skills/{category}/{name}/SKILL.md 两级结构
            skill_dirs: List[str] = []
            direct_md = os.path.join(category_path, 'SKILL.md')
            if os.path.isfile(direct_md):
                skill_dirs.append(category_path)
            else:
                try:
                    skill_dirs = [
                        os.path.join(category_path, d)
                        for d in sorted(os.listdir(category_path))
                        if not d.startswith('.') and os.path.isdir(os.path.join(category_path, d))
                    ]
                except Exception:
                    continue

            for skill_dir in skill_dirs:
                md = os.path.join(skill_dir, 'SKILL.md')
                if not os.path.isfile(md):
                    continue
                metadata = _parse_skill_markdown(md)
                name = ((metadata or {}).get('name') or os.path.basename(skill_dir)).strip()
                if not name or name in seen_names:
                    continue
                seen_names.add(name)
                skills.append({
                    "name": name,
                    "category": category_name,
                    "description": (metadata or {}).get('description', ''),
                })
    return skills


@router.get("/default-skills", response_model=List[dict])
async def hermes_default_skills(auth: dict = Depends(require_auth)):
    """获取系统默认技能清单（供「系统配置参数 → 系统默认技能」勾选）。

    返回每个默认技能的原始 name（与 skills.disabled 匹配口径一致）、分类与描述；
    不含 ontomind-kb（内置 MCP 知识库技能，始终开启）、MCP 工具与用户自建技能。
    """
    try:
        skills = await asyncio.get_running_loop().run_in_executor(
            None, _scan_default_skills_for_config
        )
    except Exception as e:
        logger.warning(f"扫描默认技能失败: {e}")
        skills = []
    return skills


@router.get("/skills", response_model=List[HermesSkill])
async def hermes_skills(auth: dict = Depends(require_auth)):
    """获取 Hermes 技能列表（合并 CLI + MCP Server 工具，按用户隔离：默认 + 当前用户自建）"""
    username = (auth or {}).get("sub")
    skills = []
    seen_names = set()  # 用于去重

    try:
        # 1. 通过 Hermes CLI 获取已安装技能（同步，优先级最高）
        cli_skills = await asyncio.get_running_loop().run_in_executor(
            None, _fetch_hermes_skills_via_cli
        )
        for skill in cli_skills:
            if skill.name not in seen_names:
                seen_names.add(skill.name)
                skills.append(skill)
        logger.info(f"通过 Hermes CLI 获取到 {len(cli_skills)} 个技能")
    except Exception as e:
        logger.warning(f"获取 Hermes CLI 技能失败: {e}")

    try:
        # 2. 从 MCP Server 获取工具（异步）
        mcp_skills = await _fetch_mcp_tools_from_server()
        for skill in mcp_skills:
            if skill.name not in seen_names:
                seen_names.add(skill.name)
                skills.append(skill)
        logger.info(f"从 MCP Server 获取到 {len(mcp_skills)} 个工具")
    except Exception as e:
        logger.warning(f"获取 MCP 工具失败: {e}")

    try:
        # 3. 从磁盘扫描 Hermes 技能（同步，作为备份；按用户作用域扫描）
        disk_skills = await asyncio.get_running_loop().run_in_executor(
            None, _scan_hermes_skills_from_disk, username
        )
        for skill in disk_skills:
            if skill.name not in seen_names:
                seen_names.add(skill.name)
                skills.append(skill)
            else:
                # 同名技能已存在：用户上传副本会遮蔽共享技能执行，需把来源/分类/时间同步过来，
                # 否则「我上传的」归类和最新上传优先排序会漏掉这类同名技能
                for existing in skills:
                    if existing.name != skill.name:
                        continue
                    if skill.source == 'user':
                        existing.source = 'user'
                        existing.category = skill.category
                        existing.updated_at = skill.updated_at
                    if skill.description and (
                        not existing.description or existing.description.startswith('Hermes ')
                    ):
                        existing.description = skill.description
                    break
        logger.info(f"从磁盘扫描到 {len(disk_skills)} 个技能")
    except Exception as e:
        logger.warning(f"扫描磁盘技能失败: {e}")

    logger.info(f"合并后共 {len(skills)} 个 Hermes 技能")
    return skills


def _find_next_skill_version(skills_base_dir: str, base_name: str) -> str:
    """为冲突的技能名查找下一个可用版本号

    规则：
    - 原始技能名为 {name}（视为 v1）
    - 已存在版本为 {name}, {name}_v2, {name}_v3 ...
    - 返回下一个可用名称（下划线 _v 与 _compose_skill_identity 的版本约定一致）
    """
    existing_names = set()
    if os.path.isdir(skills_base_dir):
        for entry in os.scandir(skills_base_dir):
            if entry.is_dir():
                existing_names.add(entry.name)

    if base_name not in existing_names:
        return base_name

    max_version = 1
    # 兼容历史 -v2（连字符）命名：识别时同时接受 -vN 与 _vN，生成时统一输出 _vN
    pattern = re.compile(rf'^{re.escape(base_name)}[-_]v(\d+)$')
    for name in existing_names:
        m = pattern.match(name)
        if m:
            v = int(m.group(1))
            if v > max_version:
                max_version = v

    new_name = f"{base_name}_v{max_version + 1}"
    logger.info(f"技能名冲突，自动版本递增: {base_name} -> {new_name}")
    return new_name


def _update_skill_md_name(skill_dir: str, new_name: str):
    """更新 SKILL.md 中的 name 字段（仅限 YAML frontmatter，不误伤正文）。

    - frontmatter 内已有 `name:` → 原位替换其值
    - frontmatter 内没有 `name:` → 在 frontmatter 末尾插入 `name: {new_name}`
    - 无 frontmatter → 前置补一段最小 frontmatter

    注意：name 字段不进入执行链路。磁盘技能由 _resolve_skill_dir 按「目录名」定位、
    _get_disk_skill_context 注入正文执行；改 name 只影响列表展示（name_v{version}）、
    删除匹配、_resolve_skill_dir_by_identity 兜底，不影响技能可用性。
    """
    skill_md = os.path.join(skill_dir, "SKILL.md")
    if not os.path.isfile(skill_md):
        return

    with open(skill_md, 'r', encoding='utf-8') as f:
        content = f.read()

    if content.startswith('---'):
        parts = content.split('---', 2)
        if len(parts) >= 3:
            frontmatter = parts[1]
            body = parts[2]
            if re.search(r'^name:\s*', frontmatter, flags=re.MULTILINE):
                new_frontmatter = re.sub(
                    r'^name:\s*.*$',
                    f'name: {new_name}',
                    frontmatter,
                    count=1,
                    flags=re.MULTILINE,
                )
            else:
                # 末尾无换行也保证是独立一行
                suffix = '' if frontmatter.endswith('\n') else '\n'
                new_frontmatter = f"{frontmatter}{suffix}name: {new_name}\n"
            updated = f"---{new_frontmatter}---{body}"
        else:
            updated = content
    else:
        updated = f"---\nname: {new_name}\n---\n\n{content}"

    if updated != content:
        with open(skill_md, 'w', encoding='utf-8') as f:
            f.write(updated)
        logger.info(f"SKILL.md name 已更新: {new_name}")


def _skill_dir_has_files(skill_dir: str) -> bool:
    """检查技能目录是否存在且包含文件"""
    if not os.path.isdir(skill_dir):
        return False
    for entry in os.scandir(skill_dir):
        if entry.is_file():
            return True
    return False


def _flatten_skill_dir_if_needed(skill_dir: str) -> None:
    """ZIP 解压兜底：若技能根目录没有 SKILL.md，但恰好只有一个子目录里有，
    把该子目录内容提升到根目录。

    典型场景：包内除 `my-skill/SKILL.md` 外还有根级 README 或 __MACOSX 等，
    上传时的「单顶层目录」扁平化判定失效，SKILL.md 被留在子目录里，导致
    技能列表扫描不到该技能。
    """
    if os.path.isfile(os.path.join(skill_dir, "SKILL.md")):
        return

    candidates: list[str] = []
    for dirpath, _dirnames, filenames in os.walk(skill_dir):
        if "SKILL.md" in filenames:
            candidates.append(dirpath)
            if len(candidates) > 1:
                return  # 多个候选不擅自拍平，保持原有子目录扫描行为
    if not candidates:
        return

    src_dir = candidates[0]
    if os.path.abspath(src_dir) == os.path.abspath(skill_dir):
        return

    def _merge_move(src: str, dst: str) -> None:
        """把 src 内容合并进 dst：同名目录递归合并，同名文件保留 dst 现有版本。"""
        for entry in os.listdir(src):
            src_path = os.path.join(src, entry)
            dst_path = os.path.join(dst, entry)
            if os.path.isdir(src_path) and os.path.isdir(dst_path):
                _merge_move(src_path, dst_path)
            elif not os.path.exists(dst_path):
                shutil.move(src_path, dst_path)

    _merge_move(src_dir, skill_dir)

    # 只清理已空目录；若有同名文件因冲突被保留，rmdir 会失败并保留现场，避免误删
    for dirpath, _dirnames, _filenames in os.walk(src_dir, topdown=False):
        try:
            os.rmdir(dirpath)
        except OSError:
            pass
    logger.info(f"技能目录已扁平化: {src_dir} -> {skill_dir}")


@router.get("/skills/check-conflict")
async def check_hermes_skill_conflict(
    skill_name: str,
    auth: dict = Depends(require_auth),
):
    """检查同名技能冲突（按用户隔离作用域，与上传接口 overwrite/rename 的判定一致）。

    仅当「当前用户自己的技能目录」里已存在同名技能目录时才返回 conflict=True；
    共享/内置技能同名不算冲突——用户可在自己隔离目录下新建同名技能。
    """
    username = (auth or {}).get("sub")
    if not skill_name or not skill_name.strip():
        raise HTTPException(status_code=400, detail="技能名称不能为空")

    # 与上传接口一致的安全处理（如 student-management_v3.0.0 -> student-management_v3_0_0）
    sanitized_name = re.sub(r'[^\w一-鿿\-]', '_', skill_name.strip())
    if not sanitized_name:
        raise HTTPException(status_code=400, detail="技能名称无效")

    if username:
        skills_base_dir = _user_skills_dir(username)
    else:
        skills_base_dir = _DEFAULT_SKILLS_DIRS[0]

    conflict = _skill_dir_has_files(os.path.join(skills_base_dir, sanitized_name))

    return {
        "conflict": conflict,
        "skill_name": sanitized_name,
        "existing_name": sanitized_name if conflict else None,
    }


@router.post("/skills/upload")
async def upload_hermes_skill(
    skill_name: str = Form(..., description="技能名称"),
    file: UploadFile = File(..., description="SKILL.md 文件或 .zip 技能包"),
    conflict_resolution: str = Form("overwrite", description="同名冲突处理: overwrite=覆盖, rename=新增版本"),
    auth: dict = Depends(require_auth),
):
    """上传本地技能到 Hermes skills 目录（按用户隔离存储）

    支持：
    - SKILL.md 单文件：直接保存到 ~/.hermes/skills/{skill_name}/SKILL.md
    - .zip 技能包：解压到 ~/.hermes/skills/{skill_name}/，扁平化处理（去除 ZIP 包名嵌套）

    同名技能处理：
    - conflict_resolution=overwrite: 清空旧目录后写入新文件（默认行为）
    - conflict_resolution=rename: 自动递增版本号（如 skill -> skill_v2 -> skill_v3）
    """
    import zipfile
    import tempfile

    username = (auth or {}).get("sub")

    # 已认证但取不到用户身份时禁止上传：否则会回退写入共享目录，个人技能变成全员可见。
    # 仅内部直连（auth 为空）允许写共享目录。
    if not username and auth:
        raise HTTPException(status_code=403, detail="无法识别当前用户，禁止上传技能")

    if not skill_name.strip():
        raise HTTPException(status_code=400, detail="技能名称不能为空")

    # 安全处理技能名称：只允许字母、数字、中划线、下划线、中文
    sanitized_name = re.sub(r'[^\w\u4e00-\u9fff\-]', '_', skill_name.strip())
    if not sanitized_name:
        raise HTTPException(status_code=400, detail="技能名称无效")

    if conflict_resolution not in ("overwrite", "rename"):
        raise HTTPException(status_code=400, detail="conflict_resolution 参数无效，可选值: overwrite, rename")

    # 确定技能存储根目录：登录用户存隔离目录，内部直连存共享目录（回退旧行为）
    if username:
        skills_base_dir = _user_skills_dir(username)
    else:
        skills_base_dir = _DEFAULT_SKILLS_DIRS[0]
    os.makedirs(skills_base_dir, exist_ok=True)

    # 检查同名技能冲突
    target_name = sanitized_name
    conflict_detected = _skill_dir_has_files(os.path.join(skills_base_dir, sanitized_name))

    if conflict_detected:
        if conflict_resolution == "rename":
            target_name = _find_next_skill_version(skills_base_dir, sanitized_name)
        else:
            old_dir = os.path.join(skills_base_dir, sanitized_name)
            logger.info(f"覆盖同名技能，清理旧目录: {old_dir}")
            try:
                shutil.rmtree(old_dir)
            except OSError as e:
                logger.error(f"清理旧技能目录失败: {e}")
                raise HTTPException(status_code=500, detail=f"无法清理旧技能目录: {str(e)}")

    skill_dir = os.path.join(skills_base_dir, target_name)
    filename = file.filename or ""
    is_zip = filename.lower().endswith('.zip')
    is_md = filename.lower().endswith('.md')

    if not is_zip and not is_md:
        raise HTTPException(status_code=400, detail="仅支持上传 SKILL.md 文件或 .zip 技能包")

    try:
        if is_zip:
            # 读取 ZIP 文件内容
            content = await file.read()
            # 保存到临时文件
            with tempfile.NamedTemporaryFile(suffix='.zip', delete=False) as tmp:
                tmp.write(content)
                tmp_path = tmp.name

            try:
                # 创建技能目录
                os.makedirs(skill_dir, exist_ok=True)

                with zipfile.ZipFile(tmp_path, 'r') as zf:
                    # 检查 ZIP 内的文件结构
                    namelist = zf.namelist()

                    # 判断是否需要扁平化：如果 ZIP 中所有文件都在一个顶层目录下
                    # 例如 "my-skill/SKILL.md", "my-skill/config.yaml"
                    # 需要提取为 skill_dir/SKILL.md, skill_dir/config.yaml
                    top_dirs = set()
                    for name in namelist:
                        parts = name.split('/')
                        if parts[0] and not name.endswith('/'):
                            top_dirs.add(parts[0])

                    should_flatten = len(top_dirs) == 1 and len(namelist) > 1

                    for name in namelist:
                        # 跳过目录条目
                        if name.endswith('/'):
                            continue
                        # 跳过 macOS 隐藏文件
                        if name.startswith('__MACOSX') or '/__MACOSX' in name:
                            continue
                        if os.path.basename(name).startswith('.'):
                            continue

                        # 计算目标路径
                        if should_flatten:
                            # 去掉顶层目录
                            relative_path = '/'.join(name.split('/')[1:])
                        else:
                            relative_path = name

                        if not relative_path:
                            continue

                        target_path = os.path.join(skill_dir, relative_path)

                        # 安全检查：确保解压路径在 skill_dir 内
                        abs_target = os.path.abspath(target_path)
                        abs_skill_dir = os.path.abspath(skill_dir)
                        if not abs_target.startswith(abs_skill_dir):
                            logger.warning(f"跳过不安全路径: {relative_path}")
                            continue

                        # 创建父目录
                        os.makedirs(os.path.dirname(target_path), exist_ok=True)

                        # 解压文件
                        with zf.open(name) as src, open(target_path, 'wb') as dst:
                            shutil.copyfileobj(src, dst)

                logger.info(f"ZIP 技能包已解压到: {skill_dir}")
            finally:
                os.unlink(tmp_path)

        else:
            # SKILL.md 单文件
            content = await file.read()
            os.makedirs(skill_dir, exist_ok=True)
            skill_md_path = os.path.join(skill_dir, "SKILL.md")
            with open(skill_md_path, 'wb') as f:
                f.write(content)
            logger.info(f"SKILL.md 已保存到: {skill_md_path}")

        # ZIP 包内 SKILL.md 若因根级杂项文件未扁平化，先提升到技能根目录，否则列表扫描不到
        _flatten_skill_dir_if_needed(skill_dir)

        # 统一命名：以用户上传的 skill_name（目录名）为准，回写 SKILL.md 的 name 字段。
        # 否则「上传填的 skill_name」与「SKILL.md 内部 name」不一致，导致列表展示、删除匹配、
        # chat 的 skills 参数都改用 name_v{version} 标识，跟用户填的名字对不上（混乱）。
        _update_skill_md_name(skill_dir, target_name)

        # 使 CLI 技能缓存失效
        _invalidate_cli_skill_cache()

        # 持久化到 MinIO（对象存储副本，容器重建/卷丢失后启动时可自动恢复）。
        # 用户技能用 {username_key}/{name} 对象键前缀，与默认技能 {name} 区分开。
        persist_key = _skill_persist_key(username, target_name)
        try:
            minio_client.upload_skill_dir(persist_key, skill_dir)
        except Exception as e:
            logger.warning(f"技能持久化到 MinIO 失败（非致命，磁盘副本仍在）: {e}")

        # 登记技能文件到「非结构化数据管理」（agent-skills/{persist_key} 目录）
        await _register_skill_files(persist_key, skill_dir)

        # 写入归属标记（在 MinIO 上传与登记之后，避免被当成技能文件）
        if username:
            _write_owner_marker(skill_dir, username, persist_key)
            # 仅当上传技能命中某个共享技能（同名，离线改好共享技能再上传的场景）才登记待合流候选
            if _has_shared_skill(target_name):
                _upsert_merge_candidate(target_name, username, _username_key(username))

        # 获取更新后的技能列表（按用户作用域）
        skills = await _get_merged_skills(username)

        msg = f"技能安装成功"
        if target_name != sanitized_name:
            msg = f"技能名冲突，已自动创建新版本: {target_name}"

        return {
            "success": True,
            "message": msg,
            "skill_name": target_name,
            "skill_dir": skill_dir,
            "was_renamed": target_name != sanitized_name,
            "original_name": sanitized_name if target_name != sanitized_name else None,
            "skills": skills,
        }

    except zipfile.BadZipFile:
        raise HTTPException(status_code=400, detail="ZIP 文件格式无效")
    except HTTPException:
        raise
    except Exception as e:
        logger.error(f"上传技能失败: {e}")
        raise HTTPException(status_code=500, detail=f"上传技能失败: {str(e)}")


def _delete_skill_dir_on_disk(resolved: str, messages: list[str]) -> str:
    """删除已解析到的技能目录，返回目录基名；删除失败抛 500。"""
    try:
        shutil.rmtree(resolved)
    except OSError as e:
        logger.error(f"删除技能目录失败: {e}")
        raise HTTPException(status_code=500, detail=f"删除技能目录失败: {str(e)}")
    messages.append(f"磁盘技能目录已删除: {resolved}")
    logger.info(f"删除磁盘技能目录: {resolved}")
    return os.path.basename(resolved)


@router.delete("/skills/{skill_name}")
async def delete_hermes_skill(skill_name: str, auth: dict = Depends(require_auth)):
    """删除 Hermes 技能（按用户隔离：本人技能任意删；共享技能仅管理员/操作员或内部直连可删）"""
    username = (auth or {}).get("sub")
    # 已认证但无用户身份时按普通用户处理，不允许走内部直连的共享删除分支
    if not username and auth:
        raise HTTPException(status_code=403, detail="无法识别当前用户，禁止删除技能")
    messages: list[str] = []
    deleted_dir_names: set[str] = set()

    # Hermes CLI 没有「删除技能」子命令（skills 仅有 browse/search/install/list/config），故只做磁盘删除。
    # 1) 本人上传的技能（~/.hermes/user-skills/{username_key}/）：登录用户始终可删。
    #    _resolve_skill_dir 会按目录名/前缀/内部 name+version 兜底解析，兼容 name_v{version} 形态。
    user_dir = _user_skills_dir(username)
    if user_dir and os.path.isdir(user_dir):
        resolved = _resolve_skill_dir(user_dir, skill_name)
        if os.path.isdir(resolved) and os.path.isfile(os.path.join(resolved, "SKILL.md")):
            dir_name = _delete_skill_dir_on_disk(resolved, messages)
            deleted_dir_names.add(_skill_persist_key(username, dir_name))

    # 2) 共享技能（~/.hermes/skills/ 等，含 SOP 编译技能）：仅管理员/操作员可删；
    #    内部直连（无 username）保持旧行为可删；普通用户命中共享技能则 403 提示，而非 404。
    if not deleted_dir_names:
        shared_resolved = None
        for base_dir in _DEFAULT_SKILLS_DIRS:
            resolved = _resolve_skill_dir(base_dir, skill_name)
            if os.path.isdir(resolved) and os.path.isfile(os.path.join(resolved, "SKILL.md")):
                shared_resolved = resolved
                break
        if shared_resolved:
            if username and not _is_admin_or_operator(auth):
                raise HTTPException(
                    status_code=403,
                    detail=f"无权删除共享技能 '{skill_name}'（仅管理员/操作员可操作）",
                )
            dir_name = _delete_skill_dir_on_disk(shared_resolved, messages)
            deleted_dir_names.add(dir_name)

    if not deleted_dir_names:
        raise HTTPException(status_code=404, detail=f"未找到技能: {skill_name}")

    _invalidate_cli_skill_cache()

    # 同步删除 MinIO 中的持久化副本（用户技能按 {username_key}/{name} 键，共享技能按 {name}）
    for key in deleted_dir_names:
        try:
            minio_client.delete_skill_dir(key)
        except Exception as e:
            logger.warning(f"删除 MinIO 技能副本失败（非致命）: {e}")

    # 同步删除「非结构化数据管理」中的技能文件登记记录（仅删 DB 记录）
    await _unregister_skill_files(deleted_dir_names)

    return {
        "success": True,
        "message": "; ".join(messages),
        "skill_name": skill_name,
    }


@router.get("/skills/{skill_name}/content")
async def get_hermes_skill_content(
    skill_name: str,
    owner: Optional[str] = None,
    auth: dict = Depends(require_auth),
):
    """读取技能的完整 SKILL.md 原文（含 YAML frontmatter），按用户作用域解析。

    用于「自演进技能合流回写」：前端取到用户自演进的 SKILL.md 原文后，提交给
    后端 SOP 的合流接口（/api/v1/sops/{id}/merge-skill）生成新版本快照。
    - 默认（不带 owner）：解析当前用户作用域（user-skills/ 优先，回退共享）。
    - 带 owner：读取指定用户（username_key）的演进副本，仅本人或 ADMIN/OPERATOR 可用。
    """
    username = (auth or {}).get("sub")
    if owner is not None:
        # 读取本人副本放行；读取他人副本仅限管理员/操作员
        self_key = _username_key(username) if username else None
        if owner != self_key and not _is_admin_or_operator(auth):
            raise HTTPException(status_code=403, detail="仅管理员可读取其他用户的技能副本")
        # 防路径穿越：owner 必须是 user-skills 下的一级目录名
        owner_base = os.path.abspath(os.path.join(_USER_SKILLS_ROOT, owner))
        if not owner_base.startswith(os.path.abspath(_USER_SKILLS_ROOT) + os.sep):
            raise HTTPException(status_code=400, detail="非法的 owner 参数")
        skill_dir = _resolve_skill_dir(owner_base, skill_name)
        source = "user"
    else:
        skill_dir = _resolve_skill_dir_scoped(username, skill_name)
        source = "user" if os.path.abspath(skill_dir).startswith(os.path.abspath(_USER_SKILLS_ROOT)) else "shared"

    skill_md = os.path.join(skill_dir, "SKILL.md")
    if not os.path.isfile(skill_md):
        raise HTTPException(status_code=404, detail=f"技能 '{skill_name}' 不存在")

    try:
        with open(skill_md, "r", encoding="utf-8") as f:
            content = f.read()
    except OSError as e:
        logger.warning(f"读取技能原文失败 {skill_md}: {e}")
        raise HTTPException(status_code=500, detail="读取技能内容失败")

    return {"name": skill_name, "source": source, "content": content}


@router.get("/skills/{skill_name}/owners")
async def get_hermes_skill_owners(skill_name: str, auth: dict = Depends(require_auth)):
    """列出某技能的用户演进副本归属人，用于管理员跨用户合流。

    管理员（ADMIN/OPERATOR）返回全部归属人；普通用户只返回本人副本。
    返回 {skillName, owners: [{usernameKey, username, isSelf}]}。
    """
    username = (auth or {}).get("sub")
    all_owners = _list_skill_owners(skill_name)
    self_key = _username_key(username) if username else None
    if _is_admin_or_operator(auth):
        owners = all_owners
    else:
        owners = [o for o in all_owners if o["usernameKey"] == self_key]
    for o in owners:
        o["isSelf"] = bool(self_key and o["usernameKey"] == self_key)
    return {"skillName": skill_name, "owners": owners}


@router.delete("/skills/{skill_name}/owners/{username_key}")
async def clear_hermes_skill_candidate(
    skill_name: str,
    username_key: str,
    auth: dict = Depends(require_auth),
):
    """清除某技能的待合流候选（合流完成后由前端调用）。

    仅管理员/操作员或候选归属人本人可清除。skill_name 用基础名（可去版本后缀）匹配。
    """
    username = (auth or {}).get("sub")
    self_key = _username_key(username) if username else None
    if username_key != self_key and not _is_admin_or_operator(auth):
        raise HTTPException(status_code=403, detail="仅管理员或本人可清除待合流候选")
    _remove_merge_candidate(skill_name, username_key)
    return {"success": True, "skillName": skill_name, "usernameKey": username_key}


def restore_skills_from_minio() -> int:
    """启动时从 MinIO 恢复已持久化的技能到本地磁盘。

    扫描 MinIO agent-skills/ 前缀下所有技能标识，对磁盘上不存在的技能补回文件。
    技能标识区分默认技能 {name} 与用户技能 {username_key}/{name}，分别恢复到：
    - 默认技能：~/.hermes/skills/{name}/
    - 用户技能：~/.hermes/user-skills/{username_key}/{name}/

    这是技能持久化的「兜底」链路：正常靠 volume 持久化磁盘副本，
    一旦卷丢失/宿主迁移，启动时从对象存储把技能拉回磁盘。
    """
    if not get_settings().minio_enabled:
        return 0
    # 先确保 agent-skills/ 占位目录存在（S3 无目录概念，用零字节对象模拟）
    minio_client.ensure_skill_prefix()
    skills_dir = os.path.join(os.path.expanduser("~"), ".hermes", "skills")
    os.makedirs(skills_dir, exist_ok=True)

    restored = 0
    try:
        for ident in minio_client.list_persisted_skills():
            if "/" in ident:
                # 用户技能：agent-skills/{username_key}/{name} → user-skills/{username_key}/{name}
                target_dir = os.path.join(_USER_SKILLS_ROOT, ident.replace("/", os.sep))
            else:
                target_dir = os.path.join(skills_dir, ident)
            skill_md = os.path.join(target_dir, "SKILL.md")
            # 目录完整（存在且含 SKILL.md）才跳过；否则（目录缺失或缺 SKILL.md）需补回。
            # 仅靠 _skill_dir_has_files 会漏掉「目录里还有脚本、唯独 SKILL.md 被误删」的情况，
            # 导致启动自愈补不回技能定义（见 skill 上传后跑一段时间找不到的问题）。
            if _skill_dir_has_files(target_dir) and os.path.isfile(skill_md):
                continue
            # 增量恢复：只补回缺失文件，不覆盖容器内已有的脚本/改动
            os.makedirs(os.path.dirname(target_dir), exist_ok=True)
            if minio_client.restore_skill_dir(ident, target_dir, overwrite=False):
                restored += 1
    except Exception as e:
        logger.warning(f"从 MinIO 恢复技能失败（非致命）: {e}")

    if restored:
        logger.info(f"从 MinIO 恢复了 {restored} 个技能到磁盘")
    return restored


async def _register_skill_files(skill_name: str, skill_dir: str) -> None:
    """将技能目录下所有文件登记到后端「非结构化数据管理」（tm_file_upload）。

    与 minio_client.upload_skill_dir 使用相同的对象键约定：
    agent-skills/{skill_name}/{相对路径}，tenant_id 用 /agent-skills/{skill_name}，
    后端会自动补建 /agent-skills 与 /agent-skills/{skill_name} 两级文件夹。
    后端按 storagePath 幂等去重，重复登记不会产生重复记录。
    任何失败均静默降级，不影响上传主流程。
    """
    settings = get_settings()
    if not settings.minio_enabled:
        return
    try:
        entries: list[tuple[str, str, int]] = []
        for root, _dirs, files in os.walk(skill_dir):
            for fname in files:
                fpath = os.path.join(root, fname)
                rel = os.path.relpath(fpath, skill_dir).replace(os.sep, "/")
                object_key = f"{minio_client.SKILL_PREFIX}/{skill_name}/{rel}"
                try:
                    size = os.path.getsize(fpath)
                except OSError:
                    size = 0
                entries.append((fname, object_key, size))
        if not entries:
            return
        tenant_id = f"/{minio_client.SKILL_PREFIX}/{skill_name}"
        client = ServerApiClient(settings)
        try:
            for name, object_key, size in entries:
                try:
                    await client.register_generated_file(
                        filename=name,
                        file_size=size,
                        storage_path=object_key,
                        tenant_id=tenant_id,
                    )
                except Exception as e:
                    logger.warning(f"登记技能文件失败: {name}: {e}")
        finally:
            await client.close()
    except Exception as e:
        logger.warning(f"登记技能文件到后端失败: {e}")


async def _unregister_skill_files(dir_names: set[str]) -> None:
    """删除「非结构化数据管理」中的技能文件登记记录与目录占位（仅删 DB 记录，不删物理对象）。

    物理对象已由 minio_client.delete_skill_dir 负责清理。任何失败均静默降级。
    """
    settings = get_settings()
    if not settings.minio_enabled:
        return
    try:
        client = ServerApiClient(settings)
        try:
            for dir_name in dir_names:
                # 1) 删除文件登记记录（agent-skills/{name}/ 前缀）
                try:
                    await client.delete_registered_files_by_prefix(
                        f"{minio_client.SKILL_PREFIX}/{dir_name}/")
                except Exception as e:
                    logger.warning(f"删除技能登记记录失败: {dir_name}: {e}")
                # 2) 删除目录占位记录（/agent-skills/{name}）
                try:
                    await client.delete_folder_by_path(
                        f"/{minio_client.SKILL_PREFIX}/{dir_name}")
                except Exception as e:
                    logger.warning(f"删除技能目录占位失败: {dir_name}: {e}")
        finally:
            await client.close()
    except Exception as e:
        logger.warning(f"删除技能登记记录到后端失败: {e}")


async def _get_merged_skills(username: Optional[str] = None) -> List[HermesSkill]:
    """合并多个数据源获取技能列表（与 GET /skills 相同逻辑，按用户作用域）"""
    skills = []
    seen_names = set()

    try:
        cli_skills = await asyncio.get_running_loop().run_in_executor(
            None, _fetch_hermes_skills_via_cli
        )
        for skill in cli_skills:
            if skill.name not in seen_names:
                seen_names.add(skill.name)
                skills.append(skill)
    except Exception as e:
        logger.warning(f"获取 Hermes CLI 技能失败: {e}")

    try:
        mcp_skills = await _fetch_mcp_tools_from_server()
        for skill in mcp_skills:
            if skill.name not in seen_names:
                seen_names.add(skill.name)
                skills.append(skill)
    except Exception as e:
        logger.warning(f"获取 MCP 工具失败: {e}")

    try:
        disk_skills = _scan_hermes_skills_from_disk(username)
        for skill in disk_skills:
            if skill.name not in seen_names:
                seen_names.add(skill.name)
                skills.append(skill)
            else:
                # 同名技能已存在：用户上传副本优先，同步来源/分类/时间并补充描述
                for existing in skills:
                    if existing.name != skill.name:
                        continue
                    if skill.source == 'user':
                        existing.source = 'user'
                        existing.category = skill.category
                        existing.updated_at = skill.updated_at
                    if skill.description and (
                        not existing.description or existing.description.startswith('Hermes ')
                    ):
                        existing.description = skill.description
                    break
    except Exception as e:
        logger.warning(f"扫描磁盘技能失败: {e}")

    return skills


# ═══════════════════════════════════════════════════════════════════════
# 持久化 Agent 进程池路径（v2：避免每次请求重新初始化 Hermes CLI）
# ═══════════════════════════════════════════════════════════════════════

async def _stream_hermes_pool(
    model_key: str,
    model_config: dict,
    final_message: str,
    session_id: str,
    task_id: str,
    all_skills: List[str],
    ontology_ids: Optional[List[str]],
    datasource_names: Optional[List[str]] = None,
    mcp_server_names: Optional[List[str]] = None,
    datasource_ids: Optional[List[str]] = None,
    timeout: int | None = None,
    init_result: dict = None,
    skill_system_prompt: str = "",
    mcp_signature: str = "",
    disabled_toolsets: Optional[list] = None,
    disabled_skills: Optional[list] = None,
    max_iterations: Optional[int] = None,
    tool_memoization: Optional[tuple] = None,
    tool_result_max_chars: Optional[int] = None,
    collected_tool_events: Optional[List] = None,
    phase_timing: Optional[dict] = None,
    conversation_history: Optional[list] = None,
    username: Optional[str] = None,
    scope: str = "",
    session_token: Optional[str] = None,
    hermes_dir: str = "",
) -> AsyncGenerator[str, None]:
    """通过持久化 AIAgent 进程池进行流式对话，返回 SSE 事件流

    init_result: 如果调用方已提前调用 pool.init_agent()，可传入结果避免重复初始化。
    collected_tool_events: 若传入列表，则本次会话的工具调用事件会同步填充到该列表，
                          供调用方在流结束后逐条上报步骤决策（任务流程跟踪）。
    """
    pool_start = now_cn()
    result_start_time = None  # 结果生成阶段开始时间
    t0 = time.monotonic()
    # 决策审计耗时起点：与第一个 trace 事件（会话准备）对齐，不含请求入口到 pool 流的前置预处理
    if phase_timing is not None:
        phase_timing["start_mono"] = t0

    pool = get_hermes_pool()

    # 任务可能在流启动前即被取消（cancel 早于 generator 首次执行），直接短路
    if _is_task_cancelled(task_id):
        yield json.dumps({"type": "cancelled", "message": "任务已取消"}, ensure_ascii=False) + "\n"
        return

    # 立即回传会话 ID（与子进程路径对齐）：前端据此保存 hermesSessionId，
    # 下一轮带着它回来才能延续多轮记忆；对 curl 调试也第一时间可见。
    yield json.dumps({"type": "session_id", "session_id": session_id}, ensure_ascii=False) + "\n"

    # 「会话准备」end 事件模板：推迟到拿到 io_lock（ready）后再发，见下方 ready 分支。
    # 排队等待 + 工作目录快照同属前置准备，应计入「会话准备」耗时，否则 trace 总耗时 > 各事件之和。
    _init_end_event = None

    # 初始化 agent（如果调用方已提前初始化，跳过）
    if init_result is None:
        yield json.dumps({
            "type": "trace",
            "event": {
                "event_id": "trace_{}".format(uuid.uuid4().hex[:8]),
                "event_type": "trace_orchestrate_step_start",
                "timestamp": now_cn().isoformat(),
                "parent_id": None, "depth": 0,
                "name": "会话准备",
                "status": "running",
                "message": "正在初始化 Hermes Agent（进程池模式）{}".format(
                    "，使用技能: {}".format(", ".join(all_skills)) if all_skills else ""),
                "category": "orchestrate",
                "collapsible": True, "collapsed": True,
            }
        }, ensure_ascii=False) + "\n"

        try:
            init_result = await pool.init_agent(model_key, model_config, mcp_signature=mcp_signature,
                                               disabled_toolsets=disabled_toolsets,
                                               disabled_skills=disabled_skills,
                                               max_iterations=max_iterations,
                                               tool_memoization=tool_memoization,
                                               hermes_dir=hermes_dir)
        except RuntimeError as e:
            logger.error("[Pool] Init failed: {}".format(e))
            yield json.dumps({
                "type": "error",
                "message": "Hermes Agent 初始化失败: {}".format(str(e))
            }, ensure_ascii=False) + "\n"
            return

    init_ms = init_result.get("init_ms", 0)
    tool_count = init_result.get("tool_count", 0)
    is_cached = init_result.get("cached", False)
    # 会话准备耗时兜底值（仅 init_agent 内部耗时）；拿到 io_lock（ready）后会被回填为完整前置窗口
    # （初始化 + 快照 + 排队），见 ready 分支。此兜底仅覆盖「拿到锁前即取消」等不落决策的场景。
    if phase_timing is not None:
        phase_timing["init_ms"] = init_ms

    # MCP 工具按来源分开展示：每个 MCP 服务各自计数 + Hermes 原生，缺失时回退聚合 "MCP N 个"
    _tool_parts = []
    for _s in init_result.get("mcp_tools_by_server") or []:
        if isinstance(_s, dict) and _s.get("name"):
            _tool_parts.append("{} {} 个".format(_s["name"], _s.get("count", 0)))
    if not _tool_parts and init_result.get("mcp_tool_count", 0):
        _tool_parts.append("MCP {} 个".format(init_result.get("mcp_tool_count", 0)))
    _hermes_cnt = init_result.get("hermes_tool_count", tool_count)
    if _hermes_cnt:
        _tool_parts.append("Hermes {} 个".format(_hermes_cnt))
    _tool_detail = " + ".join(_tool_parts) if _tool_parts else "{} 个".format(tool_count)

    # 初始化完成信息仅先落模板，end 事件延迟到 ready（拿到 io_lock）后统一发出，
    # 使「会话准备」覆盖 初始化 + 工作目录快照 + 排队等待 的完整前置窗口。
    # 选择摘要（本体库/数据库/外部 MCP）挂到 output_data，供 trace「会话准备」展开定位切错库。
    selection_summary = await _build_selection_summary(
        ontology_ids, datasource_names, mcp_server_names,
        datasource_ids=datasource_ids, username=username, session_token=session_token,
    )
    # 紧凑单行版放 message 行尾（折叠态也能扫一眼勾选），完整多行版在 output_data。
    selection_compact = " ｜ " + selection_summary.replace("\n", "；")
    _init_end_event = {
        "event_id": "trace_{}".format(uuid.uuid4().hex[:8]),
        "event_type": "trace_orchestrate_step_end",
        "parent_id": None, "depth": 0,
        "name": "会话准备",
        "status": "success",
        "message": "Agent 已{}{}（共 {} 工具：{}）{}".format(
            "缓存" if is_cached else "就绪",
            "，技能: {}".format(", ".join(all_skills)) if all_skills else "",
            tool_count,
            _tool_detail,
            selection_compact),
        "output_data": selection_summary,
        "category": "orchestrate",
        "collapsible": True, "collapsed": True,
    }

    logger.info("[计时] Pool init: {:.0f}ms (cached={})".format(
        (time.monotonic() - t0) * 1000, is_cached))

    # 在对话前拍摄工作目录快照（识别本次会话新增/修改的文件，供下载入口展示）
    # os.scandir $HOME 为同步 IO，丢线程池避免阻塞事件循环
    before_snapshot = await asyncio.to_thread(_snapshot_work_dir)

    # 意图识别 trace 延迟到 pool.chat() 获取 io_lock 后发送（status=ready），
    # 避免排队等待期间前端显示 "正在思考..."

    # 执行对话
    full_response = []
    thinking_content = []
    llm_first_token = False
    tool_events = collected_tool_events if collected_tool_events is not None else []
    planning_done = False  # 是否已发送 trace_llm_invoke_end
    planning_start = None  # 意图识别阶段开始时间（status=ready 时记录）
    planning_duration_ms = None  # 意图识别与任务规划阶段耗时（供步骤决策埋点）
    result_duration_ms = None  # 结果输出阶段耗时（供步骤决策埋点）
    current_llm_round = 0          # 当前 LLM 轮次（来自 bridge llm_round_start）
    llm_round_start_time = None    # 当前轮开始时间（now_cn）
    answer_round_start_time = None # 结果生成轮（答案轮）LLM 调用开始时间，每轮 llm_round_start 更新
    answer_first_token_time = None # 答案轮首个流式 token 时间（每轮 llm_round_start 重置，result 时为答案轮首 token）
    first_token_time = None        # 会话首个 token 到达时间（now_cn，供首轮直接作答兜底）
    last_completed_round = 0       # 最近完成的 LLM 轮次（工具归属到触发它的轮）
    pending_round_end = None       # 中间轮 end 推迟到该轮工具执行完后发：{"round": N, "duration_ms": ms}
    pending_round_start = None     # 中间轮 start 推迟到该轮首个工具开始时发；答案轮不触发工具故不展示

    def _build_round_end_event(round_no: int, duration_ms: int) -> dict:
        """构造中间轮 LLM 的 end 事件，output_data 补上该轮实际触发的工具清单。

        中间轮 LLM 的「输出」＝它本轮决定调用的工具；这些工具在 llm_round_end 之后
        才逐个 tool_start/tool_end，因此 end 事件推迟到工具执行完后（下一轮开始／首
        token／result）再发，此时 _round == round_no 的工具已齐全。
        """
        _cur = [t for t in tool_events if t.get("_round") == round_no]
        _labels = list(dict.fromkeys(_tool_cn_label(t["name"]) for t in _cur))
        _prev = [t for t in tool_events if t.get("_round") == (round_no - 1)]
        _message = ("本轮推理完成，触发 {} 个工具：{}".format(len(_cur), "、".join(_labels))) if _cur else "本轮 LLM 推理完成"
        return {
            "event_id": f"trace_{uuid.uuid4().hex[:8]}",
            "event_type": "trace_llm_round_end",
            "timestamp": now_cn().isoformat(),
            "parent_id": None, "depth": 0,
            "name": _llm_round_display(round_no, _prev),
            "status": "success",
            "message": _message,
            "output_data": ("本轮调用工具：{}".format("、".join(_labels))) if _labels else None,
            "duration_ms": duration_ms,
            "category": "llm",
            "collapsible": True, "collapsed": True,
        }

    def _settle_pending_round() -> list:
        """结算尚未完结的 LLM 轮：返回需要补发的 trace 事件列表。

        - pending_round_start 仍在 = 该轮未触发任何工具 = 答案轮。它与「结果生成」是同一次
          LLM 调用，直接丢弃其 start/end，不单独展示「第 N 轮」（与决策审计把答案轮折叠进
          「结果输出」保持一致）。
        - 否则 pending_round_end 是中间轮（已触发工具），补发其 end（output_data 带工具清单）。
        """
        nonlocal pending_round_start, pending_round_end
        events = []
        if pending_round_start is not None:
            pending_round_start = None
            pending_round_end = None
        elif pending_round_end is not None:
            events.append(_build_round_end_event(pending_round_end["round"], pending_round_end["duration_ms"]))
            pending_round_end = None
        return events

    def _tool_results_summary() -> str:
        """汇总本次会话所有工具调用结果，作为「结果生成」（答案轮）的输入上下文。"""
        if not tool_events:
            return ""
        summaries = []
        for te in tool_events:
            out = te.get("output_context", "")
            if out:
                summaries.append("[{}]: {}".format(_tool_cn_label(te["name"]), out[:300]))
        if not summaries:
            return ""
        return "工具调用结果摘要:\n" + "\n".join(summaries)

    try:
        # 取消检查：排队/初始化期间被 cancel 的任务，在拿到锁后中止；锁持有中则由 /cancel 端点 kill bridge
        cancel_check = lambda: _is_task_cancelled(task_id)
        # 拿到锁后回填 bridge 引用，供 /cancel/{task_id} 判断能否安全 kill
        on_active = lambda b: _running_tasks.get(task_id, {}).update({"bridge": b})

        async for event in pool.chat(model_key, model_config, final_message, session_id,
                                     task_id=task_id,
                                     conversation_history=conversation_history,
                                     ephemeral_system_prompt=skill_system_prompt,
                                     mcp_signature=mcp_signature,
                                     disabled_toolsets=disabled_toolsets,
                                     disabled_skills=disabled_skills,
                                     max_iterations=max_iterations,
                                     tool_memoization=tool_memoization,
                                     tool_trace_max_chars=_TRACE_DETAIL_MAX_CHARS,
                                     tool_result_max_chars=tool_result_max_chars,
                                     cancel_check=cancel_check,
                                     on_active=on_active,
                                     timeout=timeout,
                                     username=username,
                                     session_token=session_token or "",
                                     hermes_dir=hermes_dir):
            event_type = event.get("type", "")

            if event_type == "status":
                # Bridge 状态事件
                if event.get("status") == "queued":
                    # 排队等待中：发送心跳提示用户
                    yield json.dumps({
                        "type": "heartbeat",
                        "message": event.get("message", "正在排队等待...")
                    }, ensure_ascii=False) + "\n"
                elif event.get("status") == "ready":
                    # 锁已获取，正式开始：发送意图识别 trace
                    planning_start = now_cn()
                    # 「会话准备」耗时覆盖完整前置窗口（bridge 初始化 + 工作目录快照 + io_lock 排队等待）。
                    # 根决策总耗时以 start_mono（进入本函数即记）起算，若「会话准备」仍用 init_ms（仅 init_agent
                    # 内部耗时、缓存命中时为 0），则排队/快照这段时间不计入任何步骤 → 总耗时 > 步骤之和。
                    # 此处用单调时钟（t0 即 start_mono 来源）回填，使步骤之和与根决策总耗时对齐。
                    _init_window_ms = int((time.monotonic() - t0) * 1000)
                    if phase_timing is not None:
                        phase_timing["init_ms"] = _init_window_ms
                    # 发出延迟的「会话准备」end 事件（与决策审计同口径的前置窗口耗时）
                    if _init_end_event is not None:
                        _init_end_event["timestamp"] = now_cn().isoformat()
                        _init_end_event["duration_ms"] = _init_window_ms
                        yield json.dumps({"type": "trace", "event": _init_end_event}, ensure_ascii=False) + "\n"
                        _init_end_event = None
                    planning_event_id = "trace_{}".format(uuid.uuid4().hex[:8])
                    yield json.dumps({
                        "type": "trace",
                        "event": {
                            "event_id": planning_event_id,
                            "event_type": "trace_llm_invoke_start",
                            "timestamp": now_cn().isoformat(),
                            "parent_id": None, "depth": 0,
                            "name": "第1轮 · 意图识别与任务规划",
                            "status": "running",
                            "message": "正在分析问题并制定执行计划...",
                            "input_data": final_message[:2000] if final_message else None,
                            "category": "llm",
                            "collapsible": True, "collapsed": True,
                        }
                    }, ensure_ascii=False) + "\n"
                continue

            if event_type == "cancelled":
                # 任务被取消（pool.chat 在拿到锁后检测到 cancelled）：发出取消事件并结束流
                yield json.dumps({
                    "type": "cancelled",
                    "message": event.get("message", "任务已取消"),
                }, ensure_ascii=False) + "\n"
                return

            if event_type == "llm_round_start":
                # bridge 报告新一轮 LLM 调用开始（thinking spinner 触发）
                round_no = int(event.get("round", 0) or 0)
                current_llm_round = round_no
                llm_round_start_time = now_cn()
                # 记录每一轮 LLM 开始时间；到 result 时保留的是最后一轮（答案轮）的开始，
                # 即「结果生成」真实起点。中间轮首 token 是计划/前置说明文本，不能据此推断。
                answer_round_start_time = llm_round_start_time
                # 重置答案轮首 token 追踪：上一轮的 token（若为中间轮）只是计划文本
                answer_first_token_time = None
                if round_no >= 2:
                    # 先结算上一轮：中间轮补发其 end，答案轮（无工具）则丢弃（见 _settle_pending_round）
                    for _ev in _settle_pending_round():
                        yield json.dumps({"type": "trace", "event": _ev}, ensure_ascii=False) + "\n"
                    # 中间轮（LLM 观察工具结果后的再次推理）：start 事件推迟到该轮首个工具开始时再发。
                    # 答案轮（最后一轮、不触发工具）与「结果生成」是同一次 LLM 调用，不单独展示，
                    # 否则与决策审计不一致（审计里答案轮折叠进「结果输出」）。
                    # 名字带上本轮综合的工具标签，message 说明具体综合了哪些结果
                    prev_round_tools = [t for t in tool_events if t.get("_round") == (round_no - 1)]
                    if prev_round_tools:
                        _names = [_tool_cn_label(t["name"]) for t in prev_round_tools]
                        round_start_msg = "正在综合第 {} 轮触发的 {} 个工具结果：{}".format(
                            round_no - 1, len(_names), "、".join(_names))[:200]
                        _input_parts = []
                        for _t in prev_round_tools:
                            _out = _t.get("output_context", "") or _t.get("input_context", "")
                            if _out:
                                _input_parts.append("[{}] {}".format(_tool_cn_label(_t["name"]), _out[:400]))
                        round_input = ("上一步工具结果：\n" + "\n".join(_input_parts)) if _input_parts else None
                    else:
                        round_start_msg = "LLM 正在综合工具结果进一步推理..."
                        round_input = None
                    pending_round_start = {
                        "round": round_no,
                        "start_time": llm_round_start_time,  # 本轮 LLM 调用真实开始时间（答案轮时被 llm_round_end 清空，故先存下）
                        "event": {
                            "event_id": f"trace_{uuid.uuid4().hex[:8]}",
                            "event_type": "trace_llm_round_start",
                            "timestamp": now_cn().isoformat(),
                            "parent_id": None, "depth": 0,
                            "name": _llm_round_display(round_no, prev_round_tools),
                            "status": "running",
                            "message": round_start_msg,
                            "input_data": round_input[:2000] if round_input else None,
                            "category": "llm",
                            "collapsible": True, "collapsed": True,
                        },
                    }

            elif event_type == "llm_round_end":
                round_no = int(event.get("round", 0) or 0)
                round_duration_ms = int(event.get("duration_ms", 0) or 0)
                round_end_time = now_cn()
                # 收集每轮 LLM 耗时（round>=2 为中间轮），供步骤决策审计把「间隔」补成可度量步骤
                if round_no >= 2 and phase_timing is not None:
                    phase_timing.setdefault("llm_rounds", []).append({
                        "round": round_no, "duration_ms": round_duration_ms,
                    })
                # 记录本轮已完成，供随后启动的工具归属到「触发它的轮」
                last_completed_round = round_no
                if round_no == 1 and not planning_done:
                    # 首轮 LLM 完成 = 意图识别与任务规划结束（精确到首轮 LLM 真实结束时刻）
                    planning_done = True
                    prologue_ms = int((llm_round_start_time - (planning_start or pool_start)).total_seconds() * 1000) if llm_round_start_time and (planning_start or pool_start) else 0
                    invoke_duration_ms = int((round_end_time - (planning_start or pool_start)).total_seconds() * 1000)
                    planning_duration_ms = invoke_duration_ms
                    yield json.dumps({
                        "type": "trace",
                        "event": {
                            "event_id": f"trace_{uuid.uuid4().hex[:8]}",
                            "event_type": "trace_llm_invoke_end",
                            "timestamp": now_cn().isoformat(),
                            "parent_id": None, "depth": 0,
                            "name": "第1轮 · 意图识别与任务规划",
                            "status": "success",
                            "message": "规划完成（前置准备 {}ms + 首轮 LLM {}ms）".format(prologue_ms, round_duration_ms),
                            "duration_ms": invoke_duration_ms,
                            "category": "llm",
                            "collapsible": True, "collapsed": True,
                        }
                    }, ensure_ascii=False) + "\n"
                elif round_no >= 2:
                    # 中间轮结束：end 事件推迟到该轮触发的工具执行完后（下一轮开始／首 token／result）
                    # 再发，这样 output_data 才能补上「本轮调用工具」清单（工具在 llm_round_end 之后才执行）。
                    # bridge 现改为「轮结束（API 返回后）才发 llm_round_end」，答案轮的 token 会先于
                    # llm_round_end 到达，此时 pending_round_start 已被首 token 结算清空；只有中间轮
                    # （有工具，无 token）在 llm_round_end 到达时 pending_round_start 仍在。据此只登记
                    # 中间轮的 end，避免答案轮多出一条「第 N 轮」事件（答案轮折叠进「结果输出」）。
                    if pending_round_start is not None:
                        pending_round_end = {"round": round_no, "duration_ms": round_duration_ms}
                current_llm_round = 0
                llm_round_start_time = None

            elif event_type == "token":
                content = event.get("content", "")

                if not llm_first_token:
                    llm_first_token = True
                    first_token_time = now_cn()
                    # 首 token 到达：此前若有未完结的 LLM 轮，在此结算：
                    # 答案轮（无工具）被丢弃，中间轮补发 end（其工具已执行完）。
                    for _ev in _settle_pending_round():
                        yield json.dumps({"type": "trace", "event": _ev}, ensure_ascii=False) + "\n"
                    # 兜底：无 llm_round_start（极端场景）时取最后一个工具结束时间作为答案轮起点
                    if answer_round_start_time is None and tool_events:
                        _tool_ends = [t["_end_time"] for t in tool_events if t.get("_end_time")]
                        if _tool_ends:
                            answer_round_start_time = max(_tool_ends)
                    # 首轮 LLM 直接作答（无工具调用）：意图识别与任务规划到此结束
                    if not planning_done:
                        planning_done = True
                        planning_duration_ms = int((first_token_time - (planning_start or pool_start)).total_seconds() * 1000)
                        yield json.dumps({
                            "type": "trace",
                            "event": {
                                "event_id": f"trace_{uuid.uuid4().hex[:8]}",
                                "event_type": "trace_llm_invoke_end",
                                "timestamp": now_cn().isoformat(),
                                "parent_id": None, "depth": 0,
                                "name": "第1轮 · 意图识别与任务规划",
                                "status": "success",
                                "message": "直接回答，无需工具调用",
                                "duration_ms": planning_duration_ms,
                                "category": "llm",
                                "collapsible": True, "collapsed": True,
                            }
                        }, ensure_ascii=False) + "\n"
                    # 「结果生成」start 不在此发：首 token 可能是中间轮的计划文本，
                    # 这里发会把「结果生成」错误钉在工具执行之前。统一在 result 处补发。

                # 记录当前轮首个 token 时间（result 时为答案轮首 token，供「首 token 延迟」）
                if answer_first_token_time is None:
                    answer_first_token_time = now_cn()

                full_response.append(content)

                # 流式输出：实时推送 token 增量（前端累加；response_complete 时以完整内容为准）
                yield json.dumps({
                    "type": "content",
                    "content": content,
                    "status": "streaming",
                }, ensure_ascii=False) + "\n"

            elif event_type == "tool_start":
                # Bridge 回调（Hermes 0.18.2），通过 call_id 精确匹配 start/end；
                # 工具不再汇总成「本体查询」组，而是在 tool_end 时作为子事件挂到触发它的 LLM 轮下
                name = event.get("name", "unknown")
                call_id = event.get("call_id", "")
                tool_events.append({
                    "name": name,
                    "server": event.get("server"),
                    "call_id": call_id,
                    "input_context": event.get("message", ""),  # display_args (输入参数)
                    "output_context": "",  # 待 tool_end 填充
                    "_round": last_completed_round,  # 触发本工具的 LLM 轮次
                    "_start_time": now_cn(),
                    "_end_time": None,
                    "_event_id": f"trace_{uuid.uuid4().hex[:8]}",
                })
                # 该轮首个工具开始 = 确认此 LLM 轮为中间轮（非答案轮），此刻才补发它的 start 事件
                if pending_round_start is not None and pending_round_start.get("round") == last_completed_round:
                    yield json.dumps({"type": "trace", "event": pending_round_start["event"]}, ensure_ascii=False) + "\n"
                    pending_round_start = None

            elif event_type == "tool_end":
                # 通过 call_id 匹配 start，记录完成时间并实时发射该工具的 trace 事件
                # tool_end.message = function_result (输出), tool_end.display_args = 输入参数
                call_id = event.get("call_id", "")
                name = event.get("name", "unknown")
                matched = None
                for t in tool_events:
                    if t.get("call_id") == call_id and not t.get("_end_time"):
                        matched = t
                        break
                if matched is None:
                    # fallback: match by name
                    for t in tool_events:
                        if t.get("name") == name and not t.get("_end_time"):
                            matched = t
                            break
                if matched is not None:
                    matched["_end_time"] = now_cn()
                    # 保存输出结果（function_result），不覆盖输入参数
                    if event.get("message"):
                        matched["output_context"] = event.get("message")
                    # 如果 tool_end 也带 display_args，用它更新输入（更完整）
                    if event.get("display_args"):
                        matched["input_context"] = event.get("display_args")
                    tool_duration = int((matched["_end_time"] - matched["_start_time"]).total_seconds() * 1000) if matched.get("_start_time") else 0
                    input_data = matched.get("input_context", "")
                    output_data = matched.get("output_context", "")
                    yield json.dumps({
                        "type": "trace",
                        "event": {
                            "event_id": matched.get("_event_id"),
                            "event_type": "trace_tool",
                            "timestamp": now_cn().isoformat(),
                            "parent_id": None, "depth": 0,
                            "name": _tool_cn_label(matched["name"]),
                            "status": "success",
                            "message": (output_data or input_data)[:80] if (output_data or input_data) else "",
                            "duration_ms": tool_duration,
                            "input_data": input_data[:_TRACE_DETAIL_MAX_CHARS] if input_data else None,
                            "output_data": output_data[:_TRACE_DETAIL_MAX_CHARS] if output_data else None,
                            "category": "tool",
                            "collapsible": True, "collapsed": True,
                        }
                    }, ensure_ascii=False) + "\n"

            elif event_type == "thinking":
                content = event.get("content", "")
                if content:
                    thinking_content.append(content)
                    yield json.dumps({
                        "type": "thinking",
                        "content": content
                    }, ensure_ascii=False) + "\n"

            elif event_type == "clarify":
                # Agent 需要向用户澄清：降级为 trace 提示（非交互，agent 自行判断继续）
                question = event.get("question", "")
                choices = event.get("choices", [])
                # 登记待回答澄清：下一轮用户消息作为答案注入后重跑
                if question:
                    _pending_clarify[session_id] = {
                        "question": question,
                        "choices": list(choices) if choices else [],
                        "multi_select": bool(event.get("multi_select", False)),
                        "created_at": time.time(),
                    }
                if question:
                    msg = f"智能体需要澄清：{question}"
                    if choices:
                        msg += f"（可选：{' / '.join(str(c) for c in choices)}）"
                    yield json.dumps({
                        "type": "trace",
                        "event": {
                            "event_id": f"trace_{uuid.uuid4().hex[:8]}",
                            "event_type": "trace_clarify",
                            "timestamp": now_cn().isoformat(),
                            "parent_id": None, "depth": 0,
                            "name": "澄清",
                            "status": "running",
                            "message": msg,
                            "category": "llm",
                            "collapsible": True, "collapsed": True,
                        }
                    }, ensure_ascii=False) + "\n"

            elif event_type == "result":
                _llm_metrics = event.get("metrics") or {}
                if _llm_metrics:
                    logger.info("[LLM指标] " + json.dumps(_llm_metrics, ensure_ascii=False))
                    if phase_timing is not None:
                        phase_timing["llm_metrics"] = _llm_metrics
                if event.get("status") == "ok":
                    # 收尾：若最后一个 LLM 轮尚未结算（无下一轮／无 token 场景），在此结算
                    for _ev in _settle_pending_round():
                        yield json.dumps({"type": "trace", "event": _ev}, ensure_ascii=False) + "\n"
                    response_text = event.get("response") or ""
                    # result.response 是 Hermes run_conversation 的完整 final_response（权威完整），
                    # 优先采用；token 累积仅在 response 为空时兜底（与 _chat_hermes_pool 对齐）。
                    final_text = response_text or ("".join(full_response) if full_response else "")

                    # 结果生成 start：统一在此补发（result = 最终答案已确认），
                    # 保证展示顺序落在所有工具之后。起点取答案轮 LLM 开始时间，
                    # 时长 = 答案轮开始 → 回答完成；首 token 可能属于中间轮计划文本，不能作起点。
                    if answer_round_start_time is not None:
                        result_start_time = answer_round_start_time
                    elif first_token_time is not None:
                        result_start_time = first_token_time
                    elif tool_events:
                        result_start_time = tool_events[-1]["_end_time"] or tool_events[-1]["_start_time"]
                    else:
                        result_start_time = now_cn()
                    result_input = _tool_results_summary() or final_message
                    yield json.dumps({
                        "type": "trace",
                        "event": {
                            "event_id": f"trace_{uuid.uuid4().hex[:8]}",
                            "event_type": "trace_llm_output_start",
                            "timestamp": result_start_time.isoformat(),
                            "parent_id": None, "depth": 0,
                            "name": "结果生成",
                            "status": "running",
                            "message": "正在生成回答...",
                            "input_data": result_input[:2000] if result_input else None,
                            "category": "llm",
                            "collapsible": True, "collapsed": True,
                        }
                    }, ensure_ascii=False) + "\n"

                    # Send LLM output end
                    final_len = len(final_text) if final_text else 0
                    result_duration = int((now_cn() - result_start_time).total_seconds() * 1000) if result_start_time else event.get("duration_ms")
                    result_duration_ms = result_duration
                    # 首 token 延迟 = 答案轮 LLM 调用开始 → 答案轮首个流式 token（纯模型首字耗时）
                    first_token_latency_ms = int((answer_first_token_time - answer_round_start_time).total_seconds() * 1000) if answer_first_token_time and answer_round_start_time else None
                    if phase_timing is not None:
                        phase_timing["planning_ms"] = planning_duration_ms
                        phase_timing["result_ms"] = result_duration_ms
                        if first_token_latency_ms is not None:
                            phase_timing["first_token_ms"] = first_token_latency_ms
                    output_msg = "回答已生成（{} 字符）".format(final_len)
                    if first_token_latency_ms is not None:
                        output_msg += "，首 token 延迟 {}ms".format(first_token_latency_ms)
                    # 决策审计耗时终点：与最后一个 trace 事件（结果生成）对齐，
                    # 不含后续 Word 生成 / 文件快照扫描 / MinIO 上传 / 后端登记等收尾后处理
                    if phase_timing is not None:
                        phase_timing["result_end_mono"] = time.monotonic()
                    yield json.dumps({
                        "type": "trace",
                        "event": {
                            "event_id": "trace_{}".format(uuid.uuid4().hex[:8]),
                            "event_type": "trace_llm_output_end",
                            "timestamp": now_cn().isoformat(),
                            "parent_id": None, "depth": 0,
                            "name": "结果生成",
                            "status": "success",
                            "message": output_msg,
                            "output_data": final_text[:_TRACE_DETAIL_MAX_CHARS] if final_text else None,
                            "duration_ms": result_duration,
                            "category": "llm",
                            "collapsible": True, "collapsed": True,
                        }
                    }, ensure_ascii=False) + "\n"

                    # Send content + done
                    yield json.dumps({
                        "type": "content",
                        "content": final_text or "",
                        "status": "response_complete"
                    }, ensure_ascii=False) + "\n"

                    # 回答内容过长（前端会截断显示）时，把完整内容生成 Word 文档供下载。
                    # 文件处理整体防御化：Word 生成 / 目录扫描 / MinIO 上传都是阻塞 I/O，
                    # 丢线程池执行；且任何一步失败只降级，绝不让 done 事件因之丢失或卡住。
                    generated_files: list = []
                    try:
                        word_doc = None
                        if final_text and len(final_text) > WORD_GENERATION_THRESHOLD:
                            logger.info(f"[Pool] 回答内容过长({len(final_text)} 字符)，生成 Word 文档")
                            word_doc = await asyncio.to_thread(_generate_response_word, session_id, final_text, before_snapshot)

                        # 检测本次会话生成的文件（仅本会话输出文本引用的路径 + Word 文档，供前端展示下载入口）
                        tool_outputs = "\n".join(te.get("output_context", "") for te in tool_events)
                        generated_files = await asyncio.to_thread(
                            _collect_generated_files, session_id, before_snapshot,
                            f"{final_text or ''}\n{tool_outputs}",
                            [word_doc] if word_doc else None,
                        )
                        await asyncio.to_thread(_upload_generated_files_to_minio, session_id, generated_files, username, scope)
                        # 登记到后端「非结构化数据管理」（tm_file_upload），失败静默降级
                        await _register_generated_files(session_id, generated_files, username, scope)
                    except Exception as e:
                        logger.warning(f"[Pool] 生成文件处理失败（降级，不影响主流程）: {e}")

                    done_event = {
                        "type": "done",
                        "content": final_text or "",
                        "session_id": session_id,
                        "task_id": task_id,
                    }
                    if generated_files:
                        done_event["generated_files"] = generated_files
                    yield json.dumps(done_event, ensure_ascii=False) + "\n"

                    logger.info("[Pool] Chat complete: {} chars, {}ms, files={}".format(final_len, result_duration, len(generated_files)))
                else:
                    yield json.dumps({
                        "type": "error",
                        "message": event.get("error", "未知错误")
                    }, ensure_ascii=False) + "\n"

            elif event_type == "error":
                # bridge 被杀（/cancel 端点 kill）时 read_event_stream 以 error 收尾，转成取消语义
                if _is_task_cancelled(task_id):
                    yield json.dumps({
                        "type": "cancelled",
                        "message": "任务已取消",
                    }, ensure_ascii=False) + "\n"
                else:
                    yield json.dumps({
                        "type": "error",
                        "message": event.get("error", "Bridge 通信错误")
                    }, ensure_ascii=False) + "\n"
                return

    except Exception as e:
        logger.error(f"[Pool] Chat stream error: {e}")
        yield json.dumps({
            "type": "error",
            "message": f"Hermes Agent 对话异常: {str(e)}"
        }, ensure_ascii=False) + "\n"


async def _chat_hermes_pool(
    model_key: str,
    model_config: dict,
    message: str,
    session_id: str,
    timeout: int | None = None,
    ephemeral_system_prompt: str = "",
    mcp_signature: str = "",
    disabled_toolsets: Optional[list] = None,
    disabled_skills: Optional[list] = None,
    max_iterations: Optional[int] = None,
    tool_memoization: Optional[tuple] = None,
    tool_result_max_chars: Optional[int] = None,
    collected_tool_events: Optional[List] = None,
    phase_timing: Optional[dict] = None,
    conversation_history: Optional[list] = None,
    task_id: str = "",
    username: str = "",
    session_token: str = "",
    hermes_dir: str = "",
) -> str:
    """通过持久化 AIAgent 进程池进行单次对话（非流式），返回完整回答文本。

    复用已缓存的 AIAgent 实例，消除子进程冷启动（~70s → 首次 ~10s，后续 ~0s）。
    result 事件携带完整 response；若桥进程启用了流式 token，则用累积 token 兜底。
    collected_tool_events: 若传入列表，则本次会话的工具调用事件同步填充（供步骤决策上报）。
    """
    pool = get_hermes_pool()
    full_response: List[str] = []
    final_text: Optional[str] = None
    error_msg: Optional[str] = None
    tool_events = collected_tool_events if collected_tool_events is not None else []
    chat_start = now_cn()  # 前置窗口起点（init + 快照 + 排队 + 首轮 LLM 的合计起点，供「会话准备」步骤）
    ready_time = None      # 拿到 io_lock 时刻（status=ready）；「会话准备」到此结束
    first_tool_start = None
    last_tool_end = None
    last_completed_round = 0   # 最近完成的 LLM 轮次（工具归属到触发它的轮）
    round1_end_time = None     # 首轮 LLM 结束时刻（planning_ms 对齐流式口径）
    last_llm_round_end = None  # 最近一轮 LLM 结束时刻（result_ms 估算）
    result_time = None

    # 不提前 return：让 pool.chat 生成器自然走完（result 是最后一个事件），
    # 从而执行其 finally 释放 bridge 的 _io_lock，避免锁泄漏。
    async for event in pool.chat(
        model_key, model_config, message, session_id,
        conversation_history=conversation_history,
        ephemeral_system_prompt=ephemeral_system_prompt,
        mcp_signature=mcp_signature,
        disabled_toolsets=disabled_toolsets,
        disabled_skills=disabled_skills,
        max_iterations=max_iterations,
        tool_memoization=tool_memoization,
        tool_trace_max_chars=_TRACE_DETAIL_MAX_CHARS,
        tool_result_max_chars=tool_result_max_chars,
        timeout=timeout,
        task_id=task_id,
        username=username,
        session_token=session_token,
        hermes_dir=hermes_dir,
    ):
        event_type = event.get("type", "")

        if event_type == "status":
            # 非流式无「会话准备」trace，但仍需记录 io_lock 就绪时刻，把 init+快照+排队归入「会话准备」步骤
            if event.get("status") == "ready":
                ready_time = now_cn()
        elif event_type == "llm_round_end":
            round_no = int(event.get("round", 0) or 0)
            # 记录本轮已完成，供随后启动的工具归属到「触发它的轮」（与流式路径一致）
            last_completed_round = round_no
            last_llm_round_end = now_cn()
            if round_no == 1:
                round1_end_time = last_llm_round_end
            # 收集每轮 LLM 耗时（round>=2 为中间轮），供步骤决策审计把「间隔」补成可度量步骤
            if round_no >= 2 and phase_timing is not None:
                phase_timing.setdefault("llm_rounds", []).append({
                    "round": round_no,
                    "duration_ms": int(event.get("duration_ms", 0) or 0),
                })
        elif event_type == "token":
            full_response.append(event.get("content", ""))
        elif event_type == "tool_start":
            if first_tool_start is None:
                first_tool_start = now_cn()
            tool_events.append({
                "name": event.get("name", "unknown"),
                "server": event.get("server"),
                "call_id": event.get("call_id", ""),
                "input_context": event.get("message", ""),
                "output_context": "",
                "_round": last_completed_round,  # 触发本工具的 LLM 轮次
                "_start_time": now_cn(),
                "_end_time": None,
            })
        elif event_type == "tool_end":
            call_id = event.get("call_id", "")
            name = event.get("name", "unknown")
            last_tool_end = now_cn()
            for te in tool_events:
                if te.get("call_id") == call_id and not te.get("_end_time"):
                    te["_end_time"] = now_cn()
                    if event.get("message"):
                        te["output_context"] = event.get("message")
                    if event.get("display_args"):
                        te["input_context"] = event.get("display_args")
                    break
            else:
                for te in tool_events:
                    if te.get("name") == name and not te.get("_end_time"):
                        te["_end_time"] = now_cn()
                        if event.get("message"):
                            te["output_context"] = event.get("message")
                        if event.get("display_args"):
                            te["input_context"] = event.get("display_args")
                        break
        elif event_type == "clarify":
            # 登记待回答澄清：下一轮用户消息作为答案注入后重跑（与流式路径一致）
            question = event.get("question", "")
            if question:
                _pending_clarify[session_id] = {
                    "question": question,
                    "choices": list(event.get("choices", [])) or [],
                    "multi_select": bool(event.get("multi_select", False)),
                    "created_at": time.time(),
                }
        elif event_type == "result":
            result_time = now_cn()
            _llm_metrics = event.get("metrics") or {}
            if _llm_metrics:
                logger.info("[LLM指标] " + json.dumps(_llm_metrics, ensure_ascii=False))
                if phase_timing is not None:
                    phase_timing["llm_metrics"] = _llm_metrics
            if event.get("status") == "ok":
                response_text = event.get("response") or ""
                # result.response 是 Hermes run_conversation 的完整 final_response（权威完整），
                # 优先采用；token 累积仅在 response 为空时兜底。此前优先用 token 拼接，
                # token 逐块经 bridge stdout 传输，偶发丢块会把回答截断。
                final_text = response_text or ("".join(full_response) if full_response else "")
            else:
                error_msg = event.get("error", "未知错误")
        elif event_type == "error":
            error_msg = event.get("error", "Bridge 通信错误")

    if phase_timing is not None:
        planning_ms = None
        result_ms = None
        # 「会话准备」= 进入函数 → 拿到 io_lock（含 init + 快照 + 排队）；「意图识别」= ready → 首轮 LLM 结束。
        # 与流式路径同口径。旧桥无 llm_round 事件时回退首个工具开始；无 ready 事件（极端）时回退函数入口近似。
        planning_anchor = ready_time or chat_start
        phase_timing["init_ms"] = int((planning_anchor - chat_start).total_seconds() * 1000) if ready_time else 0
        if round1_end_time:
            planning_ms = int((round1_end_time - planning_anchor).total_seconds() * 1000)
        elif first_tool_start:
            planning_ms = int((first_tool_start - planning_anchor).total_seconds() * 1000)
        if result_time:
            result_start = last_tool_end or last_llm_round_end or first_tool_start or chat_start
            result_ms = int((result_time - result_start).total_seconds() * 1000)
        phase_timing["planning_ms"] = planning_ms
        phase_timing["result_ms"] = result_ms

    if final_text is not None:
        return final_text
    raise RuntimeError(error_msg or "Hermes 对话未返回结果")


class HermesStreamRequest(BaseModel):
    message: str
    session_id: Optional[str] = None
    skills: Optional[List[str]] = None
    ontology_names: Optional[List[str]] = None
    """可选：本体实例名列表（对外 API 用「实例名」或「租户名 / 实例名」，自动映射为本体实例 ID）"""
    ontology_ids: Optional[List[str]] = None
    """可选（兼容旧字段/前端内部）：本体ID列表"""
    model: Optional[str] = None
    """可选：模型名（如 deepseek-chat），从平台模型管理中选择"""
    scope: Optional[str] = None
    """可选：记忆隔离命名空间（watch=主动值守 / modeling=交互式本体建模；空=本体智能体，保持旧版画像 key）"""
    datasource_names: Optional[List[str]] = None
    """可选：本会话勾选的数据库（数据源名称）列表；空列表=显式不查库，None=不收口（旧行为）"""
    datasource_ids: Optional[List[str]] = None
    """可选：本会话勾选的数据库（数据源 ID）列表；优先于 datasource_names 做精确匹配（名字可重名/改名，ID 稳定）"""
    mcp_server_names: Optional[List[str]] = None
    """可选：本会话勾选的外部 MCP 服务名称列表；空列表=不挂载任何外部 MCP，None=挂载全部（旧行为）"""
    proactive: Optional[bool] = False
    """可选：主动值守推送（true=系统生成的提示不写入会话历史的用户消息、也不萃取画像/长期记忆）"""


@router.post("/chat/stream")
async def hermes_chat_stream(req: HermesStreamRequest, request: Request, auth: dict = Depends(require_auth)):
    """
    流式与 Hermes 智能体对话
    - 返回 SSE 流，包含思维链、内容、状态等事件
    - 支持通过 task_id 取消任务
    - 支持传入 ontology_ids 启用本体知识库查询技能（支持多个知识库）
    - 支持传入 model 选择平台模型管理中配置的模型
    - 必须从前端选择模型，不从其他来源读取模型配置
    - Hermes CLI 必须可用
    """
    if not req.message.strip():
        raise HTTPException(status_code=400, detail="消息不能为空")

    # 检查 Hermes CLI 是否可用
    if not _is_hermes_available():
        raise HTTPException(status_code=503, detail="Hermes CLI 不可用，请检查服务配置")

    # 登录用户身份（JWT sub = username）；内部直连旁路时为 None，回落 agent 兜底
    username = (auth or {}).get("sub")
    session_id = req.session_id or _new_session_id()
    # 短时会话 token（服务端签发、不可伪造），供 terminal/execute_code 直连平台 REST 携带身份；
    # scopeRef 登记到会话，供会话结束/删除时撤销作用域
    minted = await _mint_session_token(request, req.datasource_ids)
    session_token = minted[0] if minted else None
    if minted and minted[1]:
        _session_scope_refs[session_id] = minted[1]
    task_id = str(uuid.uuid4())

    # 多轮记忆诊断：入参 vs 生效 session_id。若前端正确带回，第二次请求这里两值应相等；
    # 否则 req.session_id 为 None（前端没传回），每次都会生成新 session。
    logger.info(f"[记忆] 入参 session_id={req.session_id!r}, 生效 session_id={session_id}, message={req.message[:40]!r}")

    # 耗时打点：记录各阶段耗时
    _t0 = time.monotonic()

    # 解析模型配置：必须从前端传递的 model 参数读取
    if not req.model:
        raise HTTPException(status_code=400, detail="请先选择模型")

    # 四项相互独立（仅外部 MCP 依赖上面已铸好的 session_token），并发解析：
    # 冷缓存时把「模型配置 / 本体 ID / 外部 MCP 列表 / 执行参数」四串行后端往返压成一次。
    model_config, resolved_ontology_ids, external_servers, mem_cfg = await asyncio.gather(
        _resolve_model_config(req.model),
        _resolve_ontology_ids(req.ontology_names or req.ontology_ids),
        _fetch_external_mcp_servers(username, session_token),
        _resolve_agent_memory_config(req.scope or ""),
    )
    if not model_config or not model_config.get("api_key"):
        raise HTTPException(status_code=400, detail=f"模型配置无效: {req.model}，请检查模型管理中的配置")
    model_config = {**model_config, "default_reasoning_effort": mem_cfg.get("default_reasoning_effort", _DEFAULT_AGENT_REASONING_EFFORT)}

    _t1 = time.monotonic()
    logger.info(f"[计时] 解析模型配置: {(_t1 - _t0)*1000:.0f}ms, model={model_config.get('model')}")

    # 精准控制上下文：仅勾选的外部 MCP 才挂载/注入；mcp_server_names 为 None 时保持旧行为（挂载全部）
    external_servers = _filter_external_servers_by_names(external_servers, req.mcp_server_names)

    # KB 启用状态（后端从工具开关派生：禁用名单覆盖全集=关闭）。关闭时不挂载 ontomind-kb、
    # 不注入 KB 规则——trace 不展示 KB 技能、LLM 不生成 sparql。
    kb_enabled = mem_cfg.get("kb_enabled", True)

    # 解析消息中的技能
    cleaned_message, parsed_skills = parse_skills_from_message(req.message)
    all_skills = list(set((req.skills or []) + parsed_skills))

    # 若上一轮 agent 发起过澄清，本轮消息即为澄清答案：包装后注入，直接继续上一轮任务
    _pending_clarify_req = _pending_clarify.pop(session_id, None)
    if _pending_clarify_req:
        final_message = (
            f"[系统] 用户对你上一轮澄清问题「{_pending_clarify_req['question']}」的回答是："
            f"「{req.message}」。请结合对话历史中用户上一轮的原始请求，直接按此回答继续执行，"
            f"不要再就同一问题发起澄清。"
        )
    else:
        final_message = cleaned_message if parsed_skills else req.message

    if all_skills and not final_message.strip():
        final_message = "请根据技能定义开始执行任务"

    # 技能声明的本体绑定（SKILL.md frontmatter 的 metadata.hermes.ontology_name）优先；
    # 否则用前端手动选择的本体（对外 API ontology_names / 前端底部选择器）
    # 读取 SKILL.md 是同步文件 IO，丢线程池避免阻塞事件循环（并发会话不再互相拖慢）。
    skill_bound_names = await asyncio.to_thread(
        _extract_skill_ontology_names, all_skills, username)
    skill_bound_ids = await _resolve_ontology_ids(skill_bound_names)
    effective_ontology_ids = skill_bound_ids or resolved_ontology_ids

    # 本体库是否实际挂载：工具级开关（mcp.kb.enabled / disabled-tools 全禁）开 且 本会话选定了本体。
    # 未选本体时不挂载 ontomind-kb MCP，避免 LLM 在只勾选数据库/外部 MCP 时仍调
    # list_ontologies / sparql_query 查本体库。
    kb_active = kb_enabled and bool(effective_ontology_ids)

    # 只要最终确定了本体库（技能绑定或手动选择）且 KB 启用（工具开关未全部关闭），
    # 就自动添加 ontomind-kb 技能（保证知识库工具可用）。
    if effective_ontology_ids and kb_enabled and "ontomind-kb" not in all_skills:
        all_skills.append("ontomind-kb")

    # KB 关闭（工具全关）时剔除 all_skills 里残留的 ontomind-kb，避免 trace 仍展示 KB 技能、
    # LLM 仍生成 sparql 查询。
    if not kb_enabled and "ontomind-kb" in all_skills:
        all_skills.remove("ontomind-kb")

    # 构建带 MCP 状态提示的消息（KB 关闭时传入 None 跳过 KB 规则注入，外部 MCP schema 仍注入）
    final_message, kb_system_rules = await _build_mcp_aware_message(
        final_message, all_skills, effective_ontology_ids if kb_active else None,
        scope=req.scope or "",
        username=username,
        external_servers=external_servers,
        datasource_names=req.datasource_names,
        datasource_ids=req.datasource_ids,
        session_token=session_token,
    )

    # 清理过期会话（防止内存泄漏）
    _cleanup_expired_sessions()

    # 内存中保存会话历史（先尝试从 Redis 恢复重启前的历史）
    if session_id not in _sessions:
        if not _restore_session(session_id):
            _sessions[session_id] = []
    # 越权防护：会话已归属他人时拒绝写入，防止向他人会话注入消息、借 agent 回复窥探其历史
    _owner = _session_owner.get(session_id)
    if _owner is not None and _owner != "" and _owner != username:
        raise HTTPException(status_code=404, detail="会话不存在")
    _session_owner.setdefault(session_id, username or "")
    # 主动值守推送：系统生成的监控提示不作为「用户消息」写入会话历史（仅保留助手的推送回复）
    if not req.proactive:
        _sessions[session_id].append({"role": "user", "content": req.message})
    _session_last_active[session_id] = time.time()
    _persist_session(session_id, req.scope or "")

    # 拍摄技能目录快照，会话结束后对比出自演进新生成/修改的技能，同步到 MinIO
    # （os.walk + stat 全部技能文件，同步执行会阻塞事件循环，丢线程池）
    skills_before = await asyncio.to_thread(_snapshot_skills_dir)

    # 解析技能（两种路径都需要；缓存未命中时会启动 hermes CLI 子进程）
    cli_names = await asyncio.to_thread(_get_cli_skill_names)
    cli_skills = [s for s in all_skills if s in cli_names]

    _t2 = time.monotonic()
    logger.info(f"[计时] 获取技能列表: {(_t2 - _t1)*1000:.0f}ms, cli_names_total={len(cli_names)}, all_skills={all_skills}, matched_cli={cli_skills}")

    # ── 结果缓存：同「技能+问题」短 TTL 内复用上次回答，跳过 LLM 推理 + 工具执行 ──
    # 主动值守推送（系统生成）/澄清续答/屏蔽名单技能不缓存；命中直接回放上次回答，
    # 不落记忆/决策/技能同步（与 /chat 非流式缓存命中语义一致）。
    if (not req.proactive and mem_cfg.get("result_cache_enabled", True)
            and not _pending_clarify_req and not _result_cache_blocked(all_skills, mem_cfg)):
        _ck = _result_cache_key(username, req.scope or "", req.model, all_skills, req.message)
        _hit = _result_cache.get(_ck)
        if _hit is not None and time.monotonic() - _hit[0] < float(mem_cfg.get("result_cache_ttl_seconds", 300)):
            _cached_reply = _hit[1]
            if session_id in _sessions:
                _sessions[session_id].append({"role": "assistant", "content": _cached_reply})
                _session_last_active[session_id] = time.time()
                _persist_session(session_id, req.scope or "")
            logger.info(f"[Cache] 流式结果缓存命中: {len(_cached_reply)} 字符 (skills={all_skills})")
            await _sync_turn_to_chat_session(username, session_id, req.message, _cached_reply,
                                             task_id)

            async def _cached_stream():
                cached_content = "（缓存命中：本回答复用自上次同请求结果，TTL 内未重新执行）\n\n" + _cached_reply
                # 与正常流首事件对齐：先回传 session_id，前端据此延续多轮记忆
                yield json.dumps({"type": "session_id", "session_id": session_id}, ensure_ascii=False) + "\n"
                yield json.dumps({
                    "type": "content",
                    "content": cached_content,
                    "status": "response_complete",
                }, ensure_ascii=False) + "\n"
                yield json.dumps({
                    "type": "done",
                    "content": cached_content,
                    "session_id": session_id,
                    "task_id": task_id,
                }, ensure_ascii=False) + "\n"

            return StreamingResponse(
                _cached_stream(),
                media_type="application/x-ndjson",
                headers={
                    "Cache-Control": "no-cache",
                    "Connection": "keep-alive",
                    # 显式关闭反向代理缓冲：nginx 已配 proxy_buffering off，k8s ingress /
                    # 其它代理默认会缓冲 NDJSON，导致 token 攒到最后一起到达。
                    "X-Accel-Buffering": "no",
                    "X-Task-Id": task_id,
                }
            )

    # ── v2 优化路径：持久化 AIAgent 进程池 ──────────────────────
    if _USE_HERMES_POOL:
        try:
            # 依据函数开头已解析的 mem_cfg 准备 per-bridge 独立配置目录（闭包内引用，避免流内重复拉取）
            # （包含 MCP Server 设置 + 禁用技能名单），桥进程初始化依赖 config.yaml
            # 写 config.yaml + 软链 + 扫描 SKILL.md 全是同步文件 IO，丢线程池执行，
            # 避免每轮对话阻塞事件循环、拖慢同进程内其它并发会话。
            bridge_dir = await asyncio.to_thread(
                _prepare_bridge_config, model_config, external_servers, kb_active,
                disabled_skills=mem_cfg.get("disabled_skills"))

            # 构建技能系统提示词：通过 AIAgent.ephemeral_system_prompt 机制注入，
            # 会让 Hermes 将技能指令作为系统级指令（而非用户消息中的软建议）强制执行
            skill_system_prompt = kb_system_rules + _current_time_note() + _turn_instruction_suffix(req.scope or "", bool(mem_cfg.get("direct_db_access_enabled", True)))
            if all_skills:
                skill_ctx = await asyncio.to_thread(
                    _get_disk_skill_context, all_skills,
                    include_cli_skills=True, username=username)
                if skill_ctx:
                    skill_system_prompt = kb_system_rules + _current_time_note() + skill_ctx + _turn_instruction_suffix(req.scope or "", bool(mem_cfg.get("direct_db_access_enabled", True)))
                    logger.info(f"[技能注入] Pool路径: 已构建 {len(all_skills)} 个技能的 ephemeral_system_prompt ({len(skill_system_prompt)} 字符)")
                else:
                    # skill_ctx 为空只可能是 all_skills 全为内置 ontomind-kb（无 SKILL.md，工具走 MCP 注入），
                    # 属正常情况，降级为 info 避免误导排查
                    logger.info(f"[技能注入] Pool路径: {len(all_skills)} 个技能均为内置 MCP 技能（无 SKILL.md，工具走 MCP 注入），跳过 SKILL.md 正文注入")
            elif (req.scope or "") != "modeling":
                _skill_catalog = await asyncio.to_thread(
                    _build_skill_catalog_hint, username, mem_cfg.get("disabled_skills"))
                if _skill_catalog:
                    skill_system_prompt += "\n\n" + _skill_catalog

            # 注入本会话此前已生成的文件清单 + 小文件内容（MinIO，跨重建可用），
            # 让「把如上报告转 word」这类追问能直接回读之前生成的报告，不再「找不到文件」。
            # MinIO list_objects 无超时，必须限时降级，否则 MinIO 不可达会吊住 SSE 流启动（前端一直「思考中」）。

            # 用户消息保持干净，不嵌入技能指令（技能指令通过 ephemeral_system_prompt 传递）
            pool_message = final_message

            _t3 = time.monotonic()
            logger.info("[计时] 写入配置+Pool准备: {:.0f}ms".format((_t3 - _t2) * 1000))

            # 延迟初始化：不在 StreamingResponse 之前阻塞，
            # 改为在流内由 _stream_hermes_pool 懒初始化，
            # 这样 SSE 连接立即可用，bridge 创建期间前端能看到初始化进度
            pool = get_hermes_pool()

            # 文件上下文 + 分层记忆（摘要 + 萃取事实 + 用户画像 + 跨会话相关记忆）并行构建。
            # 两者相互独立、各自限时降级（MinIO 6s / 记忆 8s），并行后最坏 14s→8s，
            # 避免串行叠加抬高 SSE 流启动延迟（前端一直「思考中」）。
            async def _safe_files_ctx():
                try:
                    return await asyncio.wait_for(_build_session_files_context(session_id, username, req.scope or ""), timeout=6)
                except Exception as e:
                    logger.warning(f"[Pool] 读取会话生成文件上下文超时/失败，降级跳过: {e}")
                    return ""

            async def _safe_memory_ctx():
                try:
                    return await asyncio.wait_for(
                        _build_memory_context_block(session_id, username, mem_cfg, user_msg=req.message, scope=req.scope or ""),
                        timeout=8,
                    )
                except Exception as e:
                    logger.warning(f"[记忆] 构建记忆上下文超时/失败，降级跳过: {e}")
                    return ""

            files_ctx, _memory_ctx = await asyncio.gather(_safe_files_ctx(), _safe_memory_ctx())
            if files_ctx:
                skill_system_prompt += "\n\n" + files_ctx
            if _memory_ctx:
                skill_system_prompt += "\n\n" + _memory_ctx

            # 构建本轮要传给 Hermes 的历史（排除当前这轮 user 消息；proactive 推送不 append
            # user，故不排除，避免误删上一轮中断留下的悬空 user 消息）
            conversation_history = _build_history_for_llm(
                session_id,
                max_turns=mem_cfg["max_turns"],
                max_total_chars=mem_cfg["max_total_chars"],
                max_single_chars=mem_cfg["max_single_chars"],
                exclude_current_user=not req.proactive,
            )
            logger.info(
                f"[记忆] session_id={session_id}, 传入历史 {len(conversation_history)} 条: "
                + ", ".join(f"{m['role']}:{m['content'][:20]!r}" for m in conversation_history)
            )

            # 返回 SSE 流（agent 在流内懒初始化）
            async def pool_event_generator():
                # ★ 断线续跑：把「驱动 agent 聊天」放到独立后台任务，SSE 生成器只从队列读事件。
                # 客户端断开（F5/关页面）时只取消 SSE 读取端，driver 任务继续跑完并落会话历史，
                # 前端刷新回来可通过 GET /hermes/sessions/{id} 读到完整回复。
                queue: asyncio.Queue = asyncio.Queue(maxsize=1000)

                async def _drive_chat():
                    full_content = []
                    collected_tool_events: List = []
                    phase_timing: dict = {}
                    completed = False
                    chat_end_mono = None  # 对话流结束时刻（决策埋点用，不含收尾后处理）
                    try:
                        async with _dots_concurrency_guard(req.scope or ""):
                            async for event in _stream_hermes_pool(
                                model_key=req.model,
                                model_config=model_config,
                                final_message=pool_message,
                                session_id=session_id,
                                task_id=task_id,
                                all_skills=all_skills,
                                ontology_ids=effective_ontology_ids if kb_active else None,
                                datasource_names=req.datasource_names,
                                mcp_server_names=req.mcp_server_names,
                                datasource_ids=req.datasource_ids,
                                timeout=int(mem_cfg.get("hermes_timeout_seconds", _HERMES_TIMEOUT_DEFAULT)),
                                init_result=None,  # 懒初始化，在流内执行
                                skill_system_prompt=skill_system_prompt,
                                mcp_signature=_mcp_signature_with_kb(external_servers, kb_active),
                                disabled_toolsets=mem_cfg.get("disabled_toolsets"),
                                disabled_skills=mem_cfg.get("disabled_skills"),
                                max_iterations=mem_cfg.get("max_iterations"),
                                tool_memoization=(bool(mem_cfg.get("tool_memoization_enabled", True)),
                                                 int(mem_cfg.get("tool_memoization_ttl_seconds", 300)),
                                                 int(mem_cfg.get("tool_memoization_max_result_chars", 50000))),
                                tool_result_max_chars=int(mem_cfg.get("tool_result_max_chars", _DEFAULT_TOOL_RESULT_MAX_CHARS)),
                                collected_tool_events=collected_tool_events,
                                phase_timing=phase_timing,
                                conversation_history=conversation_history,
                                username=username,
                                scope=req.scope or "",
                                session_token=session_token,
                                hermes_dir=bridge_dir,
                            ):
                                try:
                                    queue.put_nowait(event)
                                except asyncio.QueueFull:
                                    pass  # 客户端断开后队列满，丢弃事件但继续跑完（完整回答由 full_content 独立收集）
                                try:
                                    data = json.loads(event.strip())
                                    if data.get("type") == "content" and data.get("status") == "response_complete":
                                        full_content.append(data.get("content", ""))
                                except json.JSONDecodeError:
                                    pass
                            completed = True
                            chat_end_mono = time.monotonic()
                    except asyncio.CancelledError:
                        raise
                    except Exception as e:
                        logger.error(f"[Pool] 后台驱动任务异常: {e}", exc_info=True)
                    finally:
                        try:
                            # 任务结束清理登记（成功/取消/异常都执行）
                            cancelled = _is_task_cancelled(task_id)
                            _cleanup_running_task(task_id)

                            # 被取消的任务：不落会话历史、不同步技能、不报决策埋点（与子进程取消语义一致）
                            if completed and not cancelled:
                                # 保存到会话历史
                                if full_content:
                                    final_reply = "\n".join(full_content)
                                    if session_id in _sessions:
                                        _sessions[session_id].append({
                                            "role": "assistant",
                                            "content": final_reply
                                        })
                                        _session_last_active[session_id] = time.time()
                                        _persist_session(session_id, req.scope or "")

                                    # 对外 API 调用方（session_id = 平台 chat-session id）回写历史消息
                                    if not req.proactive:
                                        await _sync_turn_to_chat_session(username, session_id, req.message,
                                                                         final_reply, task_id)

                                    # 结果缓存写入（非空回答才缓存；命中路径已提前返回，此处仅写未命中；主动值守推送不缓存）
                                    if not req.proactive:
                                        _result_cache_store(username, req.scope or "", req.model, all_skills, req.message, final_reply, mem_cfg)

                                    # 回合结束：异步折叠摘要 → 萃取事实 → 聚合画像（fire-and-forget，失败降级）
                                    # 主动值守推送回合跳过：不把监控快照当成用户偏好写进画像/长期记忆
                                    if not req.proactive:
                                        asyncio.create_task(_post_turn_memory(session_id, username, req.message, final_reply, effective_ontology_ids, mem_cfg, model_config, scope=req.scope or ""))

                                await _sync_skills_to_minio(skills_before, username)

                                # ACTION 决策埋点：记录 SOP 生成的 Skill 在本体智能体中的执行情况（任务流程根决策 + 步骤决策）
                                # 主动值守推送跳过：dots 推送是系统生成的监控建议，不进决策审计；交互式问答照常记录
                                if not req.proactive:
                                    _report_hermes_decision(
                                        effective_ontology_ids, all_skills, req.message,
                                        "\n".join(full_content),
                                        duration_ms=int(((phase_timing.get("result_end_mono") or chat_end_mono or time.monotonic()) - phase_timing.get("start_mono", _t0)) * 1000),
                                        actor_id=username,
                                        task_id=task_id,
                                        model=model_config.get("model"),
                                        provider=model_config.get("provider") or model_config.get("provider_type"),
                                        tool_events=collected_tool_events,
                                    )
                                    _report_step_decisions(
                                        effective_ontology_ids, task_id, collected_tool_events, actor_id=username,
                                        question=req.message, final_answer="\n".join(full_content),
                                        phase_timing=phase_timing,
                                        datasource_names=req.datasource_names, mcp_server_names=req.mcp_server_names,
                                        datasource_ids=req.datasource_ids, session_token=session_token,
                                        model=model_config.get("model"),
                                        provider=model_config.get("provider") or model_config.get("provider_type"),
                                    )
                        except Exception as e:
                            logger.error(f"[Pool] 后台驱动任务收尾异常: {e}", exc_info=True)
                        finally:
                            try:
                                queue.put_nowait(None)
                            except asyncio.QueueFull:
                                pass

                driver_task = asyncio.create_task(_drive_chat())

                try:
                    while True:
                        event = await queue.get()
                        if event is None:
                            break
                        yield event
                finally:
                    # ★ 关键：SSE 被取消（客户端断开）时不要 cancel driver_task，让它继续跑完并落库。
                    # driver_task 内部已捕获全部异常，不会产生「Task exception was never retrieved」告警。
                    pass

            # 记录运行中的任务（pool 模式）：支持 /cancel/{task_id} 终止
            _running_tasks[task_id] = {
                "process": None,
                "cancelled": False,
                "session_id": session_id,
                "mode": "pool",
                "bridge": None,
            }
            _set_task_cancel_redis(task_id, False)

            return StreamingResponse(
                pool_event_generator(),
                media_type="application/x-ndjson",
                headers={
                    "Cache-Control": "no-cache",
                    "Connection": "keep-alive",
                    # 显式关闭反向代理缓冲：nginx 已配 proxy_buffering off，k8s ingress /
                    # 其它代理默认会缓冲 NDJSON，导致 token 攒到最后一起到达。
                    "X-Accel-Buffering": "no",
                    "X-Task-Id": task_id,
                }
            )
        except Exception as e:
            logger.warning("[Pool] Pool path failed, falling back to subprocess: {}".format(e))
            # 继续走 subprocess 路径（兜底）

    # ── v1 兜底路径：子进程模式 ──────────────────────────────────

    # 构建 Hermes 命令（不使用 -Q/quiet 模式，以便输出工具调用中间过程）

    # Subprocess 路径：CLI 技能通过 -s 参数传递，磁盘技能通过消息注入
    # 子进程兜底路径同样按 scope 桶读取执行参数（「禁用工具集」须在进程启动前写入 config.yaml，
    # 执行超时由 _drive_subprocess 的看门狗复用此处的 _subproc_mem_cfg，避免重复拉取）
    _subproc_mem_cfg = await _resolve_agent_memory_config(req.scope or "")

    disk_context = await asyncio.to_thread(
        _get_disk_skill_context, all_skills,
        include_cli_skills=False, username=username)

    # 组装系统提示块：KB 稳定规则（如有）+ 磁盘技能上下文（如有）+ 文件落盘/数据获取/回答末尾引导规则
    system_blocks = []
    if kb_system_rules:
        system_blocks.append(kb_system_rules)
    if disk_context:
        system_blocks.append(
            f"[系统提示] 以下是通过平台上传的本地技能，请根据用户需求调用:\n{disk_context}"
        )
    system_blocks.append(
        f"[系统提示] {_turn_instruction_suffix(req.scope or '', bool(_subproc_mem_cfg.get('direct_db_access_enabled', True)))}"
    )

    # 注入本会话此前已生成的文件清单 + 小文件内容（MinIO，跨重建可用），与 pool 路径一致：
    # 让「把如上报告转 word」这类追问能直接回读之前生成的报告，不再「找不到文件」。
    files_ctx = await _build_session_files_context(session_id, username, req.scope or "")
    if files_ctx:
        system_blocks.append(files_ctx)

    effective_final_message = final_message
    if system_blocks:
        effective_final_message = "\n\n".join(system_blocks) + f"\n\n[用户消息] {final_message}"

    cmd = ["hermes", "chat", "-q", effective_final_message, "--yolo"]
    # 仅传递 CLI 认识的技能给 -s 参数
    if cli_skills:
        cmd.extend(["-s", ",".join(cli_skills)])
    # 添加模型参数
    if model_config and model_config.get("model"):
        cmd.extend(["-m", model_config["model"]])

    # 在进程启动前拍摄文件快照（用于识别本次会话新增的文件，避免旧文件被重复带上）
    before_snapshot = _snapshot_work_dir()

    # 启动进程（传递 ontology_ids 和 model_config 用于设置环境变量）
    try:
        process = _run_hermes_streaming(task_id, cmd, ontology_ids=effective_ontology_ids if kb_active else None, model_config=model_config, external_servers=external_servers, disabled_toolsets=_subproc_mem_cfg.get("disabled_toolsets"), max_iterations=_subproc_mem_cfg.get("max_iterations"), disabled_skills=_subproc_mem_cfg.get("disabled_skills"), kb_enabled=kb_active, username=username, session_token=session_token)
    except RuntimeError as e:
        raise HTTPException(status_code=500, detail=f"Hermes 进程启动失败: {str(e)}")

    _t3 = time.monotonic()
    logger.info(f"[计时] 写入配置+启动Hermes进程: {(_t3 - _t2)*1000:.0f}ms")
    logger.info(f"[计时] 请求预处理总耗时: {(_t3 - _t0)*1000:.0f}ms（不含Hermes内部初始化）")

    # 记录运行中的任务
    _running_tasks[task_id] = {
        "process": process,
        "cancelled": False,
        "session_id": session_id,
    }
    _set_task_cancel_redis(task_id, False)

    # 选择摘要（本体库/数据库/外部 MCP），供 trace「会话准备」展开定位切错库
    selection_summary = await _build_selection_summary(
        effective_ontology_ids if kb_enabled else None,
        req.datasource_names,
        req.mcp_server_names,
        datasource_ids=req.datasource_ids,
        username=username,
        session_token=session_token,
    )

    # 返回 SSE 流
    async def event_generator():
        # ★ 断线续跑：与 pool 路径一致，把「读子进程输出」放到独立后台任务，
        # 客户端断开时只取消 SSE 读取端，driver 继续读完子进程并落会话历史。
        queue: asyncio.Queue = asyncio.Queue(maxsize=1000)

        # 决策审计耗时起点：与第一个 trace 事件（会话准备）对齐，不含请求前置预处理
        sub_start = time.monotonic()

        # 发送初始化 trace 事件，给用户即时反馈
        init_trace = {
            "event_id": f"trace_{uuid.uuid4().hex[:8]}",
            "event_type": "trace_orchestrate_step_start",
            "timestamp": now_cn().isoformat(),
            "parent_id": None,
            "depth": 0,
            "name": "会话准备",
            "status": "running",
            "message": f"正在启动 Hermes，使用技能: {', '.join(all_skills) if all_skills else '默认'}",
            "category": "orchestrate",
            "collapsible": True,
            "collapsed": True,
        }
        queue.put_nowait(json.dumps({"type": "trace", "event": init_trace}, ensure_ascii=False) + "\n")

        async def _drive_subprocess():
            full_content = []
            hermes_session_id = None
            collected_tool_events: List = []
            try:
                # 子进程兜底路径按 scope 桶读取执行超时（流式看门狗），失败回退硬编码兜底
                _timeout = int(_subproc_mem_cfg.get("hermes_timeout_seconds", _HERMES_TIMEOUT_DEFAULT))
                async for event in _stream_hermes_output(task_id, process, session_id, before_snapshot=before_snapshot, user_message=final_message, timeout=_timeout, username=username, collected_tool_events=collected_tool_events, scope=req.scope or "", selection_summary=selection_summary):
                    try:
                        queue.put_nowait(event)
                    except asyncio.QueueFull:
                        pass  # 客户端断开后队列满，丢弃事件但继续读完
                    try:
                        data = json.loads(event.strip())
                        if data.get("type") == "content":
                            full_content.append(data.get("content", ""))
                        elif data.get("type") == "session_id":
                            hermes_session_id = data.get("session_id")
                        elif data.get("type") == "done":
                            # 保存到会话历史
                            # 回答框无内容时（verbose 输出 / 异常退出 stderr 兜底），
                            # 内容只在 done.content 中，full_content 为空，需回退，否则会存成空串
                            final_reply = "\n".join(full_content) or data.get("content", "")

                            # ACTION 决策埋点：记录 SOP 生成的 Skill 在本体智能体中的执行情况
                            # 耗时终点对齐「结果生成」trace 事件（result_end_mono），不含收尾文件处理
                            # 主动值守推送跳过：dots 推送是系统生成的监控建议，不进决策审计；交互式问答照常记录
                            if not req.proactive:
                                _subproc_end_mono = data.get("result_end_mono") or time.monotonic()
                                _report_hermes_decision(
                                    effective_ontology_ids, all_skills, req.message,
                                    final_reply,
                                    duration_ms=int((_subproc_end_mono - sub_start) * 1000),
                                    actor_id=username,
                                    task_id=task_id,
                                    model=model_config.get("model"),
                                    provider=model_config.get("provider") or model_config.get("provider_type"),
                                    tool_events=collected_tool_events,
                                )
                                # 步骤决策埋点：子进程兜底路径同样上报工具步骤（从 CLI 输出解析），
                                # 保证「查看流程」在回退场景下也能还原执行步骤，而非空跑显示「无工具调用」。
                                _report_step_decisions(
                                    effective_ontology_ids, task_id, collected_tool_events, actor_id=username,
                                    question=req.message, final_answer=final_reply,
                                    phase_timing=data.get("phase_timing"),
                                    datasource_names=req.datasource_names, mcp_server_names=req.mcp_server_names,
                                    datasource_ids=req.datasource_ids, session_token=session_token,
                                    model=model_config.get("model"),
                                    provider=model_config.get("provider") or model_config.get("provider_type"),
                                )

                            if session_id in _sessions:
                                _sessions[session_id].append({
                                    "role": "assistant",
                                    "content": final_reply
                                })
                                _session_last_active[session_id] = time.time()
                                _persist_session(session_id, req.scope or "")

                            # 对外 API 调用方（session_id = 平台 chat-session id）回写历史消息
                            if not req.proactive:
                                await _sync_turn_to_chat_session(username, session_id, req.message,
                                                                 final_reply, task_id)

                            # 结果缓存写入（子进程回退路径与 pool 路径一致；主动值守推送不缓存）
                            if not req.proactive:
                                _result_cache_store(username, req.scope or "", req.model, all_skills, req.message, final_reply, mem_cfg)

                            await _sync_skills_to_minio(skills_before, username)
                    except json.JSONDecodeError:
                        pass
            except asyncio.CancelledError:
                raise
            except Exception as e:
                logger.error(f"[Subprocess] 后台驱动任务异常: {e}", exc_info=True)
            finally:
                try:
                    queue.put_nowait(None)
                except asyncio.QueueFull:
                    pass

        driver_task = asyncio.create_task(_drive_subprocess())

        try:
            while True:
                event = await queue.get()
                if event is None:
                    break
                yield event
        finally:
            # ★ 关键：SSE 被取消（客户端断开）时不要 cancel driver_task，让它继续读完子进程并落库。
            pass

    return StreamingResponse(
        event_generator(),
        media_type="application/x-ndjson",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            # 显式关闭反向代理缓冲（nginx 已配，k8s ingress/其它代理默认会缓冲）
            "X-Accel-Buffering": "no",
            "X-Task-Id": task_id,
        }
    )



@router.post("/cancel/{task_id}")
async def cancel_task(task_id: str):
    """
    取消正在运行的 Hermes 任务（子进程模式 / pool 模式）

    多副本：/cancel 可能路由到非 owner pod（本地 _running_tasks 找不到该任务），
    此时仍写 Redis 取消标志，由 owner pod 的取消检查轮询捕捉并终止，不再误报 404。
    """
    task_info = _running_tasks.get(task_id)

    # 先写 Redis 取消标志（本地无任务时尤其关键：跨副本取消靠它传达给 owner pod）
    _set_task_cancel_redis(task_id, True)

    if task_info is None:
        # 本地无此任务：可能是其它 pod 正在运行，或已结束。Redis 标志已写入，
        # owner pod 会自行终止；若任务已结束，标志随 TTL 自动过期。
        logger.info(f"任务 {task_id} 不在本实例，已写 Redis 取消标志（跨副本取消）")
        return {"ok": True, "message": "任务已标记取消（可能运行在其它实例上）", "task_id": task_id}

    task_info["cancelled"] = True

    if task_info.get("mode") == "pool":
        # pool 模式：仅在「本任务正驱动该 bridge（持有 io_lock）」时才 kill 进程；
        # 否则（还在排队/初始化）只置 cancelled，由 chat() 拿到锁后的 cancel_check 中止。
        # 直接 kill 而非 terminate()：terminate() 会先抢 _io_lock，与正在跑的 chat 死锁。
        bridge = task_info.get("bridge")
        if (bridge is not None and bridge.is_alive()
                and getattr(bridge, "active_task_id", None) == task_id):
            bridge.process.kill()
    else:
        # 子进程模式：尝试终止进程（含子进程）
        process = task_info.get("process")
        if process and process.poll() is None:
            _terminate_process_group(process)

    logger.info(f"任务 {task_id} 已标记为取消")
    return {"ok": True, "message": "任务已取消", "task_id": task_id}


@router.get("/tasks")
async def list_running_tasks():
    """列出所有正在运行的任务"""
    return {
        "tasks": [
            {
                "task_id": tid,
                "session_id": info.get("session_id"),
                "cancelled": info.get("cancelled", False)
            }
            for tid, info in _running_tasks.items()
        ]
    }


# ============= 日程（定时任务）对外端点 =============
# 与「本体智能体 → API详情」其它对外接口一致：经 require_auth 校验 JWT / 对外 API Token，
# 据此拿到用户名（sub），代理到 Java 后端 /api/v1/agent-schedules 做持久化与执行。
# 执行由 Java 侧服务端调度器完成（浏览器关闭仍可运行），结果主动推送至任务的 webhookUrl。

@router.get("/schedules")
async def list_schedules(auth: dict = Depends(require_auth)):
    """列出当前用户的日程任务"""
    username = (auth or {}).get("sub") or "anonymous"
    client = ServerApiClient(get_settings())
    return await client.list_schedules(username)


@router.post("/schedules")
async def create_schedule(payload: dict = Body(...), auth: dict = Depends(require_auth)):
    """创建日程任务（body 字段见 API详情文档）"""
    username = (auth or {}).get("sub") or "anonymous"
    client = ServerApiClient(get_settings())
    return await client.create_schedule(username, payload)


@router.put("/schedules/{schedule_id}")
async def update_schedule(schedule_id: str, payload: dict = Body(...),
                          auth: dict = Depends(require_auth)):
    """更新日程任务"""
    client = ServerApiClient(get_settings())
    return await client.update_schedule(schedule_id, payload)


@router.delete("/schedules/{schedule_id}")
async def delete_schedule(schedule_id: str, auth: dict = Depends(require_auth)):
    """删除日程任务"""
    client = ServerApiClient(get_settings())
    await client.delete_schedule(schedule_id)
    return {"ok": True, "taskId": schedule_id}


@router.post("/schedules/{schedule_id}/run")
async def run_schedule(schedule_id: str, auth: dict = Depends(require_auth)):
    """立即触发一次日程任务执行（结果异步推送至任务配置的 webhookUrl）"""
    client = ServerApiClient(get_settings())
    await client.run_schedule(schedule_id)
    return {"ok": True, "taskId": schedule_id}


@router.post("/schedules/batch-delete")
async def batch_delete_schedules(payload: dict = Body(...), auth: dict = Depends(require_auth)):
    """批量删除当前用户的日程任务（body: {"ids": ["..."]}，级联清理输出会话）"""
    username = (auth or {}).get("sub") or "anonymous"
    client = ServerApiClient(get_settings())
    await client.delete_schedules(username, payload.get("ids") or [])
    return {"ok": True, "deleted": len(payload.get("ids") or [])}


@router.get("/schedules/{schedule_id}/messages")
async def get_schedule_messages(schedule_id: str, auth: dict = Depends(require_auth)):
    """获取日程任务专有输出窗口的执行对话（执行指令 + 执行结果，按时间升序）"""
    username = (auth or {}).get("sub") or "anonymous"
    client = ServerApiClient(get_settings())
    return await client.get_schedule_messages(username, schedule_id)


# ============= 文件管理端点 =============

# Hermes 工作目录（与 _run_hermes_streaming / _run_hermes_sync 的 cwd 一致）
_HERMES_WORK_DIR = os.path.expanduser("~")

# 记录每个会话生成的文件：session_id -> [file_info, ...]
_session_files: dict[str, list[dict]] = {}


# 回答内容过长时生成 Word 文档的阈值（字符数）。
# 超过该长度的回答把完整内容落成 Word 供用户下载。
WORD_GENERATION_THRESHOLD = 5000


def _append_markdown_to_docx(doc, markdown_text: str) -> None:
    """将 Markdown 文本逐行转换为 Word 段落（标题 / 列表 / 代码块 / 正文的轻量转换）。

    不做完整 Markdown 渲染，只覆盖回答中最常见的元素，保证可读性即可。
    """
    from docx.shared import Pt

    lines = (markdown_text or "").split("\n")
    in_code_block = False
    code_buffer: list[str] = []

    def _flush_code():
        nonlocal code_buffer
        if code_buffer:
            p = doc.add_paragraph()
            run = p.add_run("\n".join(code_buffer))
            run.font.name = "Consolas"
            run.font.size = Pt(9)
            code_buffer = []

    for line in lines:
        stripped = line.rstrip()
        if stripped.strip().startswith("```"):
            _flush_code()
            in_code_block = not in_code_block
            continue
        if in_code_block:
            code_buffer.append(stripped)
            continue

        s = stripped.strip()
        if not s:
            doc.add_paragraph()
        elif s.startswith("#### "):
            doc.add_heading(s[5:], level=4)
        elif s.startswith("### "):
            doc.add_heading(s[4:], level=3)
        elif s.startswith("## "):
            doc.add_heading(s[3:], level=2)
        elif s.startswith("# "):
            doc.add_heading(s[2:], level=1)
        elif re.match(r"^\s*[-*+]\s+", s):
            doc.add_paragraph(s, style="List Bullet")
        elif re.match(r"^\s*\d+[.)]\s+", s):
            doc.add_paragraph(s, style="List Number")
        else:
            doc.add_paragraph(s)
    _flush_code()


# Excel/CSV 扩展名（Word 内嵌用）
_EXCEL_EXTENSIONS = ('.xlsx', '.xls', '.csv')

# 回答中指向 Excel/CSV 的下载引用（markdown 链接 / 内联路径），生成 Word 时移除并改为内嵌表格
_EXCEL_MD_LINK_RE = re.compile(r'\[[^\]]*\]\([^)]*\.(?:xlsx|xls|csv)\)', re.IGNORECASE)
_EXCEL_INLINE_PATH_RE = re.compile(
    r'[`"“”]?(?:/home/ontomind|/tmp)/[^\s`"“”)]+\.(?:xlsx|xls|csv)[`"“”]?',
    re.IGNORECASE,
)


def _find_excel_files(content: str, before_snapshot: dict[str, float] = None) -> list[str]:
    """找出本次会话生成的 Excel/CSV 文件路径（供 Word 内嵌）。

    只从回答正文里检测显式引用的文件路径（_detect_files_in_output）。
    不再扫描共享 $HOME 快照 diff：多用户共用容器时，快照 diff 会把并发其他用户生成的
    表格文件误内嵌进当前用户的 Word 文档（跨用户泄漏）。before_snapshot 保留仅为兼容调用方签名。
    """
    paths: list[str] = []
    seen: set[str] = set()

    for p in _detect_files_in_output(content or ""):
        if p.lower().endswith(_EXCEL_EXTENSIONS) and p not in seen:
            seen.add(p)
            paths.append(p)

    return paths


def _strip_excel_download_refs(text: str) -> str:
    """移除正文中「下载 Excel/CSV 文件」的引用（markdown 链接与内联路径）。

    这些文件的内容会以表格形式内嵌到 Word 附录，正文不再出现「请下载 xxx.xlsx」之类说法。
    只做保守清理，避免误删正常内容。
    """
    if not text:
        return text
    text = _EXCEL_MD_LINK_RE.sub('', text)
    text = _EXCEL_INLINE_PATH_RE.sub('', text)
    # 清理残留的空括号、多余空白与孤立的下载措辞
    text = re.sub(r'[（(]\s*[)）]', '', text)
    text = re.sub(r'请\s*点击\s*下载\s*(?:查看|文件)?', '', text)
    text = re.sub(r'请\s*下载\s*(?:查看|文件)?', '', text)
    text = re.sub(r'下载\s*查看', '', text)
    text = re.sub(r'[ \t]{2,}', ' ', text)
    # 去掉因此产生的空行 / 仅剩标点的行
    lines = [ln.rstrip() for ln in text.split('\n')]
    lines = [ln for ln in lines if ln.strip() and ln.strip() not in ('。', '，', ',', '.', '；', ';', '、')]
    return '\n'.join(lines)


def _read_excel_sheets(filepath: str) -> list[tuple[str, list[list[str]]]]:
    """读取 Excel/CSV，返回 [(sheet_name, rows)]，rows 为二维字符串列表。"""
    ext = os.path.splitext(filepath)[1].lower()
    if ext == '.csv':
        import csv as _csv
        rows: list[list[str]] = []
        with open(filepath, newline='', encoding='utf-8-sig', errors='replace') as fh:
            for row in _csv.reader(fh):
                rows.append([str(c) for c in row])
        return [("Sheet1", rows)]

    if ext == '.xlsx':
        from openpyxl import load_workbook
        wb = load_workbook(filepath, read_only=True, data_only=True)
        try:
            sheets: list[tuple[str, list[list[str]]]] = []
            for ws in wb.worksheets:
                rows = [[("" if c is None else str(c)) for c in row] for row in ws.iter_rows(values_only=True)]
                sheets.append((ws.title, rows))
            return sheets
        finally:
            wb.close()

    # .xls 旧格式 openpyxl 不支持，静默跳过
    return []


def _append_excel_to_docx(doc, filepath: str, filename: str) -> bool:
    """把 Excel/CSV 内容作为 Word 表格写入，返回是否成功。"""
    MAX_ROWS = 1000
    MAX_COLS = 50
    MAX_CELL_CHARS = 500

    try:
        sheets = _read_excel_sheets(filepath)
    except Exception as e:
        logger.warning(f"读取 Excel 失败 {filepath}: {e}")
        return False
    if not sheets:
        return False

    doc.add_heading(f"附件：{filename}", level=1)
    for sheet_name, rows in sheets:
        if len(sheets) > 1:
            doc.add_heading(f"工作表：{sheet_name}", level=2)
        if not rows:
            doc.add_paragraph("（空表）")
            continue

        ncols = min(max(len(r) for r in rows), MAX_COLS)
        if len(rows) > MAX_ROWS:
            doc.add_paragraph(f"（表格行数过多，仅显示前 {MAX_ROWS} 行）")

        table = doc.add_table(rows=0, cols=ncols)
        table.style = "Table Grid"
        for ri, row in enumerate(rows):
            if ri >= MAX_ROWS:
                break
            cells = table.add_row().cells
            for ci in range(ncols):
                val = row[ci] if ci < len(row) else ""
                if len(val) > MAX_CELL_CHARS:
                    val = val[:MAX_CELL_CHARS] + "…"
                cells[ci].text = val
    return True


def _generate_response_word(session_id: str, content: str, before_snapshot: dict[str, float] = None) -> dict | None:
    """回答内容过长时，把完整内容生成 Word 文档写入工作目录。

    除了正文，还会把本次会话生成的 Excel/CSV 内容以表格内嵌到 Word 附录，正文中的
    「下载 Excel 文件」引用会被移除。写入后返回文件信息，由调用方经 extra_files 显式
    传入 generated_files 管线（_upload_generated_files_to_minio → 登记 → done 事件）
    自动上报到前端「生成的文件」下载列表。任何失败均静默降级，不影响主流程。
    """
    if not content or not content.strip():
        return None
    try:
        from docx import Document
        from docx.shared import Pt
        from docx.oxml.ns import qn
    except ImportError:
        logger.warning("python-docx 未安装，跳过 Word 生成")
        return None

    try:
        # 找出要内嵌的 Excel/CSV 文件（在写入 Word 之前，避免把 Word 自身扫进去）
        excel_files = _find_excel_files(content, before_snapshot)

        doc = Document()
        normal = doc.styles["Normal"]
        normal.font.name = "微软雅黑"
        normal.font.size = Pt(11)
        # 显式设置中文字体（font.name 只覆盖 ascii/hAnsi，中文需 w:eastAsia）
        try:
            rfonts = normal.element.get_or_add_rPr().get_or_add_rFonts()
            rfonts.set(qn("w:eastAsia"), "微软雅黑")
        except Exception:
            pass

        doc.add_heading("智能体对话完整内容", level=0)
        _append_markdown_to_docx(doc, _strip_excel_download_refs(content))

        for fp in excel_files:
            try:
                _append_excel_to_docx(doc, fp, os.path.basename(fp))
            except Exception as e:
                logger.warning(f"内嵌 Excel 失败 {fp}: {e}")

        ts = now_cn().strftime("%Y%m%d_%H%M%S")
        filename = f"对话完整内容_{ts}.docx"
        filepath = os.path.join(_HERMES_WORK_DIR, filename)
        doc.save(filepath)
        stat = os.stat(filepath)
        return {
            "name": filename,
            "path": filepath,
            "size": stat.st_size,
            "modified": fromtimestamp_cn(stat.st_mtime).isoformat(),
            "content_type": _guess_content_type(filename),
        }
    except Exception as e:
        logger.warning(f"生成 Word 文档失败: {e}")
        return None


class GeneratedFileInfo(BaseModel):
    name: str
    path: str
    size: int
    modified: str
    content_type: str


def _iter_skill_roots(base_dirs: Optional[list[str]] = None) -> list[str]:
    """列出所有技能根目录（直接包含 SKILL.md 的目录）的绝对路径。

    自演进技能由 Hermes skill_manage(action=create) 写入 ~/.hermes/skills/{name}/SKILL.md，
    与网页技能上传管理（upload_hermes_skill）落在同一目录，故此处同时扫描标准路径与旧路径。
    自演进隔离只作用于共享目录（用户工作副本落在 user-skills/，不在此扫描范围内）。
    """
    roots: list[str] = []
    skills_dirs = base_dirs if base_dirs is not None else [
        os.path.expanduser("~/.hermes/skills"),
        os.path.expanduser("~/.local/share/hermes/skills"),
    ]
    for base in skills_dirs:
        if not os.path.isdir(base):
            continue
        for root, _dirs, files in os.walk(base):
            if "SKILL.md" in files:
                roots.append(root)
    return roots


# 技能目录内容/状态缓存：{root: {relpath: bytes}} 与 {root: {relpath: (mtime_ns, size)}}。
# 每个请求「会话前 / 会话后」各调一次 _snapshot_skills_dir，逐文件 f.read() 会把 101+ 技能
# 的数千文件读两遍。这里改成按 (mtime_ns, size) 探测变化：未变的文件复用缓存字节，
# 变化/新增才重新读。返回的外层 dict 每次新建、内层 bytes 共享（bytes 不可变），
# 故「会话前」快照即使会话中文件被改，仍持有改动前的旧字节，restore 语义不变。
_skills_content_cache: dict[str, dict[str, bytes]] = {}
_skills_stat_cache: dict[str, dict[str, tuple[int, int]]] = {}


def _snapshot_skills_dir() -> dict[str, dict[str, bytes]]:
    """拍摄共享技能目录的内容快照，返回 {技能根目录绝对路径: {相对路径: 文件字节}}。

    在 Hermes 会话启动前拍摄、会话结束后对比，识别自演进生成/修改的技能：
    - 新增根目录（快照中不存在）→ 本次会话自演进新建的技能；
    - 已有根目录但内容变化 → 本次会话自演进修改了共享技能。

    内容快照（而非 mtime）能精确还原共享技能，支撑「自演进工作副本按用户隔离」的
    复制-改-还原模型。仅扫描共享目录，用户工作副本（user-skills/）不参与隔离。
    实现上按 (mtime_ns, size) 探测变化，未变文件复用进程内缓存字节，避免每请求全量读盘。
    """
    snapshot: dict[str, dict[str, bytes]] = {}
    for root in _iter_skill_roots():
        stat_map: dict[str, tuple[int, int]] = {}
        try:
            for dirpath, _dirs, files in os.walk(root):
                for fname in files:
                    fpath = os.path.join(dirpath, fname)
                    rel = os.path.relpath(fpath, root).replace(os.sep, "/")
                    try:
                        st = os.stat(fpath)
                        stat_map[rel] = (st.st_mtime_ns, st.st_size)
                    except OSError:
                        continue
        except OSError:
            continue

        content = _skills_content_cache.setdefault(root, {})
        cached_stat = _skills_stat_cache.get(root, {})
        for rel, sig in stat_map.items():
            if cached_stat.get(rel) != sig or rel not in content:
                fpath = os.path.join(root, rel.replace("/", os.sep))
                try:
                    with open(fpath, "rb") as f:
                        content[rel] = f.read()
                except OSError:
                    content.pop(rel, None)
        # 清理已消失文件的缓存
        for rel in list(content.keys()):
            if rel not in stat_map:
                content.pop(rel, None)
        _skills_stat_cache[root] = stat_map
        snapshot[root] = dict(content)
    return snapshot


def _copy_skill_dir(src: str, dst: str) -> None:
    """复制技能目录到目标（目标已存在则先清空），失败静默降级。"""
    try:
        if os.path.isdir(dst):
            shutil.rmtree(dst, ignore_errors=True)
        shutil.copytree(src, dst)
    except OSError as e:
        logger.warning(f"复制技能目录失败 {src} -> {dst}: {e}")


def _move_skill_dir(src: str, dst: str) -> None:
    """移动技能目录到目标（目标已存在则先清空），失败静默降级。"""
    try:
        if os.path.isdir(dst):
            shutil.rmtree(dst, ignore_errors=True)
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        shutil.move(src, dst)
    except OSError as e:
        logger.warning(f"移动技能目录失败 {src} -> {dst}: {e}")


def _restore_skill_dir_from_snapshot(root: str, before_files: dict[str, bytes]) -> None:
    """将共享技能目录还原到 before_files 快照（删除本次新增文件、还原被改文件）。"""
    try:
        # 删除快照中不存在的文件（本次会话新增）
        for dirpath, _dirs, files in os.walk(root):
            for fname in files:
                fpath = os.path.join(dirpath, fname)
                rel = os.path.relpath(fpath, root).replace(os.sep, "/")
                if rel not in before_files:
                    try:
                        os.remove(fpath)
                    except OSError:
                        continue
        # 还原快照中的文件内容
        for rel, data in before_files.items():
            fpath = os.path.join(root, rel.replace("/", os.sep))
            os.makedirs(os.path.dirname(fpath), exist_ok=True)
            with open(fpath, "wb") as f:
                f.write(data)
    except OSError as e:
        logger.warning(f"还原共享技能目录失败 {root}: {e}")


async def _sync_skills_to_minio(before: dict[str, dict[str, bytes]] | None = None, username: Optional[str] = None) -> None:
    """会话结束后处理自演进技能，按用户隔离后同步到 MinIO，并登记「非结构化数据管理」。

    双层模型：
    - 共享 SOP 编译技能（~/.hermes/skills/）保持共享、保持既有版本链不动；
    - 用户自演进的「工作副本」隔离到 ~/.hermes/user-skills/{username_key}/{name}/。

    具体规则（before 为会话前的内容快照）：
    - 新增根目录（快照中不存在）→ 本次会话自演进新建技能：整目录移入用户空间，
      MinIO 对象落在 agent-skills/{username_key}/{name}/；
    - 已有根目录但内容变化 → 用户修改了共享技能：演进内容复制到用户空间，共享目录还原
      到快照（保持共享 canonical 不被污染），MinIO 按用户前缀持久化演进副本；
    - 未变化 → 跳过。
    - 无 username（内部旁路/无用户上下文）→ 回退到旧共享行为（同步到 agent-skills/{name}/）。

    与网页技能上传管理（upload_hermes_skill）共用 minio_client.upload_skill_dir；
    上传后通过 _register_skill_files 登记 tm_file_upload 记录并自动补建目录，否则
    「非结构化数据管理」目录树（由 tm_folder / tm_file_upload 驱动，非实时列举 MinIO）
    看不到自演进技能。任何异常静默降级（磁盘副本仍在），不打断主对话流程。
    """
    try:
        minio_client.ensure_skill_prefix()
    except Exception:
        pass

    after = await asyncio.to_thread(_snapshot_skills_dir)

    # 无 before 快照（防御性回退）：只回填 MinIO 缺失的共享技能，不做隔离
    if before is None:
        persisted: set[str] = set()
        try:
            persisted = set(minio_client.list_persisted_skills())
        except Exception:
            persisted = set()
        for root in after:
            skill_name = os.path.basename(root)
            if not skill_name or skill_name in persisted:
                continue
            try:
                minio_client.upload_skill_dir(skill_name, root)
            except Exception as e:
                logger.warning(f"技能 '{skill_name}' 同步到 MinIO 失败（非致命，磁盘副本仍在）: {e}")
                continue
            await _register_skill_files(skill_name, root)
        return

    # 有 before 快照：对比内容变化，按用户隔离
    for root, after_files in after.items():
        skill_name = os.path.basename(root)
        if not skill_name:
            continue
        before_files = before.get(root)
        if before_files is not None and before_files == after_files:
            continue  # 快照中已存在且内容未变化，跳过

        if username:
            # 用户隔离：自演进工作副本落入用户空间
            user_dir = os.path.join(_user_skills_dir(username), skill_name)
            if before_files is None:
                # 全新技能：整目录移出共享目录
                _move_skill_dir(root, user_dir)
            else:
                # 修改了共享技能：复制演进副本到用户空间 + 还原共享 canonical
                _copy_skill_dir(root, user_dir)
                _restore_skill_dir_from_snapshot(root, before_files)
            persist_key = _skill_persist_key(username, skill_name)
            try:
                minio_client.upload_skill_dir(persist_key, user_dir)
            except Exception as e:
                logger.warning(f"用户技能 '{skill_name}' 同步到 MinIO 失败（非致命，磁盘副本仍在）: {e}")
                continue
            await _register_skill_files(persist_key, user_dir)
            _write_owner_marker(user_dir, username, persist_key)
            _upsert_merge_candidate(skill_name, username, _username_key(username))
        else:
            # 无用户上下文：保持旧共享行为
            try:
                minio_client.upload_skill_dir(skill_name, root)
            except Exception as e:
                logger.warning(f"技能 '{skill_name}' 同步到 MinIO 失败（非致命，磁盘副本仍在）: {e}")
                continue
            await _register_skill_files(skill_name, root)


def _snapshot_work_dir() -> dict[str, float]:
    """拍摄工作目录的文件快照，返回 {文件路径: mtime} 字典

    用于在 Hermes 会话启动前拍摄，会话结束后对比出新增/修改的文件。
    """
    snapshot = {}
    excluded_dirs = {'.hermes', '.local', '.cache', '.config', '.ssh', '.bashrc', '.profile'}

    def _scan_dir(dir_path: str, depth: int = 0):
        try:
            for entry in os.scandir(dir_path):
                if entry.name.startswith('.'):
                    continue
                if depth == 0 and entry.name in excluded_dirs:
                    continue
                if entry.is_file():
                    try:
                        if entry.name.endswith(('.log', '.yaml', '.yml', '.conf', '.cfg', '.ini')):
                            continue
                        if 'debug' in entry.name.lower():
                            continue
                        stat = entry.stat()
                        snapshot[entry.path] = stat.st_mtime
                    except (OSError, PermissionError):
                        continue
                elif entry.is_dir() and depth < 1:
                    _scan_dir(entry.path, depth + 1)
        except (OSError, PermissionError):
            pass

    _scan_dir(_HERMES_WORK_DIR)
    return snapshot


def _scan_generated_files(session_id: str, before_snapshot: dict[str, float] = None) -> list[dict]:
    """扫描 Hermes 工作目录中最近生成的文件

    策略：
    - 如果提供了 before_snapshot（会话开始前的快照），只返回快照中不存在
      或 mtime 发生变化的文件（即本次会话新增/修改的文件）。
    - 如果未提供快照，降级为扫描最近30分钟内修改的文件（兼容旧逻辑）。
    排除 .hermes 等配置目录和 .local 目录。
    """
    files = []
    now = time.time()
    cutoff = now - 1800  # 30分钟内

    # 排除的目录名
    excluded_dirs = {'.hermes', '.local', '.cache', '.config', '.ssh', '.bashrc', '.profile'}

    def _scan_dir(dir_path: str, depth: int = 0):
        try:
            for entry in os.scandir(dir_path):
                if entry.name.startswith('.'):
                    continue
                if depth == 0 and entry.name in excluded_dirs:
                    continue
                if entry.is_file():
                    try:
                        stat = entry.stat()

                        # 如果有快照，只返回新增或修改的文件
                        if before_snapshot is not None:
                            old_mtime = before_snapshot.get(entry.path)
                            if old_mtime is not None and stat.st_mtime <= old_mtime:
                                continue  # 文件在快照中已存在且未修改，跳过
                        else:
                            # 无快照时降级为时间窗口过滤
                            if stat.st_mtime < cutoff:
                                continue

                        # 排除配置文件和日志
                        if entry.name.endswith(('.log', '.yaml', '.yml', '.conf', '.cfg', '.ini')):
                            continue
                        # 排除 debug 文件
                        if 'debug' in entry.name.lower():
                            continue

                        content_type = _guess_content_type(entry.name)
                        files.append({
                            "name": entry.name,
                            "path": entry.path,
                            "size": stat.st_size,
                            "modified": fromtimestamp_cn(stat.st_mtime).isoformat(),
                            "content_type": content_type,
                        })
                    except (OSError, PermissionError):
                        continue
                elif entry.is_dir() and depth < 1:
                    _scan_dir(entry.path, depth + 1)
        except (OSError, PermissionError):
            pass

    _scan_dir(_HERMES_WORK_DIR)

    # 按修改时间倒序
    files.sort(key=lambda f: f["modified"], reverse=True)
    return files


def _is_hermes_internal_path(path: str) -> bool:
    """判断路径是否位于 ~/.hermes 内部（技能定义、配置等 Hermes 自身运行态文件）。

    这些文件（尤其是 ~/.hermes/skills/** 的技能 SKILL.md）是 Hermes 的技能/配置，
    绝不能被当作「本次会话生成的产物」上传到 MinIO 并删除本地副本，否则会导致技能丢失
    （表现为 skill 上传后跑一段时间就找不到，且无手工删除记录）。
    """
    hermes_dir = os.path.normpath(os.path.join(os.path.expanduser("~"), ".hermes"))
    try:
        norm = os.path.normpath(os.path.abspath(path))
    except Exception:
        return False
    return norm == hermes_dir or norm.startswith(hermes_dir + os.sep)


# tm_file_upload 的 filename / originalFilename / storage_path 三列均为 varchar(500)，
# 对象键超出会被 DB 截断或报错；预留安全余量，写入前截断文件名（保留扩展名）。
_MAX_STORAGE_KEY_LEN = 480


def _fit_object_key_filename(filename: str, prefix: str) -> str:
    """把 basename 压到 object_key（prefix + '/' + filename）不超过 _MAX_STORAGE_KEY_LEN。

    长用户名 + 长文件名的组合可能让 storage_path 超过 varchar(500) 导致落库溢出静默降级；
    截断 basename 并保留扩展名，保证 _guess_content_type 的推断与前端下载扩展名不丢。
    """
    headroom = _MAX_STORAGE_KEY_LEN - len(prefix) - 1  # 减前缀长度与分隔斜杠
    if len(filename) <= headroom:
        return filename
    if headroom <= 1:
        return filename[:1]
    root, ext = os.path.splitext(filename)
    if len(ext) >= headroom:
        return filename[:headroom]
    return root[: headroom - len(ext)] + ext


def _upload_generated_files_to_minio(session_id: str, files: list[dict], username: Optional[str] = None, scope: str = "") -> None:
    """将本次会话生成的文件上传到 MinIO（保留本地副本，供后续轮回读）

    对象键为 {prefix}/{username}/{session_id}/{filename}，prefix 按 scope 区分
    agent-chat/agent-dots。
    上传成功后把 file["path"] 改写为对象键（并附加 object_key），但**不删除本地文件**：
    MinIO 作为持久化主存（下载/跨容器重建仍走 MinIO），本地副本保留在 $HOME 工作目录，
    让 agent 在后续轮次能用 read_file / search_files 回读「之前生成的文件」（例如
    「把如上 html 转 word」时先读回那份报告）。before_snapshot 在每轮开头拍摄，旧文件
    mtime 不变会被快照 diff 跳过，不会重复上传/重复登记。
    上传失败时保留原本地路径，降级为本地下载。
    """
    settings = get_settings()
    if not settings.minio_enabled:
        return
    for f in files:
        local_path = f.get("path")
        if not local_path or not os.path.isfile(local_path):
            continue
        # 兜底防御：~/.hermes 内部文件（技能定义、配置）绝不能当作生成文件上传
        if _is_hermes_internal_path(local_path):
            logger.warning(f"跳过 Hermes 内部文件，不当作生成文件上传: {local_path}")
            continue
        filename = os.path.basename(local_path)
        prefix = _chat_file_prefix(username, session_id, scope)
        filename = _fit_object_key_filename(filename, prefix)
        object_key = f"{prefix}/{filename}"
        if minio_client.upload_file(local_path, object_key):
            f["object_key"] = object_key
            f["path"] = object_key
            f["name"] = filename  # 同步截断后的名字，保证登记（original_filename）与展示一致
            # 本地副本保留，不删除：agent 后续轮次靠它回读已生成文件。
            # 磁盘清理由容器生命周期负责；本地副本与 MinIO 对象内容一致，无漂移风险。


async def _register_generated_files(session_id: str, files: list[dict], username: Optional[str] = None, scope: str = "") -> None:
    """将已上传到 MinIO 的生成文件登记到后端「非结构化数据管理」（tm_file_upload）。

    仅登记成功上传到 MinIO（带 object_key）的文件；后端会自动补建
    /{prefix}、/{prefix}/{username} 与 /{prefix}/{username}/{session_id} 三级文件夹
    （prefix 按 scope 区分 agent-chat/agent-dots）。任何失败均静默降级，不影响主流程。
    """
    settings = get_settings()
    if not settings.minio_enabled:
        return
    uploaded = [f for f in files if f.get("object_key")]
    if not uploaded:
        return
    tenant_id = f"/{_chat_file_prefix(username, session_id, scope)}"
    try:
        client = ServerApiClient(settings)
        try:
            for f in uploaded:
                name = f.get("name")
                object_key = f.get("object_key")
                if not name or not object_key:
                    continue
                try:
                    await client.register_generated_file(
                        filename=name,
                        file_size=int(f.get("size") or 0),
                        storage_path=object_key,
                        tenant_id=tenant_id,
                    )
                    logger.info(f"生成文件已登记到非结构化数据管理: {name} -> {object_key}")
                except Exception as e:
                    logger.warning(f"登记生成文件失败: {name}: {e}")
        finally:
            await client.close()
    except Exception as e:
        logger.warning(f"登记生成文件到后端失败: {e}")


def _guess_content_type(filename: str) -> str:
    """根据文件扩展名猜测 Content-Type"""
    ext_map = {
        '.txt': 'text/plain',
        '.log': 'text/plain',
        '.md': 'text/markdown',
        '.json': 'application/json',
        '.csv': 'text/csv',
        '.xml': 'application/xml',
        '.html': 'text/html',
        '.htm': 'text/html',
        '.css': 'text/css',
        '.js': 'application/javascript',
        '.ts': 'application/typescript',
        '.py': 'text/x-python',
        '.java': 'text/x-java-source',
        '.sql': 'application/sql',
        '.yaml': 'application/x-yaml',
        '.yml': 'application/x-yaml',
        '.pdf': 'application/pdf',
        '.png': 'image/png',
        '.jpg': 'image/jpeg',
        '.jpeg': 'image/jpeg',
        '.gif': 'image/gif',
        '.svg': 'image/svg+xml',
        '.zip': 'application/zip',
        '.tar': 'application/x-tar',
        '.gz': 'application/gzip',
        '.ttl': 'text/turtle',
        '.owl': 'application/rdf+xml',
        '.rdf': 'application/rdf+xml',
        '.nt': 'application/n-triples',
        '.n3': 'text/n3',
        '.xlsx': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
        '.xls': 'application/vnd.ms-excel',
        '.docx': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
        '.doc': 'application/msword',
        '.ppt': 'application/vnd.ms-powerpoint',
        '.pptx': 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
    }
    _, ext = os.path.splitext(filename.lower())
    return ext_map.get(ext, 'application/octet-stream')


def _detect_files_in_output(content: str) -> list[str]:
    """从 Hermes 输出内容中检测生成的文件路径

    检测模式：
    1. "Saved to /path/to/file" 或 "Saved file: /path/to/file"
    2. "Written to /path/to/file"
    3. "Created /path/to/file" 或 "Created file /path/to/file"
    4. "Output written to /path/to/file"
    5. Markdown 代码块中的文件路径注释 (// filepath: /path 或 # path: /path)
    6. 带文件扩展名的路径引用
    """
    patterns = [
        r'(?:Saved|saved)\s+(?:to|file[:\s]+)\s*[`"]?(/?[^\s`"`\']+\.\w+)[`"]?',
        r'(?:Written|written)\s+(?:to|file[:\s]+)\s*[`"]?(/?[^\s`"`\']+\.\w+)[`"]?',
        r'(?:Created|created)\s+(?:file\s+)?[`"]?(/?[^\s`"`\']+\.\w+)[`"]?',
        r'(?:Output|output)\s+(?:written\s+)?to\s*[`"]?(/?[^\s`"`\']+\.\w+)[`"]?',
        r'(?:File|file)\s*[:：]\s*[`"]?(/?[^\s`"`\']+\.\w+)[`"]?',
        r'[`"](/home/ontomind/[^\s`"`\']+\.\w+)[`"]',
        r'[`"](/tmp/[^\s`"`\']+\.\w+)[`"]',
    ]

    found = set()
    for pattern in patterns:
        for match in re.finditer(pattern, content):
            path = match.group(1).strip()
            if path and os.path.isfile(path) and not _is_hermes_internal_path(path):
                found.add(path)

    return list(found)


# 可作为「生成产物」下载的扩展名（小写）。用于从回答正文里识别「仅文件名、无路径」的
# 产物引用（如「文件已生成：xxx.log」），再回退到工作目录按 basename 定位。
_BARE_FILENAME_EXTS = (
    "log", "txt", "md", "csv", "json", "doc", "docx", "ppt", "pptx", "xls", "xlsx", "html",
    "htm", "pdf", "ttl", "zip", "gz", "tar", "sql", "py", "java", "xml",
    "yaml", "yml", "png", "jpg", "jpeg", "gif", "svg", "n3", "nt", "owl",
    "rdf", "ts", "js", "css", "ini", "conf", "cfg", "sh",
)

# 匹配「裸文件名」：以中英文字符开头、含一个已知扩展名、前后不是路径/单词延续字符。
# 前后边界（不含 / 与 . 等）保证不会把 /home/x/foo.log 里的 foo.log 当裸文件名误抓。
_BARE_FILENAME_RE = re.compile(
    r"(?<![\w/.一-鿿-])"
    r"([\w一-鿿][\w一-鿿.-]{0,120}\.(?:"
    + "|".join(_BARE_FILENAME_EXTS)
    + r"))"
    r"(?![\w一-鿿.])"
)


def _resolve_bare_filenames(text_blob: str, before_snapshot: dict[str, float] | None = None) -> list[str]:
    """把回答正文里「仅文件名、无路径」的产物引用定位成工作目录里的真实文件。

    背景：LLM 生成文件后在回答里常只写「文件已生成：ontomind-agent-xxx.log」，既不带
    绝对路径也不带 "Saved to /path" 之类标记，_detect_files_in_output 的正则抓不到，
    导致 done 事件 generated_files 为空、前端没有下载入口。这里按 basename 精确匹配
    兜底，并用 before_snapshot（本轮开始前的快照）+ 时间窗约束「本会话新增/修改」，
    避免误把历史文件或其他用户同名文件算进本次产物（共享 $HOME 隔离边界不被破坏）。
    """
    if not text_blob:
        return []
    candidates: set[str] = set()
    for m in _BARE_FILENAME_RE.finditer(text_blob):
        name = m.group(1)
        if name:
            candidates.add(os.path.basename(name))
    if not candidates:
        return []

    now = time.time()
    cutoff = now - 1800  # 30 分钟：快照里没有的文件（.log 被快照排除）按时间窗兜底
    resolved: list[str] = []
    seen: set[str] = set()
    excluded_dirs = {".hermes", ".local", ".cache", ".config", ".ssh"}

    def _walk(dir_path: str, depth: int) -> None:
        try:
            for entry in os.scandir(dir_path):
                if entry.name.startswith("."):
                    continue
                if depth == 0 and entry.name in excluded_dirs:
                    continue
                if entry.is_file():
                    if entry.name not in candidates:
                        continue
                    try:
                        stat = entry.stat()
                    except (OSError, PermissionError):
                        continue
                    if before_snapshot is not None:
                        old = before_snapshot.get(entry.path)
                        if old is not None:
                            if stat.st_mtime <= old:
                                continue
                        elif stat.st_mtime < cutoff:
                            continue
                    elif stat.st_mtime < cutoff:
                        continue
                    p = os.path.abspath(entry.path)
                    if p in seen:
                        continue
                    if _is_hermes_internal_path(p):
                        continue
                    seen.add(p)
                    resolved.append(p)
                elif entry.is_dir() and depth < 2:
                    _walk(entry.path, depth + 1)
        except (OSError, PermissionError):
            pass

    _walk(_HERMES_WORK_DIR, 0)
    return resolved


def _collect_generated_files(session_id: str, before_snapshot: dict[str, float], text_blob: str, extra_files: list[dict] | None = None) -> list[dict]:
    """汇总本次会话生成的文件（仅本会话输出文本检测到的路径 + 显式传入的额外文件，去重合并）

    Pool 路径与子进程路径共用，保证两条路径都能向前端上报 generated_files。

    安全说明：不再用 _scan_generated_files 对共享 $HOME 做 mtime diff。多用户共用同一
    agent 容器，$HOME 里「本次会话新增/修改」的文件无法按用户归属——并发用户 B 在本会话
    期间生成的文档报告会被误算进本会话，导致聊天窗口出现他人文件。这里改为只按
    「本会话自己的输出文本里显式引用的路径」（_detect_files_in_output）归属，从根本上
    切断跨用户文件泄漏。Word 全文文档由调用方经 extra_files 显式传入（其内容即本会话回答）。
    """
    generated_files: list[dict] = []
    seen_paths: set[str] = set()
    for f in extra_files or []:
        if not f or not f.get("path"):
            continue
        generated_files.append(f)
        seen_paths.add(f["path"])
    detected_paths = _detect_files_in_output(text_blob or "")
    for p in _resolve_bare_filenames(text_blob or "", before_snapshot):
        if p not in detected_paths:
            detected_paths.append(p)
    for p in detected_paths:
        if p in seen_paths:
            continue
        try:
            stat = os.stat(p)
            generated_files.append({
                "name": os.path.basename(p),
                "path": p,
                "size": stat.st_size,
                "modified": fromtimestamp_cn(stat.st_mtime).isoformat(),
                "content_type": _guess_content_type(os.path.basename(p)),
            })
            seen_paths.add(p)
        except (OSError, PermissionError):
            pass
    return generated_files


@router.post("/files/upload")
async def upload_chat_file(
    session_id: Optional[str] = Form(None, description="会话ID，用于 MinIO 对象键命名（可空）"),
    file: UploadFile = File(..., description="用户上传的附件文件"),
    scope: Optional[str] = Form(None, description="对话 scope（watch/modeling/空），决定 MinIO 顶层目录 agent-dots/agent-chat"),
    auth: dict = Depends(require_auth),
):
    """上传聊天附件：写入工作目录 + 持久化到 MinIO，供 agent 用 read_file 回读。

    - 本地写入 ~/{user_key}/{filename}（按用户隔离的子目录，避免单容器多用户同名附件互相覆盖）
    - MinIO 对象键 {prefix}/{username}/{session_id}/{filename}，prefix 按 scope 区分
      agent-chat/agent-dots，跨容器重建可恢复
    返回对象引用 + read_path（相对工作目录、供 agent read_file 读取的路径），前端据此在
    消息里提示 agent 用 read_file 读取（PDF/Word/Excel 由 agent 侧 read_extract 抽取，
    前端不做任何文本抽取，两边不耦合）。
    """
    settings = get_settings()

    if not file.filename:
        raise HTTPException(status_code=400, detail="文件名不能为空")

    # 仅保留 basename，防路径穿越；禁止以 . 开头
    filename = os.path.basename(file.filename.strip())
    if not filename or filename.startswith('.'):
        raise HTTPException(status_code=400, detail="非法文件名")

    data = await file.read()
    if not data:
        raise HTTPException(status_code=400, detail="文件内容为空")
    if len(data) > 50 * 1024 * 1024:
        raise HTTPException(status_code=413, detail="文件过大，最大支持 50MB")

    # 本地副本写入按用户隔离的子目录（~/{user_key}/），避免多用户同名附件在共享 $HOME 根互踩；
    # user_key 已经 _safe_profile_username 消毒（无 /、\\、空白），拼接安全。
    user_key = _safe_profile_username((auth or {}).get("sub")) or "anonymous"
    local_dir = os.path.join(_HERMES_WORK_DIR, user_key)
    os.makedirs(local_dir, exist_ok=True)
    local_path = os.path.join(local_dir, filename)
    read_path = f"{user_key}/{filename}"  # agent read_file 的相对路径（相对 $HOME 工作目录）
    try:
        with open(local_path, "wb") as f:
            f.write(data)
    except OSError as e:
        logger.error(f"保存上传文件失败 {filename}: {e}")
        raise HTTPException(status_code=500, detail=f"保存文件失败: {str(e)}")

    # 持久化到 MinIO（失败降级为仅本地，不打断主流程）；按用户隔离落盘
    object_key = ""
    if settings.minio_enabled and settings.agent_minio_prefix:
        sub = (auth or {}).get("sub")
        object_key = f"{_chat_file_prefix(sub, session_id, scope or '')}/{filename}"
        if not minio_client.upload_file(local_path, object_key):
            logger.warning(f"上传附件到 MinIO 失败，降级为本地: {filename}")
            object_key = ""

    return {
        "name": filename,
        "path": object_key or local_path,
        "object_key": object_key or None,
        "read_path": read_path,
        "size": len(data),
        "content_type": _guess_content_type(filename),
    }


@router.get("/files")
async def list_generated_files(session_id: Optional[str] = None, auth: dict = Depends(require_auth)):
    """列出 Hermes 生成的文件

    Args:
        session_id: 可选的会话ID，只返回该会话生成的文件

    越权防护：始终按当前用户前缀（agent-chat/agent-dots）/{user_key}/ 列举；不再在
    session_id 为空时回退到共享 $HOME 目录扫描（会泄漏其他用户的文件清单）。
    """
    settings = get_settings()
    if settings.minio_enabled and settings.agent_minio_prefix:
        username = (auth or {}).get("sub")
        user_key = _safe_profile_username(username) or "anonymous"
        minio_files = []
        for base in _user_file_prefixes(user_key):
            prefix = f"{base}/{session_id}/" if session_id else f"{base}/"
            minio_files.extend(minio_client.list_objects(prefix) or [])
        for f in minio_files:
            f["content_type"] = _guess_content_type(f["name"])
        return {"files": minio_files}
    files = _scan_generated_files(session_id or "")
    return {"files": files}


def _user_file_prefixes(user_key: str) -> list[str]:
    """当前用户可访问的 MinIO 对象键前缀（去重）：agent-chat 与 agent-dots 两个顶层目录。"""
    settings = get_settings()
    prefixes = []
    for p in (settings.agent_minio_prefix, getattr(settings, "agent_minio_prefix_dots", None)):
        if p and p not in prefixes:
            prefixes.append(f"{p}/{user_key}")
    return prefixes


def _is_minio_object_key(path: str) -> bool:
    """判断 path 是否为 MinIO 对象键（以 agent-chat/agent-dots 顶层前缀开头）。"""
    settings = get_settings()
    prefixes = [p for p in (settings.agent_minio_prefix, getattr(settings, "agent_minio_prefix_dots", None)) if p]
    return any(path.startswith(p + "/") for p in prefixes)


@router.get("/files/download")
async def download_generated_file(path: str, auth: dict = Depends(require_auth)):
    """下载 Hermes 生成的文件

    支持两种来源：
    1. MinIO 对象键（以 agent-chat/agent-dots 前缀开头，如 agent-chat/...）：从 MinIO 流式下载
    2. 本地路径：从 Hermes 工作目录读取（兼容旧行为）

    越权防护：MinIO 对象键必须落在当前用户前缀 agent-chat/{user_key}/ 或
    agent-dots/{user_key}/ 下，防止登录用户（含 admin）凭对象键下载其他用户生成的文档报告。

    Args:
        path: MinIO 对象键或本地文件路径（相对工作目录或绝对路径）
    """
    settings = get_settings()

    # 分支一：MinIO 对象键下载（agent-chat 或 agent-dots 前缀）
    if settings.minio_enabled and settings.agent_minio_prefix and _is_minio_object_key(path):
        # 对象键格式 {prefix}/{user_key}/{session_id}/{filename}，仅允许访问本人前缀下的对象
        user_key = _safe_profile_username((auth or {}).get("sub")) or "anonymous"
        if not any(path.startswith(f"{base}/") for base in _user_file_prefixes(user_key)):
            raise HTTPException(status_code=403, detail="无权访问该文件")
        stat = minio_client.stat_object(path)
        if stat is None:
            raise HTTPException(status_code=404, detail="文件不存在")
        resp = minio_client.get_object(path)
        if resp is None:
            raise HTTPException(status_code=404, detail="文件不存在")

        filename = os.path.basename(path)
        content_type = _guess_content_type(filename)

        def iter_chunks():
            try:
                for chunk in resp.stream(32 * 1024):
                    yield chunk
            finally:
                resp.close()
                resp.release_conn()

        from urllib.parse import quote
        disposition = f"attachment; filename*=UTF-8''{quote(filename)}"
        return StreamingResponse(
            iter_chunks(),
            media_type=content_type,
            headers={
                "Content-Disposition": disposition,
                "Content-Length": str(stat.size),
            },
        )

    # 分支二：本地路径下载（原有逻辑）——仅 MinIO 未启用时允许。
    # MinIO 启用时，生成文件一律走分支一（对象键 + 用户前缀校验）；共享 $HOME 的本地文件
    # 没有按用户归属的元数据，任何登录用户（含 admin）凭绝对路径即可下载他人文档报告，
    # 故 MinIO 启用时关闭本地路径下载分支，杜绝这一越权向量。仅当 MinIO 完全未启用（无
    # 持久化、无隔离能力）时才回退到本地路径，兼容旧部署。
    if settings.minio_enabled and settings.agent_minio_prefix:
        raise HTTPException(status_code=403, detail="请通过会话内生成文件入口下载")

    # 安全检查：防止路径遍历攻击
    norm_path = os.path.normpath(path)
    if '..' in norm_path.split(os.sep):
        raise HTTPException(status_code=400, detail="非法路径")

    # 构建完整路径
    if path.startswith('/'):
        full_path = path
    else:
        full_path = os.path.join(_HERMES_WORK_DIR, path)

    # 规范化路径
    full_path = os.path.normpath(full_path)

    # 安全检查：确保路径在允许的目录内
    work_dir_norm = os.path.normpath(_HERMES_WORK_DIR)
    tmp_dir_norm = os.path.normpath("/tmp")
    if not (full_path.startswith(work_dir_norm) or full_path.startswith(tmp_dir_norm)):
        raise HTTPException(status_code=403, detail="无权访问该路径")

    # 检查文件存在性
    if not os.path.isfile(full_path):
        raise HTTPException(status_code=404, detail="文件不存在")

    # 获取文件名
    filename = os.path.basename(full_path)
    content_type = _guess_content_type(filename)

    return FileResponse(
        path=full_path,
        filename=filename,
        media_type=content_type,
    )
