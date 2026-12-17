"""
OntoMind Notebook Custom Magics
================================

提供 %%sparql、%ontomind_connect、%%osql 三种 magic，通过 MCP Server 访问平台数据。

用法:
    # SPARQL 查询（通过 MCP 调用 Jena TDB2）
    %%sparql <ontology_id>
    SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 10

    # 列出平台所有数据源
    %ontomind_connect --list

    # 连接到指定数据源（按名称或 ID）
    %ontomind_connect 生产MySQL
    %ontomind_connect datasource_<uuid>

    # 用 %%osql 直接查询指定数据源（不切换默认连接）
    %%osql 生产MySQL
    SELECT * FROM users LIMIT 10

依赖:
    - requests (已预装)
    - pandas (已预装)
    - sqlalchemy (已预装)
    - jupysql (已预装，提供 %%sql 基础)
    - 驱动: pymysql / psycopg2-binary / clickhouse-connect / pyhive (已预装)

环境变量:
    - ONTOMIND_MCP_URL: MCP Server URL (默认 http://ontomind-mcp:8101/mcp)
    - ONTOMIND_DEFAULT_ONTOLOGY_ID: 默认本体 ID
    - ONTOMIND_SERVER_API_URL: 后端 API URL (默认 http://ontomind-server:17387/api/v1)
    - ONTOMIND_JWT_TOKEN: 平台 JWT Token（访问数据源 API 需要）
"""
import os
import json
import time
import requests
import pandas as pd
from IPython.core.magic import Magics, magics_class, cell_magic, line_magic, needs_local_scope
from IPython.core.magic_arguments import argument, magic_arguments, parse_argstring


MCP_URL = os.environ.get("ONTOMIND_MCP_URL", "http://ontomind-mcp:8101/mcp")
SERVER_API_URL = os.environ.get("ONTOMIND_SERVER_API_URL", "http://ontomind-server:17387/api/v1")
JWT_TOKEN = os.environ.get("ONTOMIND_JWT_TOKEN", "")
DEFAULT_ONTOLOGY_ID = os.environ.get("ONTOMIND_DEFAULT_ONTOLOGY_ID", "1")

# 平台登录 JWT：env（容器 spawn 时由 JupyterHub 注入）快路径 + 向 Hub 现取（支持续期）。
# 单用户服务器/内核自带 JUPYTERHUB_API_TOKEN，可向 /hub/ontomind/session-token 取当前用户 JWT。
_HUB_TOKEN_TTL_SECONDS = 300.0
_HUB_TOKEN_RETRY_SECONDS = 60.0
_session_token_cache: dict = {"token": "", "next_fetch": 0.0}


def _fetch_session_token_from_hub() -> str:
    """用 JUPYTERHUB_API_TOKEN 向 Hub 取平台 JWT（身份存 Hub 加密 auth_state，不落共享卷）。"""
    hub_api = os.environ.get("JUPYTERHUB_API_URL", "").rstrip("/")
    api_token = os.environ.get("JUPYTERHUB_API_TOKEN", "")
    if not hub_api or not api_token:
        return ""
    hub_root = hub_api[:-4] if hub_api.endswith("/api") else hub_api
    try:
        resp = requests.get(
            f"{hub_root}/ontomind/session-token",
            headers={"Authorization": f"token {api_token}"},
            timeout=5,
        )
        resp.raise_for_status()
        return (resp.json() or {}).get("token", "") or ""
    except Exception:
        return ""


def _get_jwt_token() -> str:
    """取当前平台 JWT：Hub 现取（成功缓存 5 分钟、失败退避 60s）→ 上次成功值 → 环境变量。"""
    now = time.monotonic()
    if now < float(_session_token_cache["next_fetch"] or 0.0):
        return str(_session_token_cache["token"] or "") or JWT_TOKEN
    token = _fetch_session_token_from_hub()
    if token:
        _session_token_cache["token"] = token
        _session_token_cache["next_fetch"] = now + _HUB_TOKEN_TTL_SECONDS
    else:
        _session_token_cache["next_fetch"] = now + _HUB_TOKEN_RETRY_SECONDS
    return str(_session_token_cache["token"] or "") or JWT_TOKEN


# ============================================================================
# 工具函数
# ============================================================================

def _call_mcp_tool(name: str, arguments: dict) -> dict:
    """通过 MCP HTTP 端点调用工具（REST 风格: POST /mcp/tools/call）"""
    url = f"{MCP_URL}/tools/call"
    payload = {"name": name, "arguments": arguments}
    resp = requests.post(url, json=payload, timeout=60)
    resp.raise_for_status()
    data = resp.json()
    if "result" in data:
        result = data["result"]
        if isinstance(result, dict) and "content" in result:
            content = result["content"]
            if isinstance(content, list) and len(content) > 0:
                text = content[0].get("text", "{}")
                try:
                    return json.loads(text) if isinstance(text, str) else text
                except json.JSONDecodeError:
                    return {"raw": text}
        return result
    return data


def _server_api_get(path: str, auth: bool = True) -> list | dict:
    """调用 ontomind-server REST API。

    auth=True 时带用户 JWT（/datasources 等 IAM checkRead 接口必须）；
    auth=False 保留内部直连口径（如 connection-config 由后端 @PreAuthorize
    ADMIN/OPERATOR + 内部旁路放行，带 VIEWER JWT 反而会被拒）。
    """
    url = f"{SERVER_API_URL}{path}"
    headers = {}
    jwt_token = _get_jwt_token() if auth else ""
    if jwt_token:
        headers["Authorization"] = f"Bearer {jwt_token}"
    resp = requests.get(url, headers=headers, timeout=30)
    if resp.status_code == 401 and auth:
        # JWT 过期/被撤销：清缓存强制下次向 Hub 重取（用户重登后即恢复）
        _session_token_cache["next_fetch"] = 0.0
    resp.raise_for_status()
    data = resp.json()
    # 后端统一返回 {code, message, data} 格式
    if isinstance(data, dict) and "data" in data:
        return data["data"]
    return data


# ============================================================================
# 数据源连接字符串构建
# ============================================================================

# 数据库类型 → SQLAlchemy URL 前缀映射
_DB_TYPE_TO_SQLALCHEMY = {
    "mysql":      "mysql+pymysql",
    "doris":      "mysql+pymysql",      # Doris 用 MySQL 协议
    "starrocks":  "mysql+pymysql",      # StarRocks 兼容 MySQL 协议
    "oceanbase":  "mysql+pymysql",      # OceanBase MySQL 模式（OceanBase Connector 协议亦兼容 MySQL）
    # OceanBase Oracle 模式后端仍用 MySQL 线协议连接（oceanbase-client），SQL 方言由用户按 Oracle 语法书写
    "oceanbase-oracle": "mysql+pymysql",
    "postgresql": "postgresql+psycopg2",
    "postgres":   "postgresql+psycopg2",
    "clickhouse": "clickhouse+native",
    "hive":       "hive",
}

# 各数据库类型默认端口（与后端 DbTypeUtil.defaultPort 保持一致）
_DB_TYPE_DEFAULT_PORT = {
    "mysql": 3306,
    "doris": 9030,
    "starrocks": 9030,
    "oceanbase": 2881,
    "oceanbase-oracle": 2881,
    "postgresql": 5432,
    "postgres": 5432,
    "clickhouse": 8123,
    "hive": 10000,
}


def _normalize_db_type(config: dict) -> str:
    """归一化 dbType：OceanBase 按兼容模式归一化为 oceanbase / oceanbase-oracle。"""
    db_type = str(config.get("dbType") or "mysql").lower().strip()
    if db_type in ("oceanbase", "oceanbase-mysql", "oceanbase-oracle"):
        mode = str(config.get("oceanbaseMode") or config.get("compatMode")
                   or config.get("oceanbaseCompatibilityMode") or "").lower().strip()
        if db_type == "oceanbase-oracle" or mode in ("oracle", "oracle_mode", "oracle-mode", "oracle mode"):
            return "oceanbase-oracle"
        return "oceanbase"
    return db_type


def _build_sqlalchemy_url(config: dict) -> str:
    """从数据源 configJson 构建 SQLAlchemy 连接字符串"""
    # 方式1：configJson 已有完整 url（jdbc:xxx://...）
    jdbc_url = config.get("url", "")
    if jdbc_url:
        return _jdbc_to_sqlalchemy_url(jdbc_url, config)

    # 方式2：从 dbType + host + port + database 构建
    db_type = _normalize_db_type(config)
    host = config.get("host", "localhost")
    port = config.get("port") or _DB_TYPE_DEFAULT_PORT.get(db_type)
    database = config.get("database", "")
    username = config.get("username", "root")
    password = config.get("password", "")

    if db_type not in _DB_TYPE_TO_SQLALCHEMY:
        raise ValueError(f"不支持的数据源类型: {db_type}，支持: {list(_DB_TYPE_TO_SQLALCHEMY.keys())}")

    driver = _DB_TYPE_TO_SQLALCHEMY[db_type]

    from urllib.parse import quote_plus
    pwd_quoted = quote_plus(password) if password else ""
    port_part = f":{port}" if port else ""

    # Hive 走 thrift 协议；有密码（LDAP/自定义认证）时同样拼 user:pass@，
    # 与后端 JDBC（DriverManager.getConnection(url, user, pass)）一致；无密码保持原格式。
    if db_type == "hive":
        auth = f"{username}:{pwd_quoted}@" if password else ""
        return f"{driver}://{auth}{host}{port_part}/{database}"

    # 其他数据库标准格式: driver://user:pass@host:port/database
    auth = f"{username}:{pwd_quoted}@" if password else f"{username}@"
    return f"{driver}://{auth}{host}{port_part}/{database}"


def _jdbc_to_sqlalchemy_url(jdbc_url: str, config: dict) -> str:
    """将 JDBC URL 转为 SQLAlchemy URL"""
    username = config.get("username", "root")
    password = config.get("password", "")
    from urllib.parse import quote_plus
    pwd_quoted = quote_plus(password) if password else ""

    # jdbc:mysql://host:port/db?params → mysql+pymysql://user:pass@host:port/db?params
    if jdbc_url.startswith("jdbc:mysql:"):
        rest = jdbc_url[len("jdbc:mysql:"):]
        auth = f"{username}:{pwd_quoted}@" if password else f"{username}@"
        return f"mysql+pymysql:{auth}{rest}"
    elif jdbc_url.startswith("jdbc:starrocks:"):
        # StarRocks 用 MySQL 协议：jdbc:starrocks:// → mysql+pymysql://
        rest = jdbc_url[len("jdbc:starrocks:"):]
        auth = f"{username}:{pwd_quoted}@" if password else f"{username}@"
        return f"mysql+pymysql:{auth}{rest}"
    elif jdbc_url.startswith("jdbc:oceanbase:"):
        # OceanBase Connector/J 与 MySQL 协议兼容：jdbc:oceanbase:// → mysql+pymysql://
        rest = jdbc_url[len("jdbc:oceanbase:"):]
        auth = f"{username}:{pwd_quoted}@" if password else f"{username}@"
        return f"mysql+pymysql:{auth}{rest}"
    elif jdbc_url.startswith("jdbc:postgresql:"):
        rest = jdbc_url[len("jdbc:postgresql:"):]
        auth = f"{username}:{pwd_quoted}@" if password else f"{username}@"
        return f"postgresql+psycopg2:{auth}{rest}"
    elif jdbc_url.startswith("jdbc:clickhouse:") or jdbc_url.startswith("jdbc:ch:"):
        rest = jdbc_url[len("jdbc:clickhouse:"):] if jdbc_url.startswith("jdbc:clickhouse:") else jdbc_url[len("jdbc:ch:"):]
        auth = f"{username}:{pwd_quoted}@" if password else f"{username}@"
        return f"clickhouse+native:{auth}{rest}"
    elif jdbc_url.startswith("jdbc:hive2:"):
        rest = jdbc_url[len("jdbc:hive2:"):]
        # hive:{auth}{rest} → hive://user:pass@host:port/db（标准 SQLAlchemy 格式）
        auth = f"{username}:{pwd_quoted}@" if password else ""
        return f"hive:{auth}{rest}"
    else:
        raise ValueError(f"无法识别的 JDBC URL: {jdbc_url}")


def _list_datasources() -> list:
    """获取平台所有数据源列表"""
    return _server_api_get("/datasources") or []


def _get_connection_config(datasource_id: str) -> dict:
    """获取数据源真实连接配置（含密码）。

    列表接口 /datasources 为安全已把 configJson.password 脱敏置空，直连数据库
    必须走专用端点 /datasources/{id}/connection-config 取回真实密码。
    """
    # 不带用户 JWT：该端点由后端 @PreAuthorize(ADMIN/OPERATOR) + 内部直连旁路放行，
    # 带 VIEWER 用户 JWT 会被 403（历史上 %%osql 对所有内部调用方开放，保持原口径）
    return _server_api_get(f"/datasources/{datasource_id}/connection-config", auth=False)


def _find_datasource(name_or_id: str) -> dict | None:
    """按名称或 ID 查找数据源，返回含真实密码的完整数据源对象（供直连）"""
    ds_list = _list_datasources()
    for ds in ds_list:
        if ds.get("id") == name_or_id or ds.get("name") == name_or_id \
                or f"datasource_{ds.get('id')}" == name_or_id:
            try:
                return _get_connection_config(ds.get("id"))
            except Exception as e:
                # 后端未升级（尚无 /connection-config 端点）时回退到脱敏对象，
                # 让下游以「密码为空」报错而非 404，便于定位需要重新部署 server。
                print(f"⚠️ 获取数据源「{ds.get('name')}」真实连接配置失败（后端可能未升级）: {e}")
                return ds
    return None


# ============================================================================
# %osql 返回行数上限（从后台系统配置读取，缺省 default=1000 / max=100000）
# ============================================================================

_OSQL_DEFAULT_LIMIT = 1000
_OSQL_MAX_LIMIT = 100000
_OSQL_LIMIT_CACHE_TTL_SECONDS = 60.0  # 短 TTL：后台改配置后 1 分钟内生效
_osql_limits_cache: dict | None = None
_osql_limits_cache_at: float = 0.0


def _get_osql_limits() -> dict:
    """读取 %%osql/%osql 的默认返回行数与硬上限（TTL 缓存 60s，失败回退默认值）。

    直连内部接口（不带 JWT），由后端 InternalServiceAuthFilter 对无 X-Real-IP 的
    内部请求注入 OPERATOR 身份，故无需用户 token 即可读取。
    返回 {"default": int, "max": int}。
    """
    global _osql_limits_cache, _osql_limits_cache_at
    now = time.monotonic()
    if _osql_limits_cache is not None and (now - _osql_limits_cache_at) < _OSQL_LIMIT_CACHE_TTL_SECONDS:
        return _osql_limits_cache

    limits = {"default": _OSQL_DEFAULT_LIMIT, "max": _OSQL_MAX_LIMIT}
    try:
        resp = requests.get(f"{SERVER_API_URL}/system-configs/notebook/chat", timeout=5)
        resp.raise_for_status()
        data = resp.json()
        cfg = data.get("data") if isinstance(data, dict) else {}
        if isinstance((cfg or {}).get("osqlDefaultLimit"), int) and cfg["osqlDefaultLimit"] > 0:
            limits["default"] = cfg["osqlDefaultLimit"]
        if isinstance((cfg or {}).get("osqlMaxLimit"), int) and cfg["osqlMaxLimit"] > 0:
            limits["max"] = cfg["osqlMaxLimit"]
    except Exception:
        pass
    _osql_limits_cache = limits
    _osql_limits_cache_at = now
    return limits


# ============================================================================
# Magics 实现
# ============================================================================

@magics_class
class OntoMindMagics(Magics):
    """OntoMind 自定义 cell magics"""

    # ----------------------------------------------------------------------
    # %%sparql — SPARQL 查询（通过 MCP）
    # ----------------------------------------------------------------------
    @magic_arguments()
    @argument("ontology_id", nargs="?", default=None,
              help=f"本体 ID (默认: 环境变量 ONTOMIND_DEFAULT_ONTOLOGY_ID={DEFAULT_ONTOLOGY_ID})")
    @argument("-l", "--limit", type=int, default=None,
              help="结果数量限制 (默认跟随系统配置 mcp.sparql.default-limit，硬上限 mcp.sparql.max-limit)")
    @argument("-r", "--raw", action="store_true",
              help="返回原始 JSON 而非 DataFrame")
    @cell_magic("sparql")
    def sparql(self, line, cell):
        """%%sparql cell magic — 通过 MCP 查询本体知识图谱"""
        args = parse_argstring(self.sparql, line)
        ontology_id = args.ontology_id or DEFAULT_ONTOLOGY_ID
        if not ontology_id:
            print("❌ 未指定 ontology_id，请在 %%sparql 后传入或设置环境变量 ONTOMIND_DEFAULT_ONTOLOGY_ID")
            return

        query = cell.strip()
        if not query:
            print("❌ SPARQL 查询为空")
            return

        # 未指定 -l 时不传 limit，由服务端按 mcp.sparql.default-limit 生效；
        # 显式指定 -l 才下发，避免魔术在服务端配置之上再硬编码一个更小的默认值。
        mcp_args = {
            "ontology_id": str(ontology_id),
            "query": query,
        }
        if args.limit is not None:
            mcp_args["limit"] = args.limit

        limit_label = args.limit if args.limit is not None else "服务端默认"
        print(f"🔍 执行 SPARQL 查询 (ontology_id={ontology_id}, limit={limit_label})...")
        try:
            result = _call_mcp_tool("sparql_query", mcp_args)
        except requests.exceptions.RequestException as e:
            print(f"❌ MCP 调用失败: {e}")
            return
        except Exception as e:
            print(f"❌ 查询失败: {e}")
            return

        if args.raw:
            return result

        # 服务端以 Markdown 返回结果并自带截断提示，这里显式识别截断标记再提示一次，
        # 让 AI/用户都能明确知道结果可能不完整。
        if isinstance(result, dict) and isinstance(result.get("raw"), str) and "已截断" in result["raw"]:
            print("⚠️ SPARQL 结果已被服务端截断（超出返回行数上限）。如需完整结果，"
                  "请加 -l 更大的值或改写查询收窄范围。")

        if isinstance(result, dict):
            bindings = (
                result.get("results", {}).get("bindings")
                or result.get("rows")
                or result.get("data")
                or result.get("bindings")
            )
            if bindings:
                df = pd.DataFrame(bindings)
                for col in df.columns:
                    df[col] = df[col].apply(
                        lambda x: x.get("value") if isinstance(x, dict) else x
                    )
                print(f"✓ 返回 {len(df)} 行")
                return df
            elif "error" in result:
                print(f"❌ 查询错误: {result['error']}")
                return result
        print("⚠ 无法解析为 DataFrame，返回原始结果")
        return result

    # ----------------------------------------------------------------------
    # %ontomind_connect — 列出/连接数据源
    # ----------------------------------------------------------------------
    @magic_arguments()
    @argument("name", nargs="?", default=None,
              help="数据源名称或 ID（省略则列出所有数据源）")
    @argument("--list", "-l", action="store_true",
              help="列出所有可用数据源")
    @argument("--raw", "-r", action="store_true",
              help="返回原始数据源列表（不打印表格）")
    @line_magic
    def ontomind_connect(self, line):
        """%ontomind_connect — 列出或连接到平台数据源

        用法:
            %ontomind_connect              # 列出所有数据源
            %ontomind_connect --list       # 同上
            %ontomind_connect 生产MySQL     # 连接到指定数据源
            %ontomind_connect datasource_<uuid>  # 用 ID 连接
        """
        args = parse_argstring(self.ontomind_connect, line)

        # 列出数据源
        if args.list or not args.name:
            try:
                ds_list = _list_datasources()
            except Exception as e:
                print(f"❌ 获取数据源列表失败: {e}")
                print(f"   请检查 SERVER_API_URL={SERVER_API_URL} 是否可达，JWT_TOKEN 是否有效")
                return

            if not ds_list:
                print("📭 暂无数据源，请在 OntoMind 平台「结构化数据管理」页面添加")
                return

            if args.raw:
                return ds_list

            # 打印数据源列表
            print(f"📋 平台数据源列表 ({len(ds_list)} 个):\n")
            print(f"  {'名称':<20} {'类型':<15} {'ID':<38} {'状态':<10}")
            print(f"  {'─'*20} {'─'*15} {'─'*38} {'─'*10}")
            for ds in ds_list:
                name = ds.get("name", "")[:20]
                ds_type = ds.get("type", "")[:15]
                ds_id = ds.get("id", "")[:38]
                status = ds.get("status", "")[:10]
                print(f"  {name:<20} {ds_type:<15} {ds_id:<38} {status:<10}")
            print(f"\n💡 连接方式: %ontomind_connect <名称或ID>")
            return

        # 连接到指定数据源
        name = args.name
        try:
            ds = _find_datasource(name)
        except Exception as e:
            print(f"❌ 查找数据源失败: {e}")
            return

        if not ds:
            print(f"❌ 未找到数据源: {name}")
            print(f"   使用 %ontomind_connect --list 查看所有数据源")
            return

        # 解析 configJson，构建 SQLAlchemy URL
        try:
            config = json.loads(ds.get("configJson", "{}"))
        except json.JSONDecodeError:
            print(f"❌ 数据源 {ds.get('name')} 的 configJson 格式无效")
            return

        try:
            sa_url = _build_sqlalchemy_url(config)
        except ValueError as e:
            print(f"❌ 构建连接字符串失败: {e}")
            return

        # 通过 jupysql 建立 %%sql 连接
        try:
            ip = get_ipython()
            # 执行 %sql <url>，建立默认连接
            ip.run_line_magic("sql", sa_url)
            print(f"✓ 已连接到数据源: {ds.get('name')} ({ds.get('type')})")
            print(f"  现在可以用 %%sql 执行查询")
        except Exception as e:
            print(f"❌ 连接失败: {e}")
            print(f"  SQLAlchemy URL: {sa_url.split('@')[0]}@***")
            return

    # ----------------------------------------------------------------------
    # %%osql — 查询指定数据源（不切换默认连接）
    # ----------------------------------------------------------------------
    @magic_arguments()
    @argument("name", help="数据源名称或 ID")
    @argument("-l", "--limit", type=int, default=None,
              help="结果数量限制 (默认读取系统配置，当前 1000)")
    @cell_magic("osql")
    @needs_local_scope
    def osql(self, line, cell, local_ns=None):
        """%%osql cell magic — 查询指定数据源

        用法:
            %%osql 生产MySQL
            SELECT * FROM users LIMIT 10

            %%osql 分析CK -l 50
            SELECT count() FROM events WHERE date = today()
        """
        args = parse_argstring(self.osql, line)
        name = args.name
        query = cell.strip()

        return self._execute_osql(name, query, args.limit)

    @magic_arguments()
    @argument("name", help="数据源名称或 ID")
    @argument("query", nargs="*", help="SQL 查询语句")
    @argument("-l", "--limit", type=int, default=None,
              help="结果数量限制 (默认读取系统配置，当前 1000)")
    @line_magic("osql")
    @needs_local_scope
    def osql_line(self, line, local_ns=None):
        """%osql line magic — 在 Python 代码中内联查询数据源（返回 DataFrame）

        用法:
            df = %osql 生产MySQL SELECT * FROM users LIMIT 10
            df = %osql 分析CK -l 50 SELECT count() FROM events
        """
        # 解析：第一个词是数据源名，后续是 SQL。先处理 -l 参数。
        parts = line.strip().split(None, 1)
        if not parts:
            print("❌ 用法: %osql <数据源名称> <SQL>")
            return

        name = parts[0]
        rest = parts[1] if len(parts) > 1 else ""

        # 解析 -l 参数（未指定时 limit=None，交给 _execute_osql 读系统配置默认值）
        limit = None
        query = rest
        limit_match = __import__('re').match(r'-l\s+(\d+)\s+(.*)', rest)
        if limit_match:
            limit = int(limit_match.group(1))
            query = limit_match.group(2)

        if not query.strip():
            print("❌ SQL 查询为空")
            return

        return self._execute_osql(name, query, limit)

    def _execute_osql(self, name: str, query: str, limit: int | None = None):
        """执行 osql 查询的公共逻辑"""
        try:
            ds = _find_datasource(name)
        except Exception as e:
            print(f"❌ 查找数据源失败: {e}")
            return

        if not ds:
            print(f"❌ 未找到数据源: {name}")
            return

        try:
            config = json.loads(ds.get("configJson", "{}"))
            sa_url = _build_sqlalchemy_url(config)
        except (json.JSONDecodeError, ValueError) as e:
            print(f"❌ 数据源配置错误: {e}")
            return

        db_type = _normalize_db_type(config)
        is_oracle_like = db_type in ("oracle", "dameng", "dm", "oceanbase-oracle")

        if not query:
            print("❌ SQL 查询为空")
            return

        # 未显式指定 -l 时，从后台系统配置读取默认返回行数上限（缺省 1000）；
        # 无论默认还是显式 -l，都钳制到硬上限，防止超大 LIMIT 打爆内核内存。
        limits = _get_osql_limits()
        if limit is None:
            limit = limits["default"]
        if limit is not None and limits["max"] and limit > limits["max"]:
            print(f"⚠️ -l {limit} 超过硬上限 {limits['max']}，已按 {limits['max']} 执行。")
            limit = limits["max"]

        # 自动追加行数上限（如果SQL中没有），并记录是否自动追加，用于触顶时提示截断。
        # Oracle 兼容方言（Oracle/达梦/OceanBase Oracle 模式）不支持 LIMIT，用 ROWNUM 外层包裹。
        auto_limited = False
        if limit:
            if is_oracle_like:
                has_row_limit = __import__('re').search(
                    r'\bROWNUM\b|\bFETCH\s+FIRST\b', query, __import__('re').IGNORECASE)
                if not has_row_limit:
                    query = f"SELECT * FROM ({query.rstrip(';').strip()}) WHERE ROWNUM <= {limit}"
                    auto_limited = True
            elif not __import__('re').search(r'\bLIMIT\b', query, __import__('re').IGNORECASE):
                query = f"{query.rstrip(';').strip()} LIMIT {limit}"
                auto_limited = True

        # 临时连接执行查询（不影响 %sql 的默认连接）
        print(f"🔍 查询数据源: {ds.get('name')} ({ds.get('type')})...")
        try:
            from sqlalchemy import create_engine, text
            engine = create_engine(sa_url)
            with engine.connect() as conn:
                df = pd.read_sql(text(query), conn)
            n = len(df)
            print(f"✓ 返回 {n} 行")
            # 触达行数上限：结果很可能被截断，明确提示，避免把不完整结果误当最终结果
            if limit and n >= limit:
                src = "默认上限" if auto_limited else "LIMIT"
                print(f"⚠️ 结果触达{src} {limit} 行，可能已被截断（实际数据可能更多）。"
                      f"如需完整结果，请加 -l 更大的值或调整 SQL 中的 LIMIT。")
            return df
        except Exception as e:
            print(f"❌ 查询失败: {e}")
            return


def load_ipython_extension(ipython):
    """注册 magic，由 %load_ext ontomind_magics 调用"""
    ipython.register_magics(OntoMindMagics)
    print(f"✓ OntoMind magics loaded")
    print(f"  MCP: {MCP_URL}")
    print(f"  Server API: {SERVER_API_URL}")
    print(f"  默认本体 ID: {DEFAULT_ONTOLOGY_ID}")
    print(f"  可用 magics: %%sparql, %ontomind_connect, %%osql, %osql")


# 自动注册：导入模块时自动注册 magic
try:
    from IPython import get_ipython
    ip = get_ipython()
    if ip is not None:
        load_ipython_extension(ip)
except Exception:
    pass  # 非 IPython 环境
