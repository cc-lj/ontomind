"""
Apache Polaris REST API 客户端 — OAuth2 认证 + Iceberg REST Catalog + Management API
"""
import httpx
from typing import Any
from loguru import logger
from src.config import settings
from src.services.minio_client import ensure_bucket_named

REALM = settings.polaris_realm
CLIENT_ID = settings.polaris_client_id
CLIENT_SECRET = settings.polaris_client_secret
CATALOG_NAME = "ontomind"
# Polaris 元数据桶（catalog default-base-location 指向它）；此前缺失导致所有建表 NoSuchBucketException
WAREHOUSE_BUCKET = "warehouse"


class PolarisClient:
    """封装 Polaris Iceberg REST Catalog API (OAuth2 认证)"""

    def __init__(self):
        self.base = settings.polaris_api_url.rstrip("/").replace("/api/catalog/v1", "")
        self.client = httpx.AsyncClient(timeout=30.0)
        self._token: str | None = None
        self._catalog_ready = False
        self._warehouse_ready = False

    # ---- Auth ----
    async def _ensure_token(self):
        if self._token:
            return
        resp = await self.client.post(
            f"{self.base}/api/catalog/v1/oauth/tokens",
            headers={"Polaris-Realm": REALM},
            data={
                "grant_type": "client_credentials",
                "client_id": CLIENT_ID,
                "client_secret": CLIENT_SECRET,
                "scope": "PRINCIPAL_ROLE:ALL"
            }
        )
        resp.raise_for_status()
        self._token = resp.json()["access_token"]
        logger.info("Polaris: OAuth2 token acquired")

    def _auth_headers(self) -> dict:
        return {"Authorization": f"Bearer {self._token}", "Polaris-Realm": REALM}

    async def _request(self, method: str, path: str, **kwargs) -> httpx.Response:
        await self._ensure_token()
        resp = await self.client.request(method, path, headers=self._auth_headers(), **kwargs)
        if resp.status_code == 401:
            self._token = None
            await self._ensure_token()
            resp = await self.client.request(method, path, headers=self._auth_headers(), **kwargs)
        return resp

    # ---- Catalog Management ----
    async def ensure_catalog(self):
        self._ensure_warehouse_bucket()
        if self._catalog_ready:
            return
        await self._ensure_token()

        # Check if catalog exists
        resp = await self._request("GET", f"{self.base}/api/management/v1/catalogs/{CATALOG_NAME}")
        if resp.status_code == 200:
            self._catalog_ready = True
            logger.info(f"Polaris: catalog '{CATALOG_NAME}' already exists")
            return

        # Create catalog with S3 storage (MinIO, no STS)
        payload = {
            "name": CATALOG_NAME,
            "type": "INTERNAL",
            "properties": {"default-base-location": f"s3://{WAREHOUSE_BUCKET}"},
            "storageConfigInfo": {
                "storageType": "S3",
                "allowedLocations": [f"s3://{WAREHOUSE_BUCKET}"],
                "stsUnavailable": True,
                "region": "us-east-1",
                "endpoint": "http://minio:9000",
                "pathStyleAccess": True
            }
        }
        resp = await self._request("POST", f"{self.base}/api/management/v1/catalogs", json=payload)
        if resp.status_code in (200, 201, 409):
            self._catalog_ready = True
            logger.info(f"Polaris: catalog '{CATALOG_NAME}' created")

    def _ensure_warehouse_bucket(self) -> None:
        """确保 Polaris 元数据 S3 桶存在（幂等，进程内只尝试一次；失败下轮建表时重试）。

        根因修复：catalog 的 default-base-location 指向 s3://warehouse，但此前没有任何地方创建该桶，
        导致所有数据源建 Iceberg 表时 MinIO 返回 NoSuchBucketException(404) 全部失败。
        """
        if self._warehouse_ready:
            return
        if ensure_bucket_named(WAREHOUSE_BUCKET):
            self._warehouse_ready = True
            logger.info(f"Polaris: 元数据桶 '{WAREHOUSE_BUCKET}' 就绪")

    def _ns_url(self, namespace: str) -> str:
        return f"{self.base}/api/catalog/v1/{CATALOG_NAME}/namespaces/{namespace}"

    # ---- Namespace ----
    async def list_namespaces(self) -> list:
        await self.ensure_catalog()
        resp = await self._request("GET", f"{self.base}/api/catalog/v1/{CATALOG_NAME}/namespaces")
        if resp.status_code == 404:
            return []
        resp.raise_for_status()
        data = resp.json()
        return data.get("namespaces", data if isinstance(data, list) else [])

    async def namespace_exists(self, namespace: str) -> bool:
        resp = await self._request("GET", self._ns_url(namespace))
        return resp.status_code == 200

    async def create_namespace(self, namespace: str):
        await self.ensure_catalog()
        if await self.namespace_exists(namespace):
            return
        resp = await self._request("POST",
            f"{self.base}/api/catalog/v1/{CATALOG_NAME}/namespaces",
            json={"namespace": [namespace]}
        )
        if resp.status_code not in (200, 201, 409):
            resp.raise_for_status()

    # ---- Table ----
    async def list_tables(self, namespace: str) -> list:
        await self.ensure_catalog()
        resp = await self._request("GET", f"{self._ns_url(namespace)}/tables")
        if resp.status_code == 404:
            return []
        resp.raise_for_status()
        return resp.json().get("identifiers", [])

    async def get_table(self, namespace: str, table_name: str) -> dict:
        resp = await self._request("GET", f"{self._ns_url(namespace)}/tables/{table_name}")
        resp.raise_for_status()
        return resp.json()

    async def create_table(self, namespace: str, table_name: str, columns: list, properties: dict = None):
        await self.ensure_catalog()
        await self.create_namespace(namespace)
        # Normalize column types to Iceberg-compatible types
        normalized_columns = []
        seen_names = set()
        field_id = 0
        for col in columns:
            name = col.get("name", col.get("columnName", ""))
            # Iceberg schema 不允许同名字段；部分 JDBC 驱动/视图会把同一列在元数据里返回两次
            # （测量表 time_00..time_23 等），按名称去重，否则建表被 Polaris 400 拒绝。
            if name in seen_names:
                logger.warning(
                    f"Polaris create_table: 跳过重复列 '{name}' in {namespace}.{table_name}"
                )
                continue
            seen_names.add(name)
            col_type = str(col.get("type", col.get("dataType", "string"))).upper()
            # Map common SQL types to Iceberg types (Iceberg requires lowercase)
            type_map = {
                "INT": "int", "INT4": "int", "INTEGER": "int", "SERIAL": "int",
                "BIGINT": "long", "INT8": "long", "BIGSERIAL": "long",
                "SMALLINT": "int", "TINYINT": "int",
                "NUMERIC": "decimal(38,9)", "DECIMAL": "decimal(38,9)",
                "FLOAT4": "float", "FLOAT8": "double", "REAL": "float",
                "FLOAT": "float", "DOUBLE": "double",
                "BOOL": "boolean", "BOOLEAN": "boolean",
                "VARCHAR": "string", "CHAR": "string", "CHARACTER": "string",
                "STRING": "string",
                "TEXT": "string", "LONGTEXT": "string", "MEDIUMTEXT": "string",
                "CLOB": "string", "NTEXT": "string", "NVARCHAR": "string",
                "NCHAR": "string", "TINYTEXT": "string",
                "TIMESTAMP": "timestamptz", "TIMESTAMPTZ": "timestamptz",
                "DATETIME": "timestamptz", "DATETIME2": "timestamptz",
                "SMALLDATETIME": "timestamptz",
                "DATE": "date", "TIME": "time",
                "JSON": "string", "JSONB": "string", "UUID": "string",
                "BYTEA": "binary", "BINARY": "binary", "VARBINARY": "binary",
                "BLOB": "binary", "IMAGE": "binary",
                "BIT": "boolean", "MONEY": "decimal(38,9)",
                "SMALLMONEY": "decimal(38,9)",
                "ENUM": "string", "SET": "string",
                "XML": "string",
                "INTERVAL": "string",
                # MySQL / PG specific
                "YEAR": "int", "MEDIUMINT": "int",
                "TINYINT UNSIGNED": "int", "SMALLINT UNSIGNED": "int",
                "INT UNSIGNED": "long", "BIGINT UNSIGNED": "string",
                "LINESTRING": "string", "GEOMETRY": "string",
                "GEOGRAPHY": "string", "POINT": "string",
                "POLYGON": "string",
                "INET": "string", "CIDR": "string", "MACADDR": "string",
                "TSVECTOR": "string", "TSQUERY": "string",
                "ARRAY": "string", "HSTORE": "string",
                "ROWVERSION": "string", "UNIQUEIDENTIFIER": "string",
                "HIERARCHYID": "string", "SQL_VARIANT": "string",
            }
            # Handle parameterized types like "NUMERIC(10,2)" or "VARCHAR(255)"
            import re
            base = re.sub(r'\(.*\)', '', col_type).strip().upper()
            mapped_type = type_map.get(base)
            if mapped_type:
                col_type = mapped_type
            else:
                # Unknown type → fallback to string with warning
                logger.warning(
                    f"Unknown column type '{col_type}' for {namespace}.{table_name}.{col.get('name', '?')}, "
                    f"falling back to 'string'"
                )
                col_type = "string"
            field_id += 1
            normalized_columns.append({
                "id": field_id,
                "name": name,
                "type": col_type,
                "required": False,
                "doc": col.get("comment", col.get("remarks", "")),
                "metadata": {"tags": col.get("tags", [])}
            })

        payload = {
            "name": table_name,
            "schema": {"type": "struct", "fields": normalized_columns},
            "properties": properties or {}
        }
        resp = await self._request("POST", f"{self._ns_url(namespace)}/tables", json=payload)
        if resp.status_code == 409:  # Already exists, update properties
            await self.update_table_properties(namespace, table_name, properties or {})
        elif resp.status_code >= 400:
            # Log the full error body for debugging
            resp_body = ""
            try:
                resp_body = resp.text[:500]
            except Exception:
                pass
            # 附加列类型签名：定位建表 400 时被 Polaris 拒的具体列类型
            raw_sig = ", ".join(f"{c.get('name', '?')}:{c.get('type', '?')}" for c in columns)
            mapped_sig = ", ".join(f"{c['name']}:{c['type']}" for c in normalized_columns)
            logger.error(
                f"Polaris create_table failed: {namespace}.{table_name} "
                f"HTTP {resp.status_code}: {resp_body} | "
                f"raw=[{raw_sig}] | mapped=[{mapped_sig}]"
            )
            resp.raise_for_status()
        else:
            resp.raise_for_status()

    # ---- Table Properties Update ----
    async def update_table_properties(self, namespace: str, table_name: str, properties: dict):
        """Update table-level properties (tags, classification, domain, owner, description).

        Uses the Iceberg REST Catalog commit-table endpoint to patch metadata
        without affecting the table schema or snapshots.
        """
        await self.ensure_catalog()
        # Only persist non-empty values so empty strings don't wipe existing metadata
        clean = {k: v for k, v in properties.items() if v}
        payload = {"properties": clean}
        resp = await self._request(
            "POST",
            f"{self._ns_url(namespace)}/tables/{table_name}",
            json=payload,
        )
        resp.raise_for_status()

    async def drop_table(self, namespace: str, table_name: str):
        resp = await self._request("DELETE", f"{self._ns_url(namespace)}/tables/{table_name}")
        if resp.status_code not in (200, 204, 404):
            resp.raise_for_status()

    # ---- Model ----
    async def create_model(self, namespace: str, model_name: str, properties: dict = None):
        await self.ensure_catalog()
        await self.create_namespace(namespace)
        payload = {"name": model_name, "properties": properties or {}}
        resp = await self._request("POST", f"{self._ns_url(namespace)}/models", json=payload)
        resp.raise_for_status()

    async def close(self):
        await self.client.aclose()


polaris_client = PolarisClient()
