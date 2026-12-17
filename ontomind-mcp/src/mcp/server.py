"""
ontomind-mcp MCP Server — 6 个工具定义，聚合全平台上下文
"""
import asyncio
import functools
from urllib.parse import quote
try:
    from mcp.server.fastmcp import FastMCP, Context   # mcp 1.x
except ImportError:
    from fastmcp import FastMCP, Context              # mcp 2.x / standalone fastmcp
from src.services.server_client import (
    reset_forward_headers,
    server_client,
    set_forward_headers,
)
from src.services.polaris_client import polaris_client

mcp = FastMCP("ontomind-mcp")

# 透传给 ontomind-server 的身份头（网关 / Hermes 每轮转发的用户身份或会话 token）
_FORWARD_IDENTITY_HEADERS = ("Authorization", "X-Ontomind-Session-Token", "X-Ontomind-User")


def _identity_headers(ctx) -> dict[str, str]:
    """从 MCP 请求上下文取调用方身份头。取不到（stdio / 调用方未带）返回空。"""
    try:
        request = ctx.request_context.request
        headers = getattr(request, "headers", None) or {}
    except Exception:
        return {}
    return {name: headers[name] for name in _FORWARD_IDENTITY_HEADERS if headers.get(name)}


def _with_forwarded_identity(fn):
    """工具执行期间把调用方身份透传给 ontomind-server。

    REST 侧 IAM 的 checkRead 对「内部服务未转发身份」fail-closed 为匿名，不带身份调
    /datasources 会 403（目录类工具因此看不到数据源）。用 MCP 请求上下文而不是 HTTP
    中间件：streamable HTTP 的会话任务跨请求复用，中间件里设的 ContextVar 会把建连那一轮
    的身份带到后续轮次（跨用户串身份）。ctx 由 FastMCP 按注解注入，不进入工具入参 schema。
    """
    @functools.wraps(fn)
    async def wrapper(*args, **kwargs):
        ctx = kwargs.pop("ctx", None)
        if ctx is None and args and hasattr(args[0], "request_context"):
            ctx, args = args[0], args[1:]
        token = set_forward_headers(_identity_headers(ctx))
        try:
            return await fn(ctx, *args, **kwargs)
        finally:
            reset_forward_headers(token)
    return wrapper


@mcp.tool()
@_with_forwarded_identity
async def catalog_list_namespaces(ctx: Context) -> list:
    """列出所有命名空间（数据源/文件/本体/知识库分类）"""
    namespaces = []

    # 1. 从 Polaris 获取命名空间
    try:
        ns_list = await polaris_client.list_namespaces()
        for ns_item in ns_list:
            name = ns_item if isinstance(ns_item, str) else ns_item[0] if isinstance(ns_item, list) else str(ns_item)
            namespaces.append({"name": name, "type": _infer_ns_type(name)})
    except Exception:
        pass

    # 2. 从 ontomind-server 直接补充 datasource 命名空间
    #    (当 Polaris 不可用或同步尚未执行时，仍可发现数据源)
    try:
        for ds in await server_client.get_datasources():
            ds_id = ds.get("id", "")
            ds_name = ds.get("name", ds_id)
            ns_name = f"datasource_{ds_id}"
            if any(ns["name"] == ns_name for ns in namespaces):
                continue
            namespaces.append({"name": ns_name, "type": "datasource", "display": ds_name})
    except Exception:
        pass

    # 3. 补充固定的非 datasource 命名空间
    for fb in _fallback_namespaces():
        if any(ns["name"] == fb["name"] for ns in namespaces):
            continue
        namespaces.append(fb)

    # 4. 如果 Polaris 失败且没有任何数据，返回纯 fallback
    if not namespaces:
        return _fallback_namespaces()

    return namespaces


@mcp.tool()
@_with_forwarded_identity
async def catalog_list_tables(ctx: Context, namespace: str) -> list:
    """列出指定命名空间下的所有表/资产"""
    # 1. 本体模型 → 直接从 ontomind-server 获取
    if namespace == "ontologies":
        try:
            ont_list = await server_client.get_ontologies()
            return [{"name": o.get("name", o.get("id", "")), "type": "ONTOLOGY"} for o in ont_list]
        except Exception:
            return []

    # 2. 知识库 → 直接从 ontomind-server 获取
    if namespace == "knowledge_bases":
        try:
            kb_list = await server_client.get_knowledge_bases()
            return [{"name": kb.get("name", kb.get("id", "")), "type": "KB"} for kb in kb_list]
        except Exception:
            return []

    # 3. 数据源等 → 先尝试 Polaris，失败则回退到 server
    items = []
    try:
        tables = await polaris_client.list_tables(namespace)
        for tbl in tables:
            if isinstance(tbl, dict):
                items.append({"name": tbl.get("name", ""), "type": tbl.get("type", "TABLE")})
            else:
                items.append({"name": str(tbl), "type": "TABLE"})
    except Exception:
        pass

    # 4. Polaris 无结果时，对 datasource_* 命名空间回退到 ontomind-server
    if not items and namespace.startswith("datasource_"):
        try:
            ds_id = namespace.replace("datasource_", "")
            tables = await server_client.get_datasource_tables(ds_id)
            items = [{"name": t.get("tableName", t.get("name", "")), "type": "TABLE"} for t in tables]
        except Exception:
            pass

    return items


@mcp.tool()
@_with_forwarded_identity
async def catalog_get_table_schema(ctx: Context, namespace: str, table_name: str) -> dict:
    """获取表的完整 Schema（列名+类型+注释）+ 采样数据"""
    columns = []
    props = {}
    sample = []

    if namespace in ("ontologies", "knowledge_bases"):
        return {"table_name": table_name, "namespace": namespace,
                "columns": [{"name": "名称", "type": "string", "comment": table_name}],
                "properties": {"type": namespace}, "sample_data": []}

    # 1. 先尝试 Polaris
    try:
        table = await polaris_client.get_table(namespace, table_name)
        metadata = table.get("metadata", {})
        schemas = metadata.get("schemas", [])
        fields = schemas[0].get("fields", []) if schemas else table.get("schema", {}).get("fields", [])
        columns = [{"name": f["name"], "type": f["type"], "comment": f.get("doc", "")} for f in fields]
        props = table.get("properties", {})
    except Exception:
        pass

    # 2. Polaris 无结果时，对 datasource_* 命名空间回退到 ontomind-server
    if not columns and namespace.startswith("datasource_"):
        ds_id = namespace.replace("datasource_", "")
        try:
            tables = await server_client.get_datasource_tables(ds_id)
            for t in tables:
                if t.get("tableName", t.get("name", "")) == table_name:
                    raw_cols = t.get("columns", [])
                    columns = [{"name": c.get("name", ""), "type": c.get("type", ""),
                                "comment": c.get("comment", "")} for c in raw_cols]
                    props = {"source_name": "", "schema": t.get("schema", "public")}
                    break
        except Exception:
            pass

    # 3. 采样数据（仅 datasource_* 类型）
    if namespace.startswith("datasource_"):
        ds_id = namespace.replace("datasource_", "")
        schema_name = props.get("schema", "public")
        try:
            sample = await server_client.get_table_preview(ds_id, table_name, limit=10, schema=schema_name)
        except Exception:
            pass

    if not columns:
        return {"table_name": table_name, "namespace": namespace, "columns": [], "error": "table not found"}

    return {
        "table_name": table_name,
        "namespace": namespace,
        "columns": columns,
        "properties": props,
        "sample_data": sample
    }


@mcp.tool()
@_with_forwarded_identity
async def catalog_get_ontology_context(ctx: Context, ontology_id: str = None) -> dict:
    """获取本体语义上下文（类/属性/规则摘要），用于 AI 生成 SPARQL 时的 Schema 约束"""
    try:
        if ontology_id:
            ont = await server_client.get_ontology_detail(ontology_id)
            return _extract_ontology_context(ont)
        ontologies = await server_client.get_ontologies()
        return {"count": len(ontologies), "ontologies": [{"id": o.get("id"), "name": o.get("name")} for o in ontologies[:10]]}
    except Exception as e:
        return {"error": str(e)}


@mcp.tool()
@_with_forwarded_identity
async def catalog_get_table_relationships(ctx: Context, domain_id: str = None) -> dict | list:
    """获取领域多表关系语义上下文，辅助 LLM 生成 SQL JOIN / Python merge 等跨表代码。

用法：
- 不传 domain_id → 返回所有领域摘要列表（id + name + tableCount + relationshipCount），供 LLM 发现可用领域
- 传入 domain_id → 返回完整 notebook-context：表结构（列名+类型+PK）、表关系（from/to列+JOIN类型+基数）、LLM 友好的 Markdown 文本

这是 chat 自助发现多表关系的核心工具。LLM 应先获取表 Schema，再调用此工具查找包含该表的领域关系。"""
    if domain_id:
        result = await server_client.get_domain_relationships(domain_id)
        if isinstance(result, dict):
            return result
        return {"error": "domain not found"}
    else:
        summaries = await server_client.get_domain_relationships()
        if isinstance(summaries, list):
            return [{"id": s.get("id"), "name": s.get("name"),
                     "tableCount": s.get("tableCount"), "relationshipCount": s.get("relationshipCount")}
                    for s in summaries]
        return []


@mcp.tool()
@_with_forwarded_identity
async def catalog_search(ctx: Context, query: str) -> list:
    """跨所有资产类型全文搜索"""
    results = []
    try:
        for ns_item in await polaris_client.list_namespaces():
            name = ns_item if isinstance(ns_item, str) else ns_item[0] if isinstance(ns_item, list) else str(ns_item)
            if query.lower() in name.lower():
                results.append({"type": "namespace", "name": name})
            try:
                for tbl in await polaris_client.list_tables(name):
                    tname = tbl.get("name", tbl) if isinstance(tbl, dict) else tbl
                    if query.lower() in str(tname).lower():
                        results.append({"type": "table", "namespace": name, "name": tname})
            except Exception:
                pass
    except Exception:
        pass

    return results[:30]


def _infer_ns_type(name: str) -> str:
    if name.startswith("datasource_"): return "datasource"
    if name in ("files", "ontologies", "notebooks", "knowledge_bases"): return name
    return "custom"


def _extract_ontology_context(ont: dict) -> dict:
    return {
        "id": ont.get("id"),
        "name": ont.get("name"),
        "class_count": ont.get("classCount", 0),
        "description": ont.get("description", "")
    }


def _fallback_namespaces() -> list:
    return [
        {"name": "files", "type": "files"},
        {"name": "ontologies", "type": "ontologies"},
        {"name": "knowledge_bases", "type": "knowledge_bases"},
    ]
