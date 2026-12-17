"""Jena 数据客户端 — 通过 HTTP 访问 Java 后端 Jena TDB2"""
import time
from typing import Any, Optional

import httpx
from tenacity import retry, retry_if_exception_type, stop_after_attempt, wait_exponential

from ..utils.logger import get_logger

logger = get_logger(__name__)

# Schema 探测缓存（TTL 60 秒）
_probe_cache: dict[str, tuple[float, dict]] = {}
_PROBE_CACHE_TTL = 60.0


class JenaClient:
    """访问 Java 后端 Jena TDB2 数据的 HTTP 客户端"""

    def __init__(self, base_url: str):
        self.base_url = base_url.rstrip("/")
        self._client: Optional[httpx.AsyncClient] = None

    async def _get_client(self) -> httpx.AsyncClient:
        if self._client is None:
            self._client = httpx.AsyncClient(
                base_url=self.base_url,
                timeout=httpx.Timeout(120.0),
                headers={"Content-Type": "application/json"},
            )
        return self._client

    @retry(
        stop=stop_after_attempt(3),
        wait=wait_exponential(min=1, max=10),
        retry=retry_if_exception_type((httpx.RequestError,)),
    )
    async def _request(self, method: str, path: str, **kwargs) -> dict:
        client = await self._get_client()
        url = f"{path}"
        logger.debug(f"Jena 请求: {method} {url}")
        response = await client.request(method, url, **kwargs)
        if response.status_code >= 400:
            logger.error(f"Jena 请求失败: {method} {url}, status={response.status_code}")
            response.raise_for_status()
        return response.json() if response.text else {}

    async def multi_kb_sparql(self, instance_ids: list[str], query: str) -> dict:
        """跨多本体实例联合 SPARQL 查询"""
        return await self._request(
            "POST",
            "/multi-kb/sparql",
            json={"instanceIds": instance_ids, "query": query},
        )

    async def multi_kb_probe_schema(self, instance_ids: list[str]) -> dict:
        """多实例 Schema 探测（合并去重，标注来源），带 TTL 缓存"""
        cache_key = ",".join(sorted(instance_ids))
        entry = _probe_cache.get(cache_key)
        if entry and time.time() - entry[0] < _PROBE_CACHE_TTL:
            logger.debug(f"命中 Schema 探测缓存: {cache_key}")
            return entry[1]

        result = await self._request(
            "POST",
            "/multi-kb/probe-schema",
            json={"instanceIds": instance_ids},
        )
        _probe_cache[cache_key] = (time.time(), result)
        # 清理过期条目
        now = time.time()
        expired = [k for k, v in _probe_cache.items() if now - v[0] > _PROBE_CACHE_TTL * 5]
        for k in expired:
            del _probe_cache[k]
        return result

    async def get_kb_rdf_data(self, instance_id: str, format: str = "turtle") -> str:
        """获取单个实例的 RDF 数据"""
        client = await self._get_client()
        response = await client.get(
            "/multi-kb/rdf-data",
            params={"instanceId": instance_id, "format": format},
        )
        if response.status_code >= 400:
            response.raise_for_status()
        return response.text

    async def list_instantiated_kbs(self) -> list[dict]:
        """获取所有本体实例列表（租户+实例版本）"""
        result = await self._request(
            "GET",
            "/instances",
        )
        data = result.get("data", result) if isinstance(result, dict) else result
        return data if isinstance(data, list) else []

    async def get_instance(self, instance_id: str) -> dict:
        """获取本体实例详情（含 graphUri, tenantId）"""
        result = await self._request("GET", f"/instances/{instance_id}")
        return result.get("data", result) if isinstance(result, dict) else result

    async def apply_update(
        self,
        instance_id: str,
        facts: list[dict] | None = None,
        ttl_snippet: str | None = None,
        mode: str = "validate",
    ) -> dict:
        """应用知识更新（结构化事实或 TTL 片段）到知识图谱。

        Args:
            instance_id: 本体实例 ID（或本体 ID）
            facts: 结构化事实列表 [{"subjectIri", "predicateIri", "objectValue", "objectType", "subjectClassIri"}]
            ttl_snippet: TTL 片段（与 facts 二选一）
            mode: "validate"（仅校验）或 "apply"（校验+写入）

        Returns:
            后端 Result 包装：{"code", "message", "data": {"mode", "validation", "applied", "tripleCount", "graphUri"}}
        """
        body = {"mode": mode}
        if ttl_snippet:
            body["ttlSnippet"] = ttl_snippet
        if facts:
            body["facts"] = facts
        return await self._request("POST", f"/ontologies/{instance_id}/apply-update", json=body)

    async def post_decision(self, data: dict) -> dict:
        """上报决策（决策审计 + PROV-O 溯源）。调用方应 fire-and-forget 并自行吞掉异常。"""
        return await self._request("POST", "/decisions", json=data)

    async def list_vector_kbs(self) -> list[dict]:
        """获取向量知识库列表（RAG KB）"""
        result = await self._request(
            "GET",
            "/multi-kb/kb-list/vector",
        )
        data = result.get("data", result) if isinstance(result, dict) else result
        return data if isinstance(data, list) else []

    async def list_graph_kbs(self) -> list[dict]:
        """获取图知识库列表（Graph KB）"""
        result = await self._request(
            "GET",
            "/multi-kb/kb-list/graph",
        )
        data = result.get("data", result) if isinstance(result, dict) else result
        return data if isinstance(data, list) else []

    async def list_ontology_kbs(self) -> list[dict]:
        """获取本体知识库列表（按租户+实例）"""
        result = await self._request(
            "GET",
            "/multi-kb/kb-list/ontology",
        )
        data = result.get("data", result) if isinstance(result, dict) else result
        return data if isinstance(data, list) else []

    async def probe_graph_schema(self, kb_id: str) -> dict:
        """探测单个图知识库的完整 Schema（标签、属性、关系、样本数据）。"""
        return await self._request(
            "GET",
            f"/knowledge-bases/{kb_id}/schema",
        )

    async def execute_graph_query(self, kb_id: str, query: str, language: str = "cypher") -> dict:
        """执行图知识库查询（Cypher/Gremlin 等图查询语言）。"""
        return await self._request(
            "POST",
            f"/knowledge-bases/{kb_id}/query",
            json={"query": query, "language": language},
        )

    async def search_vector_kb(self, kb_id: str, query: str, top_k: int = 5) -> dict:
        """向量知识库语义搜索。"""
        return await self._request(
            "POST",
            f"/knowledge-bases/{kb_id}/search",
            json={"query": query, "topK": top_k},
        )

    async def close(self):
        if self._client:
            await self._client.aclose()
            self._client = None


_jena_client: Optional[JenaClient] = None


def get_jena_client() -> JenaClient:
    """获取全局 JenaClient 实例"""
    global _jena_client
    if _jena_client is None:
        from ..config import get_settings
        _jena_client = JenaClient(get_settings().server_api_url)
    return _jena_client
