"""
Catalog REST API — 前端 /mdp/catalog 页面 + Notebook 左侧面板使用
"""
import asyncio
import base64
import json

from fastapi import APIRouter, HTTPException, Query, Request
from loguru import logger

from src.services.server_client import server_client
from src.services.polaris_client import polaris_client, CATALOG_NAME
from src.services.polaris_sync import sync_service
from src.config import settings

router = APIRouter(prefix="/api/v1/mdp/catalog", tags=["catalog"])

# ---------------------------------------------------------------------------
# RBAC: ontomind platform role -> Polaris namespace visibility
# ---------------------------------------------------------------------------
# ADMIN    -> full access (all namespaces, write)
# OPERATOR -> datasource_* + files + ontologies namespaces, write
# VIEWER   -> all namespaces (read only)

ROLE_NAMESPACE_FILTER = {
    "ADMIN": "*",
    "OPERATOR": ["datasource_*", "files", "ontologies"],
    "VIEWER": "*",
}

WRITE_ROLES = {"ADMIN", "OPERATOR"}


def _decode_jwt_payload(token: str) -> dict:
    """Decode the JWT payload (without signature verification) to extract claims."""
    try:
        parts = token.split(".")
        if len(parts) != 3:
            return {}
        payload_b64 = parts[1]
        # Add padding if necessary
        payload_b64 += "=" * ((4 - len(payload_b64) % 4) % 4)
        decoded = base64.urlsafe_b64decode(payload_b64)
        return json.loads(decoded)
    except Exception:
        return {}


def _extract_role(request: Request) -> str:
    """Extract the ontomind platform role from the Authorization header JWT.

    Returns the role string (e.g. 'ADMIN', 'VIEWER'), defaulting to 'VIEWER'
    when no token / role can be extracted (safest fallback).
    """
    auth_header = request.headers.get("Authorization", "")
    if not auth_header.startswith("Bearer "):
        return "VIEWER"
    token = auth_header[len("Bearer "):]
    payload = _decode_jwt_payload(token)
    role = payload.get("role", payload.get("roles", ""))
    if isinstance(role, list):
        role = role[0] if role else ""
    role = str(role).upper().strip()
    if role not in ROLE_NAMESPACE_FILTER:
        logger.debug(f"Unknown role '{role}' from JWT, falling back to VIEWER")
        return "VIEWER"
    return role


def _namespace_allowed(namespace: str, role: str) -> bool:
    """Check whether a given role is allowed to see a namespace."""
    filter_rule = ROLE_NAMESPACE_FILTER.get(role, "*")
    if filter_rule == "*":
        return True
    for pattern in filter_rule:
        if pattern.endswith("_*"):
            if namespace.startswith(pattern[:-1]):
                return True
        elif namespace == pattern:
            return True
    return False


def _get_role(request: Request) -> str:
    """Cached role extraction — call once per request."""
    if not hasattr(request.state, "_rbac_role"):
        request.state._rbac_role = _extract_role(request)
    return request.state._rbac_role


async def _safe(coro, default):
    """安全执行协程，异常时返回默认值"""
    try:
        return await coro
    except Exception:
        return default


@router.get("/namespaces")
async def list_namespaces(request: Request):
    """所有 namespace + 资产计数（RBAC 过滤，并行加速）"""
    role = _get_role(request)
    try:
        # ---- Step 1: 并行获取 Polaris namespaces + Server datasources ----
        datasources, ns_list = await asyncio.gather(
            _safe(server_client.get_datasources(), []),
            _safe(polaris_client.list_namespaces(), []),
        )

        # Build datasource id → name mapping
        ds_names = {ds.get("id", ""): ds.get("name", ds.get("id", "")) for ds in datasources}

        # ---- Step 2: 并行获取所有 Polaris namespace 的表计数 ----
        ns_items = []
        for ns_item in ns_list:
            name = ns_item if isinstance(ns_item, str) else ns_item[0] if isinstance(ns_item, list) else str(ns_item)
            if _namespace_allowed(name, role):
                ns_items.append(name)

        async def _fetch_ns_count(name: str) -> dict:
            """并行获取单个 namespace 的表计数（Polaris + Server fallback）"""
            count = 0
            try:
                tables = await polaris_client.list_tables(name)
                count = len(tables)
            except Exception:
                pass
            # Fallback: 如果 Polaris 返回 0，尝试从 Server 直接查
            if count == 0 and name.startswith("datasource_"):
                try:
                    ds_id = name.replace("datasource_", "")
                    tables = await server_client.get_datasource_tables(ds_id)
                    count = len(tables)
                except Exception:
                    pass
            display = name
            if name.startswith("datasource_"):
                ds_id = name[len("datasource_"):]
                display = ds_names.get(ds_id, name)
            return {"name": name, "display": display, "type": _infer_ns_type(name), "asset_count": count}

        # 所有 namespace 的计数并行获取
        result = list(await asyncio.gather(*[_fetch_ns_count(n) for n in ns_items]))

        # ---- Step 3: 补充 Polaris 中没有的 datasource 命名空间 ----
        existing_names = {r["name"] for r in result}
        missing_ds = [
            ds for ds in datasources
            if _namespace_allowed(f"datasource_{ds.get('id', '')}", role)
            and f"datasource_{ds.get('id', '')}" not in existing_names
        ]

        # 已存在但计数为 0 的 datasource namespace，并行补全
        zero_count_items = [r for r in result if r["asset_count"] == 0 and r["name"].startswith("datasource_")]
        async def _fill_count(item: dict):
            ds_id = item["name"].replace("datasource_", "")
            try:
                tables = await server_client.get_datasource_tables(ds_id)
                item["asset_count"] = len(tables)
            except Exception:
                pass
            return item

        # 并行：补全新 datasource + 补全零计数
        async def _fetch_missing_ds(ds: dict) -> dict:
            ds_id = ds.get("id", "")
            count = 0
            try:
                tables = await server_client.get_datasource_tables(ds_id)
                count = len(tables)
            except Exception:
                pass
            return {"name": f"datasource_{ds_id}", "display": ds.get("name", ds_id),
                    "type": "datasource", "asset_count": count}

        fill_tasks = [_fill_count(item) for item in zero_count_items]
        missing_tasks = [_fetch_missing_ds(ds) for ds in missing_ds]
        all_fills = list(await asyncio.gather(*(fill_tasks + missing_tasks)))

        # 合并结果：补全计数已原地更新到 result，新 ns 追加
        for item in all_fills:
            if item["name"] in existing_names:
                continue  # fill_count 已在原对象上原地修改
            result.append(item)

        # ---- Step 4: 补充 files / knowledge_bases 等 fallback namespace ----
        for fb in _fallback_namespaces():
            if not _namespace_allowed(fb["name"], role):
                continue
            if any(r["name"] == fb["name"] for r in result):
                continue
            count = 0
            try:
                if fb["name"] == "files":
                    tenant_ids = set(["default"])
                    try:
                        completed = await server_client.get_all_completed_files()
                        if isinstance(completed, list):
                            for f in completed:
                                tid = f.get("tenantId", "default")
                                if tid and tid != "default":
                                    tenant_ids.add(tid)
                    except Exception:
                        pass
                    try:
                        folders = await server_client.get_folders()
                        if isinstance(folders, list):
                            for f in folders:
                                p = f.get("path", "")
                                if p:
                                    tenant_ids.add(p)
                    except Exception:
                        pass

                    async def _count_files(tid):
                        try:
                            return len(await server_client.get_files_by_tenant(tid))
                        except Exception:
                            return 0
                    counts = await asyncio.gather(*[_count_files(tid) for tid in tenant_ids])
                    count = sum(counts)
                elif fb["name"] == "knowledge_bases":
                    count = len(await server_client.get_knowledge_bases())
            except Exception:
                pass
            fb["asset_count"] = count
            result.append(fb)
        return {"data": result}
    except Exception as e:
        fallback = [ns for ns in _fallback_namespaces() if _namespace_allowed(ns["name"], role)]
        return {"data": fallback, "warning": str(e)}


@router.get("/{namespace}/tables")
async def list_tables(namespace: str, request: Request):
    """指定 namespace 下的表/资产列表（RBAC 过滤）"""
    role = _get_role(request)
    if not _namespace_allowed(namespace, role):
        return {"data": []}

    # 非结构化文件 → 混合策略获取全部文件（不限 status）
    if namespace == "files":
        try:
            folders = await server_client.get_folders()
            if not isinstance(folders, list):
                folders = []

            # 混合策略：all-completed 提取 tenantId + folders 路径
            tenant_ids = set(["default"])
            try:
                completed = await server_client.get_all_completed_files()
                if isinstance(completed, list):
                    for f in completed:
                        tid = f.get("tenantId", "default")
                        if tid and tid != "default":
                            tenant_ids.add(tid)
            except Exception:
                pass
            for f in folders:
                p = f.get("path", "")
                if p:
                    tenant_ids.add(p)

            async def _fetch(tid):
                try:
                    return (tid, await server_client.get_files_by_tenant(tid))
                except Exception:
                    return (tid, [])

            results = await asyncio.gather(*[_fetch(tid) for tid in tenant_ids])
            items = []
            for f in folders:
                items.append({"name": f.get("name", ""), "type": "FOLDER", "path": f.get("path", "")})
            seen_ids = set()
            for tid, files in results:
                folder_path = "/" if tid == "default" else tid
                for f in files:
                    fid = f.get("id", f.get("originalFilename", ""))
                    if fid and fid in seen_ids:
                        continue
                    if fid:
                        seen_ids.add(fid)
                    items.append({
                        "id": f.get("id", ""),  # file ID for download API
                        "name": f.get("originalFilename", f.get("filename", f.get("name", ""))),
                        "type": f.get("fileType", "FILE"),
                        "folder": folder_path,
                    })
            return {"data": items}
        except Exception:
            return {"data": []}

    # 本体模型 → 直接从 ontomind-server 获取
    if namespace == "ontologies":
        try:
            ont_list = await server_client.get_ontologies()
            items = [{"name": o.get("name", o.get("id", "")), "type": "ONTOLOGY"} for o in ont_list]
            return {"data": items}
        except Exception:
            return {"data": []}

    # 知识库 → 直接从 ontomind-server 获取
    if namespace == "knowledge_bases":
        try:
            kb_list = await server_client.get_knowledge_bases()
            items = [{"name": kb.get("name", kb.get("id", "")), "type": "KB"} for kb in kb_list]
            return {"data": items}
        except Exception:
            return {"data": []}

    # Try Polaris first, fallback to ontomind-server for datasources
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

    # Fallback: Polaris 无数据时从 Server 直接获取（仅表名，不做 PK/FK 富化）
    if not items and namespace.startswith("datasource_"):
        try:
            ds_id = namespace.replace("datasource_", "")
            backend_tables = await server_client.get_datasource_tables(ds_id)
            items = [{
                "name": t.get("tableName", t.get("name", "")),
                "type": "TABLE",
            } for t in backend_tables]
        except Exception:
            pass

    return {"data": items}


def _parse_pk_fk(props: dict):
    """从 properties 解析主外键（pk_relations / fk_relations，可能是 JSON 字符串或已反序列化的列表）"""
    try:
        pk_raw = props.get("pk_relations", "[]")
        primary_key = json.loads(pk_raw) if isinstance(pk_raw, str) else pk_raw
    except (json.JSONDecodeError, TypeError):
        primary_key = []
    try:
        fk_raw = props.get("fk_relations", "[]")
        foreign_keys = json.loads(fk_raw) if isinstance(fk_raw, str) else fk_raw
    except (json.JSONDecodeError, TypeError):
        foreign_keys = []
    return primary_key or [], foreign_keys or []


@router.get("/{namespace}/tables/{table_name}")
async def get_table_detail(namespace: str, table_name: str, request: Request, properties_only: bool = False):
    """表 Schema + 列级元数据 + 采样数据（RBAC 过滤）
    properties_only=true 时只返回 Polaris 业务属性，跳过 server 兜底列信息与预览，
    供统一元数据工作台的数据源表异步富集使用（避免 discoverTables + 大表预览拖慢）。"""
    role = _get_role(request)
    if not _namespace_allowed(namespace, role):
        raise HTTPException(status_code=403, detail="Access denied")

    # 非 datasource 类型的表详情：返回简单摘要
    if namespace in ("files", "ontologies", "knowledge_bases"):
        return {"data": {"table_name": table_name, "namespace": namespace,
                "columns": [{"name": "名称", "type": "string", "comment": table_name}],
                "properties": {"type": namespace}, "sample_data": []}}

    if properties_only:
        props = {}
        try:
            table = await polaris_client.get_table(namespace, table_name)
            props = table.get("properties", {}) or {}
        except Exception:
            pass
        primary_key, foreign_keys = _parse_pk_fk(props)
        return {"data": {"table_name": table_name, "namespace": namespace, "columns": [],
                "properties": props, "sample_data": [], "primary_key": primary_key,
                "foreign_keys": foreign_keys}}

    columns = []
    props = {}
    sample = []
    # Try Polaris first
    try:
        table = await polaris_client.get_table(namespace, table_name)
        metadata = table.get("metadata", {})
        schemas = metadata.get("schemas", [])
        fields = schemas[0].get("fields", []) if schemas else table.get("schema", {}).get("fields", [])
        columns = [{"name": f["name"], "type": f["type"], "comment": f.get("doc", ""),
                     "tags": f.get("metadata", {}).get("tags", [])} for f in fields]
        props = table.get("properties", {})
    except Exception:
        pass

    # Fallback: query ontomind-server directly
    if not columns and namespace.startswith("datasource_"):
        ds_id = namespace.replace("datasource_", "")
        try:
            tables = await server_client.get_datasource_tables(ds_id)
            for t in tables:
                if t.get("tableName", t.get("name", "")) == table_name:
                    raw_cols = t.get("columns", [])
                    columns = [{"name": c.get("name",""), "type": c.get("type",""),
                                "comment": c.get("comment",""), "tags": []} for c in raw_cols]
                    props = {"source_name": "", "schema": t.get("schema", "public"),
                             "pk_relations": json.dumps(t.get("primaryKey", [])),
                             "fk_relations": json.dumps(t.get("foreignKeys", []))}
                    break
        except Exception:
            pass

    # Parse primary_key / foreign_keys from Polaris properties or server fallback
    primary_key, foreign_keys = _parse_pk_fk(props)

    # Preview is best-effort
    if namespace.startswith("datasource_"):
        ds_id = namespace.replace("datasource_", "")
        schema_name = props.get("schema", "public")
        try:
            sample = await server_client.get_table_preview(ds_id, table_name, limit=10, schema=schema_name)
        except Exception:
            pass

    if not columns:
        raise HTTPException(status_code=404, detail=f"Table {table_name} not found")

    return {"data": {"table_name": table_name, "namespace": namespace, "columns": columns, "properties": props, "sample_data": sample, "primary_key": primary_key, "foreign_keys": foreign_keys}}


@router.get("/search")
async def search(q: str = Query(...), request: Request = None):
    """跨资产全文搜索（RBAC 过滤，datasource_* 命名空间附带显示名）"""
    role = _get_role(request) if request else "VIEWER"
    results = []
    ql = q.lower()

    # datasource id → 显示名（与 /namespaces 一致），同时用于兜底搜索数据源表
    datasources = await _safe(server_client.get_datasources(), [])
    ds_names = {ds.get("id", ""): ds.get("name", ds.get("id", "")) for ds in datasources}

    # ---- 结构化：Polaris/Iceberg 命名空间 + 表 ----
    seen_tables = set()
    try:
        for ns_item in await polaris_client.list_namespaces():
            name = ns_item if isinstance(ns_item, str) else ns_item[0] if isinstance(ns_item, list) else str(ns_item)
            if not _namespace_allowed(name, role):
                continue
            display = name
            if name.startswith("datasource_"):
                ds_id = name[len("datasource_"):]
                display = ds_names.get(ds_id, name)
            if ql in name.lower() or ql in display.lower():
                results.append({"type": "namespace", "name": name, "display": display})
            for tbl in await polaris_client.list_tables(name):
                tname = tbl.get("name", tbl) if isinstance(tbl, dict) else tbl
                if ql in str(tname).lower():
                    seen_tables.add((name, str(tname)))
                    results.append({"type": "table", "namespace": name, "name": tname, "display": display})
    except Exception:
        pass

    # ---- 结构化兜底：Polaris 未同步到表时，直接从 server 轻量摘要搜索数据源表 ----
    if not seen_tables:
        for ds in datasources:
            ds_id = ds.get("id", "")
            ds_name = ds.get("name", ds_id)
            ns = f"datasource_{ds_id}"
            if str(ds.get("type", "")).lower() != "jdbc":
                continue
            if not _namespace_allowed(ns, role):
                continue
            tables = await _safe(server_client.get_datasource_table_summaries(ds_id), [])
            for t in tables:
                tname = t.get("tableName") or t.get("name", "")
                if not tname:
                    continue
                schema = t.get("schema") or ""
                remarks = t.get("remarks") or ""
                qname = f"{schema}.{tname}" if schema else str(tname)
                if ql in str(tname).lower() or ql in qname.lower() or ql in str(remarks).lower():
                    results.append({
                        "type": "table",
                        "namespace": ns,
                        "name": tname,
                        "display": ds_name,
                        "schema": schema,
                    })

    # ---- 非结构化：文件夹 + 文件（存 MinIO，不在 Iceberg 目录里，需单独检索） ----
    if _namespace_allowed("files", role):
        try:
            folders = await _safe(server_client.get_folders(), [])
            if isinstance(folders, list):
                for fo in folders:
                    fname = fo.get("name", "")
                    if fname and ql in fname.lower():
                        results.append({
                            "type": "folder",
                            "name": fname,
                            "id": fo.get("id", ""),
                            "path": fo.get("path", ""),
                        })
        except Exception:
            pass
        try:
            files = await _safe(server_client.get_all_completed_files(), [])
            if isinstance(files, list):
                for f in files:
                    fname = f.get("originalFilename") or f.get("filename") or f.get("name") or f.get("id", "")
                    if ql in str(fname).lower():
                        results.append({
                            "type": "file",
                            "name": fname,
                            "id": f.get("id", ""),
                            "folder": f.get("tenantId", "default"),
                        })
        except Exception:
            pass
    return {"data": results[:20]}


@router.put("/{namespace}/tables/{table_name}/tags")
async def update_table_tags(namespace: str, table_name: str, body: dict, request: Request):
    """更新表/资产的标签和业务属性（仅 ADMIN 可写）"""
    role = _get_role(request)
    if role not in WRITE_ROLES:
        raise HTTPException(status_code=403, detail="Write access requires ADMIN role")
    if not _namespace_allowed(namespace, role):
        raise HTTPException(status_code=403, detail="Access denied")
    try:
        properties = {
            "tags": body.get("tags", []),
            "classification": body.get("classification", ""),
            "domain": body.get("domain", ""),
            "owner": body.get("owner", ""),
            "description": body.get("description", ""),
        }
        await polaris_client.update_table_properties(namespace, table_name, properties)
        return {"status": "ok"}
    except Exception as e:
        raise HTTPException(status_code=500, detail=str(e))


@router.get("/sync-status")
async def sync_status():
    """主动元数据发现状态"""
    return {"data": {
        "auto_discovery": True,
        "sync_interval_minutes": settings.sync_interval_minutes,
        "capabilities": [
            "table_schema", "column_metadata", "column_tags_auto_infer",
            "table_change_detection", "periodic_scan", "real_time_refresh"
        ]
    }}

@router.post("/refresh")
async def catalog_refresh():
    """手动触发立即重新扫描（所有登录用户均可触发）"""
    await sync_service.refresh()
    return {"status": "ok", "message": "sync triggered", "stats": sync_service._stats}


def _infer_ns_type(name: str) -> str:
    if name.startswith("datasource_"): return "datasource"
    if name in ("files", "ontologies", "notebooks", "knowledge_bases"): return name
    return "custom"


def _fallback_namespaces() -> list:
    return [
        {"name": "files", "display": "非结构化文件", "type": "files", "asset_count": 0},
        {"name": "knowledge_bases", "display": "知识库", "type": "knowledge_bases", "asset_count": 0},
    ]
