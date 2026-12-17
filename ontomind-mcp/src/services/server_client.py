"""
ontomind-server REST API 客户端 — 封装对现有 ontomind-server 的只读 API 调用
"""
import contextvars
import time
from contextlib import asynccontextmanager

import httpx
from typing import Any
from src.config import settings


# 调用方身份透传（按请求生效）：ontomind-server 的 IAM checkRead 对「内部服务未转发身份」
# fail-closed 为匿名，不带身份的 /datasources 会被 403 拒绝（目录页因此看不到数据源）。
# 由 main.py 的 HTTP 中间件从入站请求头写入，后台任务无请求上下文时为空 dict。
_forward_headers: contextvars.ContextVar[dict[str, str]] = contextvars.ContextVar(
    "ontomind_forward_headers", default={}
)


def set_forward_headers(headers: dict[str, str]):
    """设置本次请求要透传给 ontomind-server 的身份头，返回可用于 reset 的 token。"""
    return _forward_headers.set(headers or {})


def reset_forward_headers(token) -> None:
    _forward_headers.reset(token)


class ServerClient:
    """封装 ontomind-server 已有的 REST API（只读调用）"""

    def __init__(self):
        self.base = settings.server_api_url.rstrip("/")
        # 超时从 30s 调大到可配置值：扫 156 张表的 JDBC 数据源可能超过 30s，
        # 客户端提前断开会让服务端写响应时触发 Broken pipe。
        self.client = httpx.AsyncClient(timeout=settings.server_request_timeout_seconds)
        # 后台任务（Polaris 同步）没有终端用户：缓存服务主体会话 token，避免
        # IAM 对「内部服务未转发身份」fail-closed 为匿名导致同步 403。
        self._service_token = ""
        self._service_token_expires = 0.0

    async def _get_service_token(self) -> str:
        """签发/复用固定服务主体会话 token（内部直连由 InternalServiceAuthFilter 放行签发）。"""
        now = time.monotonic()
        if self._service_token and now < self._service_token_expires:
            return self._service_token
        token = ""
        try:
            # 直接走 httpx，不经 _request（避免递归套用转发的身份头）
            resp = await self.client.post(f"{self.base}/agent/session-token/service-token", json={})
            resp.raise_for_status()
            payload = resp.json()
            token = (payload.get("data", payload) or {}).get("token", "")
        except Exception:
            token = ""
        if token:
            self._service_token = token
            # token TTL 2h，提前 20 分钟刷新
            self._service_token_expires = now + 6000
        return token

    @asynccontextmanager
    async def service_identity(self):
        """以固定服务主体身份执行后台同步（无终端用户上下文时）。"""
        token = await self._get_service_token()
        var = set_forward_headers(
            {"X-Ontomind-Session-Token": token} if token else {}
        )
        try:
            yield
        finally:
            reset_forward_headers(var)

    async def get(self, path: str) -> Any:
        url = f"{self.base}{path}"
        resp = await self.client.get(url, headers=_forward_headers.get() or None)
        resp.raise_for_status()
        data = resp.json()
        return data.get("data", data)

    async def _request(self, method: str, path: str, **kwargs) -> Any:
        """通用请求方法：非 GET 也走同一套鉴权/错误处理，返回 data 字段"""
        url = f"{self.base}{path}"
        # 合并调用方身份头（显式传入的 headers 优先）
        forwarded = _forward_headers.get()
        if forwarded:
            kwargs["headers"] = {**forwarded, **(kwargs.get("headers") or {})}
        resp = await self.client.request(method, url, **kwargs)
        resp.raise_for_status()
        data = resp.json()
        return data.get("data", data)

    async def register_file(
        self, filename: str, file_size: int, storage_path: str, tenant_id: str
    ) -> Any:
        """登记已上传到 MinIO 的对象为 FileUpload 记录，使其出现在「非结构化数据管理」。

        幂等：server 按 storagePath 去重。调用方应自行吞掉异常（登记失败不影响主流程）。
        """
        return await self._request("POST", "/file-uploads/register", json={
            "originalFilename": filename,
            "fileSize": file_size,
            "storageType": "MINIO",
            "storagePath": storage_path,
            "tenantId": tenant_id,
        })

    async def delete_registered_files_by_prefix(self, storage_path_prefix: str) -> int:
        """按存储路径前缀删除 FileUpload 登记记录（仅删 DB 记录，不删物理对象）。"""
        result = await self._request(
            "DELETE", "/file-uploads/by-storage-prefix",
            params={"prefix": storage_path_prefix},
        )
        return int(result) if isinstance(result, (int, str)) else 0

    async def delete_folder_by_path(self, path: str) -> None:
        """按路径删除「非结构化数据管理」中的文件夹占位记录（幂等）。

        Args:
            path: 文件夹完整路径（如 /notebook/{username}/{safe_name}）
        """
        await self._request("DELETE", "/folders/by-path", params={"path": path})

    async def get_datasources(self) -> list:
        return await self.get("/datasources")

    async def get_datasource_tables(self, ds_id: str) -> list:
        return await self.get(f"/datasources/{ds_id}/tables")

    async def get_datasource_table_summaries(self, ds_id: str) -> list:
        """轻量表摘要（表名/列数/主外键/注释，不含列定义），供跨库搜索，避免整库物化列。"""
        return await self.get(f"/datasources/{ds_id}/tables/summary-all")

    async def get_table_preview(self, ds_id: str, table_name: str, limit: int = 10, schema: str = "public") -> list:
        # 后端 /data 接口只认 page/size/count，不认 limit；显式 size=limit + count=false，
        # 避免误拉默认 1000 行并额外跑一次 COUNT(*) 全表扫描。
        result = await self.get(f"/datasources/{ds_id}/tables/{table_name}/data?page=0&size={limit}&count=false&schema={schema}")
        if isinstance(result, dict):
            rows = result.get("rows", result.get("data", result))
            return rows[:limit] if isinstance(rows, list) else []
        return result[:limit] if isinstance(result, list) else []

    async def get_files(self) -> list:
        return await self.get("/file-uploads")

    async def get_all_completed_files(self) -> list:
        """Get all completed files across ALL folders (not just root/default tenant)."""
        return await self.get("/file-uploads/all-completed")

    async def get_files_by_tenant(self, tenant_id: str) -> list:
        """Get files for a specific tenant/folder path (returns ALL statuses, not just COMPLETED)."""
        from urllib.parse import quote
        encoded = quote(tenant_id, safe="")
        return await self.get(f"/file-uploads?tenantId={encoded}")

    async def get_folders(self) -> list:
        return await self.get("/folders")

    async def get_ontologies(self) -> list:
        return await self.get("/ontologies")

    async def get_ontology_detail(self, ont_id: str) -> dict:
        return await self.get(f"/ontologies/{ont_id}")

    async def get_knowledge_bases(self) -> list:
        return await self.get("/knowledge-bases")

    async def get_models(self) -> list:
        return await self.get("/model-providers")

    async def get_domain_relationships(self, domain_id: str = None) -> dict | list:
        """Get domain multi-table relationship context for code generation.
        If domain_id is provided, returns detailed notebook-context (tables + columns + PK + relationships).
        If domain_id is omitted, returns list of domain summaries (for domain discovery)."""
        if domain_id:
            return await self.get(f"/table-relationships/domains/{domain_id}/notebook-context")
        return await self.get("/table-relationships/domains/summary?tenantId=default")

    async def close(self):
        await self.client.aclose()


server_client = ServerClient()
