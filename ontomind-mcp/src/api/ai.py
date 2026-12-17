"""AI 编码助手 API — 问答 + 数据洞察 + 分析 + 代码生成"""
import os, asyncio, httpx, json, base64
from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel
from sqlalchemy import select
from src.services.server_client import server_client
from src.services.polaris_client import polaris_client
from src.storage.database import async_session, MdpModelConfig
from src.services.time_utils import now_cn

router = APIRouter(prefix="/api/v1/mdp", tags=["ai"])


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
    """判断模型是否 embedding：capabilities 含 embedding，或 name/modelId 含 embed。"""
    if "embedding" in _parse_model_capabilities(model.get("capabilities")):
        return True
    name = " ".join([
        str(model.get("name") or ""),
        str(model.get("modelId") or model.get("model_id") or ""),
    ]).lower()
    return "embed" in name


class ChatRequest(BaseModel):
    """AI 对话请求"""
    messages: list[dict]  # [{role: "user", content: "..."}]
    notebook_id: str = ""
    datasource_id: str = ""


@router.post("/chat")
async def chat(req: ChatRequest, request: Request):
    """通用 AI 对话：问答 / 数据洞察 / 分析 / 代码生成"""
    # 1. 聚合全平台元数据上下文
    context = await _build_context(req.datasource_id)

    # 2. 获取模型配置
    provider, model_config = await _get_model_config(req.notebook_id)
    api_url = (provider.get("apiUrl") or "").rstrip("/")
    api_key = provider.get("apiKey") or ""
    model_id = model_config.get("modelId", "")
    max_tokens = model_config.get("maxTokens", 65536)
    # 忽略 https 证书校验开关（自签名/私有证书场景）
    ignore_ssl_errors = bool(provider.get("ignoreSslErrors", False))

    if not api_url:
        raise HTTPException(status_code=500, detail="模型服务地址未配置，请在模型管理中完善提供商信息")
    if not model_id:
        raise HTTPException(status_code=500, detail="未选择 AI 模型，请在左上角下拉框中先完成模型选择")

    # 归一化：去掉 /responses 接口后缀，统一走 Chat Completions 协议
    if api_url.endswith("/responses"):
        api_url = api_url[:-len("/responses")]
    if api_url.endswith("/chat/completions"):
        chat_url = api_url
    elif api_url.endswith("/v1"):
        chat_url = f"{api_url}/chat/completions"
    else:
        chat_url = f"{api_url}/v1/chat/completions"

    # 3. 构建系统提示词
    system_prompt = (
        "你是 OntoMind 平台的 AI 数据分析助手。你连接了企业级数据目录，可以回答数据相关问题、"
        "提供数据洞察、进行数据分析和生成代码。\n\n"
        "## 能力范围\n"
        "1. **数据问答**: 回答关于数据结构、字段含义、数据概况等问题\n"
        "2. **数据洞察**: 根据 Schema 信息提供分析思路和洞察建议\n"
        "3. **数据分析**: 生成 Python/pandas 数据分析代码\n"
        "4. **代码生成**: 生成 SQL 查询、Python 数据处理代码、可视化代码\n\n"
        "## 规则\n"
        "- 引用真实存在的表名和列名（来自元数据上下文）\n"
        "- 生成代码时用 ```python 代码块包裹\n"
        "- 回答简洁专业，用中文\n"
        "- 如果用户问题超出元数据范围，诚实说明需要先接入数据"
    )

    messages = [
        {"role": "system", "content": system_prompt},
        {"role": "system", "content": f"## 当前平台元数据上下文\n{context}"},
    ] + req.messages

    # 4. 调用 LLM
    try:
        async with httpx.AsyncClient(timeout=120.0, verify=not ignore_ssl_errors) as client:
            resp = await client.post(
                chat_url,
                headers={"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"},
                json={"model": model_id, "max_tokens": max_tokens, "messages": messages}
            )
            resp.raise_for_status()
            result = resp.json()
            reply = result["choices"][0]["message"]["content"].strip()
        return {"data": {"reply": reply, "model": model_id, "code_blocks": _extract_code_blocks(reply)}}
    except httpx.HTTPError as e:
        raise HTTPException(status_code=502, detail=f"LLM 调用失败: {e}")


# ========================================================================
# 工具函数
# ========================================================================

async def _build_context(datasource_id: str = "") -> str:
    """从 Polaris + ontomind-server 聚合元数据上下文"""
    parts = []
    # 先获取数据源名称映射
    ds_names_map = {}
    try:
        for ds in await server_client.get_datasources():
            ds_names_map[ds.get("id", "")] = ds.get("name", ds.get("id", ""))
    except Exception:
        pass

    try:
        namespaces = await polaris_client.list_namespaces()
        ds_names = [n if isinstance(n, str) else n[0] if isinstance(n, list) else str(n) for n in namespaces]
        for ns in ds_names:
            if not ns.startswith("datasource_"):
                continue
            if datasource_id and f"datasource_{datasource_id}" != ns:
                continue
            # 用实际名称替换 UUID
            ds_id = ns.replace("datasource_", "")
            ds_display = ds_names_map.get(ds_id, ds_id)
            ctx = await _namespace_context(ns, ds_display)
            if ctx:
                parts.append(ctx)
    except Exception:
        pass

    # 本体
    try:
        onto = await server_client.get_ontologies()
        if onto:
            parts.append("## 可用本体\n" + "\n".join(
                f"- {o.get('name','?')}: {o.get('classCount','?')} 类" for o in onto[:3]))
    except Exception:
        pass

    ctx = "\n\n".join(parts) if parts else "暂无可用数据源"
    return ctx[:8000]


async def _namespace_context(ns: str, display_name: str = "") -> str:
    try:
        tables = await polaris_client.list_tables(ns)
        if not tables:
            return ""
        ds_label = display_name or ns.replace("datasource_", "")
        parts = [f"### 数据源: {ds_label}"]
        for tbl in tables[:8]:
            tname = tbl.get("name", tbl) if isinstance(tbl, dict) else str(tbl)
            try:
                table = await polaris_client.get_table(ns, tname)
                schemas = table.get("metadata", {}).get("schemas", [])
                fields = schemas[0].get("fields", []) if schemas else []
                cols_str = ", ".join(
                    f"{f['name']}({f['type']})" + (f"[{f.get('doc','')}]" if f.get('doc') else "")
                    for f in fields[:20]
                )
                parts.append(f"  {tname}: {len(fields)}列 → {cols_str}")
            except Exception:
                parts.append(f"  {tname}")
        return "\n".join(parts)
    except Exception:
        return ""


@router.post("/sync-code")
async def sync_code_to_notebook(body: dict):
    """将代码同步写入 .ipynb 文件（直接文件系统操作）"""
    import json as _json

    notebook_id = body.get("notebook_id", "")
    code = body.get("code", "")
    if not notebook_id or not code:
        raise HTTPException(status_code=400, detail="notebook_id and code required")

    async with async_session() as session:
        from src.storage.database import MdpNotebook
        result = await session.execute(select(MdpNotebook).where(MdpNotebook.id == notebook_id))
        nb = result.scalar_one_or_none()
        if not nb:
            raise HTTPException(status_code=404, detail="Notebook not found")

        from src.config import settings
        filepath = os.path.join(settings.notebooks_dir, nb.jupyter_path)

        try:
            # 读取当前 .ipynb 文件
            if os.path.isfile(filepath):
                with open(filepath, "r", encoding="utf-8") as f:
                    nb_json = _json.load(f)
            else:
                nb_json = {
                    "cells": [],
                    "metadata": {},
                    "nbformat": 4,
                    "nbformat_minor": 5,
                }

            # 追加新 cell
            nb_json.setdefault("cells", []).append({
                "cell_type": "code",
                "source": code.split("\n"),
                "metadata": {},
                "outputs": [],
            })

            # 确保父目录存在，递归设所有者 jovyan(1000:100)
            dirpath = os.path.dirname(filepath)
            os.makedirs(dirpath, exist_ok=True)
            # Walk up to ensure all parent dirs owned by 1000:100
            from src.config import settings as mcp_settings
            root = os.path.normpath(mcp_settings.notebooks_dir)
            p = os.path.normpath(dirpath)
            while p and p.startswith(root) and p != root:
                try:
                    st = os.stat(p)
                    if st.st_uid != 1000 or st.st_gid != 100:
                        os.chown(p, 1000, 100)
                except Exception:
                    pass
                parent = os.path.dirname(p)
                if parent == p:
                    break
                p = parent

            # 写回
            with open(filepath, "w", encoding="utf-8") as f:
                _json.dump(nb_json, f, ensure_ascii=False)
            try:
                os.chown(filepath, 1000, 100)
            except Exception:
                pass

            return {"status": "ok", "message": f"代码已写入 {nb.name}.ipynb"}
        except Exception as e:
            raise HTTPException(status_code=500, detail=f"写入失败: {e}")


def _extract_code_blocks(text: str) -> list[str]:
    """从 AI 回复中提取代码块"""
    import re
    blocks = []
    for match in re.finditer(r'```(?:python)?\s*\n(.*?)```', text, re.DOTALL):
        code = match.group(1).strip()
        if code:
            blocks.append(code)
    return blocks


async def _get_model_config(notebook_id: str):
    from sqlalchemy.dialects.postgresql import insert as pg_insert
    models = await server_client.get_models()
    if not models:
        raise HTTPException(status_code=500, detail="未配置 LLM 模型，请在左上角先完成模型选择")
    provider = None
    model_config = None
    for p in models:
        for m in (p.get("models") or []):
            if not _is_embedding_model(m) and m.get("modelId"):
                provider = p
                model_config = m
                break
        if provider is not None:
            break
    if provider is None or model_config is None:
        raise HTTPException(status_code=500, detail="未配置可用的对话模型，请在左上角先完成模型选择")
    if notebook_id:
        async with async_session() as session:
            result = await session.execute(
                select(MdpModelConfig).where(MdpModelConfig.notebook_id == notebook_id)
            )
            config = result.scalar_one_or_none()
            if config:
                for p in models:
                    if p.get("id") == config.provider_id:
                        provider = p
                        for m in (p.get("models") or []):
                            if m.get("modelId") == config.model_id:
                                model_config = m
                        break
            else:
                # 未选择模型时自动保存第一个可用模型为默认值
                try:
                    stmt = (
                        pg_insert(MdpModelConfig)
                        .values(
                            notebook_id=notebook_id,
                            provider_id=provider.get("id", ""),
                            model_id=model_config.get("modelId", ""),
                            updated_at=now_cn(),
                        )
                        .on_conflict_do_nothing()
                    )
                    await session.execute(stmt)
                    await session.commit()
                except Exception:
                    pass
    return provider, model_config
