"""Jena 数据客户端 — 通过 HTTP 访问 Java 后端 Jena TDB2"""
from typing import Any, Optional

import httpx
from tenacity import retry, retry_if_exception_type, stop_after_attempt, wait_exponential

from ..utils.logger import get_logger

logger = get_logger(__name__)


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
        """多实例 Schema 探测（合并去重，标注来源）"""
        return await self._request(
            "POST",
            "/multi-kb/probe-schema",
            json={"instanceIds": instance_ids},
        )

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

    async def list_vector_kbs(self) -> list[dict]:
        """获取向量库列表（RAG 知识库，category=rag）"""
        result = await self._request("GET", "/knowledge-bases", params={"category": "rag"})
        data = result.get("data", result) if isinstance(result, dict) else result
        return data if isinstance(data, list) else []

    async def list_graph_kbs(self) -> list[dict]:
        """获取图库列表（知识图谱库，category=graph）"""
        result = await self._request("GET", "/knowledge-bases", params={"category": "graph"})
        data = result.get("data", result) if isinstance(result, dict) else result
        return data if isinstance(data, list) else []

    async def list_ontology_kbs(self) -> list[dict]:
        """获取本体实例列表（兼容旧接口）"""
        result = await self._request("GET", "/instances")
        data = result.get("data", result) if isinstance(result, dict) else result
        return data if isinstance(data, list) else []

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
