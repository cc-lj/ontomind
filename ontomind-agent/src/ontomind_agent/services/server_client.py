"""
Java 后端 API 客户端
使用 httpx 异步调用 Java 后端服务的 REST API
"""
from typing import Any, Optional

import httpx
import json
from tenacity import retry, retry_if_exception_type, stop_after_attempt, wait_exponential

from src.ontomind_agent.config import Settings
from src.ontomind_agent.utils.logger import logger


class ServerApiClient:
    """Java 后端服务 API 客户端"""

    def __init__(self, config: Settings):
        self.config = config
        self.base_url = config.server_api_url.rstrip("/")
        self._client: Optional[httpx.AsyncClient] = None

    async def _get_client(self) -> httpx.AsyncClient:
        """获取 HTTP 客户端（延迟初始化）"""
        if self._client is None:
            self._client = httpx.AsyncClient(
                base_url=self.base_url,
                timeout=httpx.Timeout(self.config.http_timeout),
                headers={"Content-Type": "application/json"},
            )
        return self._client

    async def close(self):
        """关闭客户端"""
        if self._client:
            await self._client.aclose()
            self._client = None

    @retry(stop=stop_after_attempt(3), wait=wait_exponential(min=1, max=10),
           retry=retry_if_exception_type((httpx.RequestError,)))
    async def _request(self, method: str, path: str, silent: bool = False, **kwargs) -> dict:
        """通用请求方法，网络错误重试，HTTP 错误直接抛出。

        silent=True 时 HTTP 错误只记 debug：用于「先探测 A 再回退 B」的探测型请求
        （如按实例 ID 反查失败后改按本体 ID 反查），避免预期内 404 刷 ERROR 日志。
        """
        client = await self._get_client()
        url = f"{path}"
        logger.debug(f"API 请求: {method} {url}")
        try:
            response = await client.request(method, url, **kwargs)
            if response.status_code >= 400:
                log = logger.debug if silent else logger.error
                log(f"API 请求失败: {method} {url}, status={response.status_code}, body={response.text}")
                response.raise_for_status()
            return response.json()
        except httpx.HTTPStatusError:
            raise
        except httpx.RequestError as e:
            logger.error(f"API 网络错误: {method} {url}, error={e}")
            raise

    # ============================================================
    # 本体 CRUD
    # ============================================================

    async def create_object_type(self, ontology_id: str, data: dict) -> dict:
        """创建对象类型（类）"""
        return await self._request("POST", f"/ontologies/{ontology_id}/object-types", json=data)

    async def create_link_type(self, ontology_id: str, data: dict) -> dict:
        """创建链接类型（对象属性）"""
        return await self._request("POST", f"/ontologies/{ontology_id}/link-types", json=data)

    async def get_ontology(self, ontology_id: str) -> dict:
        """获取本体详情（已解包 Result.data）"""
        result = await self._request("GET", f"/ontologies/{ontology_id}", silent=True)
        return result.get("data", result) if isinstance(result, dict) else result

    async def get_tenant(self, tenant_id: str) -> dict:
        """获取租户详情（含 name），用于实例 ID → 「租户 / 实例名」展示"""
        result = await self._request("GET", f"/tenants/{tenant_id}", silent=True)
        return result.get("data", result) if isinstance(result, dict) else result

    async def get_ontologies(self, size: int = 1000) -> list[dict]:
        """获取本体列表（含 id/name），用于对外 API 把「本体名字」解析成本体 ID"""
        result = await self._request("GET", f"/ontologies?page=0&size={size}")
        data = result.get("data", result) if isinstance(result, dict) else result
        if isinstance(data, dict):
            content = data.get("content", [])
            return content if isinstance(content, list) else []
        return data if isinstance(data, list) else []

    async def get_ontology_instances(self, size: int = 10000) -> list[dict]:
        """获取已加载的本体实例列表（含 instanceName/tenantName/instanceId/graphUri）

        数据源与前端「本体智能体」页底部选择器一致（流水线任务，status=loaded），
        用于对外 API 把「实例名字」或「租户名 / 实例名」解析成实例 instanceId。
        """
        result = await self._request("GET", f"/instantiation/pipeline/tasks?size={size}")
        data = result.get("data", result) if isinstance(result, dict) else result
        if isinstance(data, dict):
            content = data.get("content", [])
            if not isinstance(content, list):
                return []
        else:
            content = data if isinstance(data, list) else []

        seen: set = set()
        instances: list[dict] = []
        for t in content:
            if t.get("status") != "loaded":
                continue
            iid = t.get("instanceId") or t.get("id")
            if not iid or iid in seen:
                continue
            seen.add(iid)
            instances.append({
                "id": iid,
                "name": t.get("instanceName"),
                "tenantName": t.get("tenantName"),
                "graphUri": t.get("instanceGraphUri"),
            })
        return instances

    async def get_ontology_schema(self, ontology_id: str) -> dict:
        """获取本体 Schema（用于 NL→SPARQL），并行请求 object-types 和 link-types 端点"""
        import asyncio

        schema: dict = {"classes": [], "objectProperties": [], "datatypeProperties": []}

        async def fetch_object_types():
            try:
                result = await self._request("GET", f"/ontologies/{ontology_id}/object-types")
                return result.get("data", result) if isinstance(result, dict) else result
            except Exception as e:
                logger.warning(f"获取 object-types 失败: {e}")
                return None

        async def fetch_link_types():
            try:
                result = await self._request("GET", f"/ontologies/{ontology_id}/link-types")
                return result.get("data", result) if isinstance(result, dict) else result
            except Exception as e:
                logger.warning(f"获取 link-types 失败: {e}")
                return None

        obj_types_raw, link_types_raw = await asyncio.gather(
            fetch_object_types(), fetch_link_types()
        )

        if obj_types_raw and isinstance(obj_types_raw, list):
            for ot in obj_types_raw:
                cls_entry = {
                    "name": ot.get("name", ot.get("label", "")),
                    "label": ot.get("label", ot.get("name", "")),
                    "description": ot.get("description", ""),
                    "iri": ot.get("iri", ""),
                }
                schema["classes"].append(cls_entry)
                props_json = ot.get("propertiesJson", "")
                if props_json and isinstance(props_json, str):
                    try:
                        props = json.loads(props_json)
                        if isinstance(props, list):
                            for p in props:
                                if isinstance(p, dict) and p.get("range", "").startswith("xsd:"):
                                    schema["datatypeProperties"].append({
                                        "name": p.get("name", p.get("label", "")),
                                        "label": p.get("label", p.get("name", "")),
                                        "iri": p.get("iri", ""),
                                        "domain": p.get("domain", ""),
                                        "range": p.get("range", ""),
                                        "description": p.get("description", ""),
                                    })
                    except (json.JSONDecodeError, TypeError):
                        pass

        if link_types_raw and isinstance(link_types_raw, list):
            for lt in link_types_raw:
                schema["objectProperties"].append({
                    "name": lt.get("name", lt.get("label", "")),
                    "label": lt.get("label", lt.get("name", "")),
                    "iri": lt.get("iri", ""),
                    "domain": lt.get("sourceType", lt.get("sourceObjectType", lt.get("domain", ""))),
                    "range": lt.get("targetType", lt.get("targetObjectType", lt.get("range", ""))),
                    "description": lt.get("description", ""),
                })

        logger.info(f"Schema 加载: {len(schema['classes'])} classes, {len(schema['objectProperties'])} obj props, {len(schema['datatypeProperties'])} data props")
        return schema

    async def get_model_provider(self, provider_id: str) -> dict:
        """获取模型供应商配置（API URL、API Key 等）"""
        result = await self._request("GET", f"/model-providers/{provider_id}")
        return result.get("data", result) if isinstance(result, dict) else result

    async def get_model_providers(self) -> list[dict]:
        """获取所有模型供应商（含 models/apiKey/status），用于对外 API 按 modelId 解析模型"""
        result = await self._request("GET", "/model-providers")
        data = result.get("data", result) if isinstance(result, dict) else result
        return data if isinstance(data, list) else []

    async def get_model_config(self, provider_id: str, model_id: str) -> dict | None:
        """获取指定模型配置（含 maxTokens 等），返回模型配置字典或 None"""
        try:
            result = await self._request("GET", f"/model-providers/{provider_id}/models")
            models = result.get("data", result) if isinstance(result, dict) else result
            if isinstance(models, list):
                for m in models:
                    if m.get("modelId") == model_id or m.get("model_id") == model_id:
                        return m
            return None
        except Exception as e:
            logger.warning(f"获取模型配置失败: provider={provider_id}, model={model_id}, error={e}")
            return None

    async def get_agent_chat_memory_config(self) -> dict:
        """获取本体智能体 chat 多轮对话记忆参数（含并发上限与单次执行超时）

        来自 Java 后端 /system-configs/agent/chat/memory（内部直连注入 OPERATOR），
        返回 camelCase dict（maxConcurrentChats / hermesTimeoutSeconds / maxTurns / …）；
        失败或不可达时返回空 dict，由调用方回退到硬编码默认值。
        """
        try:
            result = await self._request("GET", "/system-configs/agent/chat/memory")
            data = result.get("data", result) if isinstance(result, dict) else result
            return data if isinstance(data, dict) else {}
        except Exception as e:
            logger.warning(f"获取本体智能体记忆配置失败，使用默认值: {e}")
            return {}

    async def get_agent_dots_config(self) -> dict:
        """获取 Dots（主动值守/交互式建模）并发与多轮对话记忆参数。

        来自 Java 后端 /system-configs/agent/dots（内部直连注入 OPERATOR），
        返回 camelCase dict（maxConcurrentChats / hermesTimeoutSeconds / maxTurns / … / redisEpisodicTtlDays）；
        失败或不可达时返回空 dict，由调用方回退到硬编码默认值。
        """
        try:
            result = await self._request("GET", "/system-configs/agent/dots")
            data = result.get("data", result) if isinstance(result, dict) else result
            return data if isinstance(data, dict) else {}
        except Exception as e:
            logger.warning(f"获取 Dots 配置失败，使用默认值: {e}")
            return {}

    async def get_mcp_servers_enabled(self, username: Optional[str] = None, session_token: Optional[str] = None) -> list[dict]:
        """获取启用中的外部 MCP 服务（供 Hermes config 构建）；按转发用户做服务级 IAM 过滤。

        身份优先用服务端签发的会话 token（X-Ontomind-Session-Token，不可伪造）。调用方（hermes
        路由）对 JWT 用户与对外 API Token 用户都会先经后端铸币，因此正常路径总能带上；
        X-Ontomind-User 仅作兼容兜底，后端 CurrentSubject 不信该头（会解析为匿名 → 空清单）。
        """
        headers = {}
        if session_token:
            headers["X-Ontomind-Session-Token"] = session_token
        elif username:
            headers["X-Ontomind-User"] = username
        result = await self._request("GET", "/mcp/servers/enabled", headers=headers)
        data = result.get("data", result) if isinstance(result, dict) else result
        return data if isinstance(data, list) else []

    async def probe_mcp_server(self, server_id: str, username: Optional[str] = None, session_token: Optional[str] = None) -> dict:
        """通用探测外部 MCP 服务：工具清单 + 域工具空对象 discover 结果（供领域上下文注入）；按转发用户做工具级过滤。

        身份优先会话 token（JWT/API Token 两条路径均已由后端铸币），缺失才回退 X-Ontomind-User
        （与 get_mcp_servers_enabled 同口径；该头在 REST 侧不生效，仅兼容兜底）。
        """
        headers = {}
        if session_token:
            headers["X-Ontomind-Session-Token"] = session_token
        elif username:
            headers["X-Ontomind-User"] = username
        result = await self._request("POST", f"/mcp/servers/{server_id}/probe", headers=headers)
        return result.get("data", result) if isinstance(result, dict) else result

    # ============================================================
    # 对外服务 API Token 校验
    # ============================================================

    async def validate_api_token(self, token: str) -> Optional[dict]:
        """校验对外服务 API Token，返回 {valid, username, tokenId} 或 None（无效/不可达）

        经 Java 后端 /agent/api-tokens/validate 校验（SHA-256 哈希匹配），
        无效返回 401（HTTPStatusError），此处统一转 None，由调用方 fail-closed。
        """
        try:
            result = await self._request("POST", "/agent/api-tokens/validate", json={"token": token})
            data = result.get("data", result) if isinstance(result, dict) else result
            if isinstance(data, dict) and data.get("valid"):
                return data
            return None
        except httpx.HTTPStatusError:
            return None
        except httpx.RequestError as e:
            logger.warning(f"校验 API Token 时后端不可达: {e}")
            return None

    async def validate_notebook_api_token(self, token: str) -> Optional[dict]:
        """校验 notebook chat/git 对外服务 API Token（ontonb_），返回 {valid, username, tokenId} 或 None

        经 Java 后端 /notebook/api-tokens/validate 校验（scope=NOTEBOOK，与 ontoagent_ 隔离），
        无效/不可达统一转 None，由调用方 fail-closed。
        """
        try:
            result = await self._request("POST", "/notebook/api-tokens/validate", json={"token": token})
            data = result.get("data", result) if isinstance(result, dict) else result
            if isinstance(data, dict) and data.get("valid"):
                return data
            return None
        except httpx.HTTPStatusError:
            return None
        except httpx.RequestError as e:
            logger.warning(f"校验 Notebook API Token 时后端不可达: {e}")
            return None

    async def validate_jwt(self, jwt: str) -> Optional[dict]:
        """委托后端集中验签 JWT，返回 claims {sub, role, tenantId}；无效/不可达返回 None。

        agent 不再在本地持有 JWT_SECRET 验签（terminal 与 agent 同容器能经 /proc 读到该密钥自签
        任意用户 JWT），改由后端（唯一持有 JWT_SECRET 的地方）验签回传，彻底消除该伪造向量。
        """
        try:
            result = await self._request("POST", "/agent/validate-jwt", json={"token": jwt})
            data = result.get("data", result) if isinstance(result, dict) else result
            if isinstance(data, dict) and data.get("sub"):
                return data
            return None
        except Exception as e:
            logger.warning(f"后端 JWT 验签失败: {e}")
            return None

    async def mint_session_token(self, jwt: str, datasource_ids: Optional[list[str]] = None) -> Optional[tuple[str, Optional[str]]]:
        """用用户 JWT 经后端 /agent/session-token 换取短时会话 token。

        供 terminal/execute_code 直连平台 REST 时携带身份（服务端签发的不可伪造 token，
        替代可被 LLM 伪造的 X-Ontomind-User 头）。datasource_ids 非 None 时签发范围化 token（v2），
        服务端登记数据源白名单并返回 (token, scopeRef)——token 只携带不透明引用，白名单留在服务端，
        可撤销。返回 (token, scopeRef)；失败/不可达返回 None，由调用方回落 X-Ontomind-User。
        """
        try:
            payload = {}
            if datasource_ids is not None:
                payload["datasourceIds"] = list(datasource_ids)
            result = await self._request(
                "POST", "/agent/session-token",
                headers={"Authorization": f"Bearer {jwt}"},
                json=payload if payload else None,
            )
            data = result.get("data", result) if isinstance(result, dict) else result
            if isinstance(data, dict) and data.get("token"):
                return data["token"], data.get("scopeRef")
            return None
        except Exception as e:
            logger.warning(f"铸短时会话 token 失败（回落 X-Ontomind-User）: {e}")
            return None

    async def mint_session_token_from_api_token(self, api_token: str,
                                                datasource_ids: Optional[list[str]] = None) -> Optional[tuple[str, Optional[str]]]:
        """用对外 API Token（ontoagent_/ontonb_）经后端换取短时会话 token。

        供「API Token 鉴权、无 JWT」路径：agent 内部直连后端，后端校验 token 后按其绑定
        username 签发——这是 REST 侧能信任的身份来源，替代会被解析为匿名的 X-Ontomind-User。
        返回 (token, scopeRef)；失败/不可达返回 None。
        """
        try:
            payload = {"apiToken": api_token}
            if datasource_ids is not None:
                payload["datasourceIds"] = list(datasource_ids)
            result = await self._request(
                "POST", "/agent/session-token/from-api-token", json=payload)
            data = result.get("data", result) if isinstance(result, dict) else result
            if isinstance(data, dict) and data.get("token"):
                return data["token"], data.get("scopeRef")
            return None
        except Exception as e:
            logger.warning(f"API Token 换会话 token 失败（回落 X-Ontomind-User）: {e}")
            return None

    async def revoke_session_scope(self, scope_ref: str) -> None:
        """撤销会话数据源作用域（使已签发范围化 token 立即失效）。失败静默，不阻断会话收尾。"""
        if not scope_ref:
            return
        try:
            await self._request("POST", "/agent/session-token/revoke", json={"scopeRef": scope_ref})
        except Exception as e:
            logger.warning(f"撤销会话数据源作用域失败（非致命）: {e}")

    async def mint_service_token(self) -> Optional[str]:
        """换取固定服务主体会话 token（svc:internal-service → role-org-admin，供 A2A/自主 agent 用）。

        仅内部服务直连（无 X-Real-IP，由后端 InternalServiceAuthFilter 注入 internal-service/svc:）
        可换；返回 token 字符串；失败/不可达返回 None，由调用方回落匿名 fail-closed。
        """
        try:
            result = await self._request("POST", "/agent/session-token/service-token")
            data = result.get("data", result) if isinstance(result, dict) else result
            if isinstance(data, dict) and data.get("token"):
                return data["token"]
            return None
        except Exception as e:
            logger.warning(f"换取服务主体会话 token 失败（回落匿名）: {e}")
            return None

    # ============================================================
    # 会话历史回写
    # ============================================================

    async def sync_chat_session_messages(self, session_id: str, username: str, messages: list[dict]) -> bool:
        """把一轮问答回写到 Java 后端 chat-sessions（按 clientId 幂等）。

        仅当 session_id 恰好是平台 chat-session 的 id（对外 API 调用方用创建会话返回的
        id 作为 session_id）时才会落库；平台前端用的是 agent 侧 hermes 会话 id，
        后端查不到同名会话会静默跳过（synced=false），不影响前端既有落库逻辑。
        """
        from urllib.parse import quote

        result = await self._request(
            "POST", f"/chat-sessions/{quote(session_id, safe='')}/messages/sync",
            json={"username": username, "messages": messages},
        )
        data = result.get("data", result) if isinstance(result, dict) else result
        return bool(data.get("synced")) if isinstance(data, dict) else False

    # ============================================================
    # 虚拟表 & 数据源
    # ============================================================

    async def get_virtual_tables(self, ontology_id: str) -> list:
        """获取虚拟表列表"""
        result = await self._request("GET", f"/ontologies/{ontology_id}/virtual-tables")
        return result if isinstance(result, list) else result.get("data", [])

    async def get_datasources(self, username: Optional[str] = None, session_token: Optional[str] = None) -> list:
        """获取数据源列表（按当前主体做租户级 READ 过滤；密码由后端脱敏）。

        身份优先会话 token（不可伪造），缺失回退 X-Ontomind-User；都缺省时由后端按匿名 fail-closed。
        """
        headers = {}
        if session_token:
            headers["X-Ontomind-Session-Token"] = session_token
        elif username:
            headers["X-Ontomind-User"] = username
        result = await self._request("GET", "/datasources", headers=headers)
        return result if isinstance(result, list) else result.get("data", [])

    async def get_datasource_tables(self, datasource_id: str) -> list:
        """获取数据源下的表"""
        result = await self._request("GET", f"/datasources/{datasource_id}/tables")
        return result if isinstance(result, list) else result.get("data", [])

    # ============================================================
    # 任务 & 查询
    # ============================================================

    async def update_build_task_progress(self, task_id: str, progress: dict):
        """更新构建任务进度"""
        await self._request("PUT", f"/build-tasks/{task_id}/progress", json=progress)

    async def execute_sparql(self, query: str, instance_id: str = None, ontology_id: str = None) -> dict:
        """执行 SPARQL 查询（优先使用 instanceId，兼容 ontologyId）"""
        target_id = instance_id or ontology_id
        if not target_id:
            raise ValueError("instance_id 或 ontology_id 必须提供")
        return await self._request("POST", f"/ontologies/{target_id}/sparql", json={"query": query})

    async def verify_sparql(self, sparql: str, instance_id: str = None, ontology_id: str = None) -> dict:
        """NeSyS 符号验证 SPARQL，返回错误列表和 TBox 上下文"""
        target_id = instance_id or ontology_id
        if not target_id:
            raise ValueError("instance_id 或 ontology_id 必须提供")
        return await self._request("POST", f"/ontologies/{target_id}/verify-sparql", json={"sparql": sparql})

    async def probe_schema(self, instance_id: str = None, ontology_id: str = None) -> dict:
        """探测 TDB2 本体实例中的实际类和属性 IRI（优先使用 instanceId）"""
        target_id = instance_id or ontology_id
        if not target_id:
            raise ValueError("instance_id 或 ontology_id 必须提供")
        return await self._request("GET", f"/ontologies/{target_id}/probe-schema")

    async def get_object_property_graph(self, instance_id: str = None, ontology_id: str = None) -> dict:
        """获取本体对象属性拓扑图（类节点 + 对象属性边 + 标识属性共享组）"""
        target_id = instance_id or ontology_id
        if not target_id:
            raise ValueError("instance_id 或 ontology_id 必须提供")
        return await self._request("GET", f"/ontologies/{target_id}/object-property-graph")

    async def get_instance(self, instance_id: str) -> dict:
        """获取本体实例详情（含 name/ontologyId/graphUri/tenantId）"""
        result = await self._request("GET", f"/instances/{instance_id}", silent=True)
        return result.get("data", result) if isinstance(result, dict) else result

    async def post_decision(self, data: dict) -> dict:
        """上报决策（决策审计 + PROV-O 溯源）。调用方应 fire-and-forget 并自行吞掉异常。"""
        return await self._request("POST", "/decisions", json=data)

    async def execute_gremlin(self, query: str) -> dict:
        """执行 Gremlin 查询"""
        return await self._request("POST", "/graph/gremlin", json={"query": query})

    # ============================================================
    # 知识更新
    # ============================================================

    async def apply_ttl_snippet(
        self,
        ttl_snippet: str = None,
        facts: list[dict] = None,
        mode: str = "validate",
        instance_id: str = None,
        ontology_id: str = None,
    ) -> dict:
        """应用知识更新（TTL 片段或结构化事实）到知识图谱。

        Args:
            ttl_snippet: TTL 格式的三元组片段
            facts: 结构化事实列表 [{"subjectIri", "predicateIri", "objectValue", "objectType", "subjectClassIri"}]
            mode: "validate"（仅校验）或 "apply"（校验+写入）
            instance_id: 本体实例 ID（优先）
            ontology_id: 本体 ID（兼容）

        Returns:
            {"mode", "validation": {"passed", "errors", "warnings"}, "applied": bool, "tripleCount": int}
        """
        target_id = instance_id or ontology_id
        if not target_id:
            raise ValueError("instance_id 或 ontology_id 必须提供")
        body = {"mode": mode}
        if ttl_snippet:
            body["ttlSnippet"] = ttl_snippet
        if facts:
            body["facts"] = facts
        return await self._request("POST", f"/ontologies/{target_id}/apply-update", json=body)

    async def register_generated_file(self, filename: str, file_size: int,
                                      storage_path: str, tenant_id: str) -> dict:
        """登记 Agent 生成的文件（已上传到对象存储），使其出现在「非结构化数据管理」。

        Args:
            filename:     原始文件名（含扩展名）
            file_size:    文件大小（字节）
            storage_path: MinIO 对象键（如 agent-chat/{username}/{sessionId}/xxx.html）
            tenant_id:    目录导航路径（如 /agent-chat/{username}/{sessionId}）
        """
        result = await self._request("POST", "/file-uploads/register", json={
            "originalFilename": filename,
            "fileSize": file_size,
            "storageType": "MINIO",
            "storagePath": storage_path,
            "tenantId": tenant_id,
        })
        return result.get("data", result) if isinstance(result, dict) else result

    async def delete_registered_files_by_prefix(self, storage_path_prefix: str) -> int:
        """按存储路径前缀删除「非结构化数据管理」中的登记记录（仅删 DB 记录，不删物理对象）。

        Args:
            storage_path_prefix: MinIO 对象键前缀（如 agent-skills/{skill_name}/）

        Returns:
            删除的记录数
        """
        result = await self._request("DELETE", "/file-uploads/by-storage-prefix",
                                     params={"prefix": storage_path_prefix})
        data = result.get("data", result) if isinstance(result, dict) else result
        return int(data) if isinstance(data, (int, str)) else 0

    async def delete_folder_by_path(self, path: str) -> None:
        """按路径删除「非结构化数据管理」中的文件夹记录（幂等）。

        Args:
            path: 文件夹完整路径（如 /agent-skills/{skill_name}）
        """
        await self._request("DELETE", "/folders/by-path", params={"path": path})

    # ============================================================
    # 日程（定时任务）对外服务代理
    # ============================================================

    async def list_schedules(self, username: str) -> list[dict]:
        """列出指定用户的日程任务"""
        result = await self._request("GET", "/agent-schedules", params={"username": username})
        data = result.get("data", result) if isinstance(result, dict) else result
        return data if isinstance(data, list) else []

    async def create_schedule(self, username: str, data: dict) -> dict:
        """创建日程任务"""
        result = await self._request("POST", "/agent-schedules",
                                     params={"username": username}, json=data)
        return result.get("data", result) if isinstance(result, dict) else result

    async def update_schedule(self, schedule_id: str, data: dict) -> dict:
        """更新日程任务"""
        result = await self._request("PUT", f"/agent-schedules/{schedule_id}", json=data)
        return result.get("data", result) if isinstance(result, dict) else result

    async def delete_schedule(self, schedule_id: str) -> None:
        """删除日程任务"""
        await self._request("DELETE", f"/agent-schedules/{schedule_id}")

    async def run_schedule(self, schedule_id: str) -> None:
        """立即触发一次日程任务执行（结果异步推送 webhook）"""
        await self._request("POST", f"/agent-schedules/{schedule_id}/run")

    async def delete_schedules(self, username: str, ids: list[str]) -> None:
        """批量删除指定用户的日程任务（按用户名隔离，级联清理输出会话）"""
        await self._request("POST", "/agent-schedules/batch-delete",
                            params={"username": username}, json={"ids": ids})

    async def get_schedule_messages(self, username: str, schedule_id: str) -> list[dict]:
        """获取日程任务专有输出窗口的执行对话（执行指令 + 执行结果，按时间升序）"""
        result = await self._request("GET", f"/agent-schedules/{schedule_id}/messages",
                                     params={"username": username})
        data = result.get("data", result) if isinstance(result, dict) else result
        return data if isinstance(data, list) else []
