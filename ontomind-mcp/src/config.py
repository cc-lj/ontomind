"""
ontomind-mcp 配置
"""
from pydantic_settings import BaseSettings


class Settings(BaseSettings):
    host: str = "0.0.0.0"
    port: int = 8101
    server_api_url: str = "http://ontomind-server:17387/api/v1"
    polaris_api_url: str = "http://polaris:8181"
    # Polaris OAuth2 客户端凭据：root 主体现由 init-polaris.sh 的 admin-tool bootstrap 创建。
    # 密钥不硬编码进镜像，由 compose 经 MCP_POLARIS_CLIENT_SECRET 注入（默认空 → 未配置则认证失败）。
    polaris_realm: str = "POLARIS"
    polaris_client_id: str = "root"
    polaris_client_secret: str = ""
    database_url: str = "postgresql+asyncpg://ontomind:ontomind_prod_2026@postgres:5432/ontomind"
    # 数据库密码（compose 单独注入 MCP_DB_PASSWORD，不再拼进 database_url，避免密码含 @/:
    # 等特殊字符破坏 URL 解析）。未设时回退 database_url 内嵌密码。
    db_password: str = ""
    notebooks_dir: str = "/notebooks"
    sync_interval_minutes: int = 30
    # 全量同步最小间隔（秒）：ontomind-server 的 notifyRefresh 高频触发时，合并为一次扫描，
    # 避免"通知风暴"导致并发全量重扫（此前 16 分钟内触发 127 次 refresh）。
    min_refresh_interval_seconds: int = 30
    # 对 ontomind-server 的请求超时（秒）：扫 156 张表的 JDBC 数据源可能超过默认 30s，
    # 导致客户端提前断开（Broken pipe）。调大以覆盖大表数据源。
    server_request_timeout_seconds: int = 120
    context_cache_ttl: int = 60
    # MinIO 对象存储（Notebook 文件持久化）
    minio_endpoint: str = "minio:9000"
    minio_access_key: str = "minioadmin"
    minio_secret_key: str = "minioadmin"
    minio_secure: bool = False
    minio_bucket: str = "ontomind-files"
    notebook_prefix: str = "notebook"
    # Polaris 周期同步（去重：k8s 下仅 mcp-syncer 单副本开启，mcp server 多副本关闭，见 §12.1）
    polaris_sync_enabled: bool = True
    # 单数据源表数上限：超过则跳过 Polaris 自动同步（浏览走 ontomind-server 直连兜底）。
    # 根因：扁平 namespace 下建表时 Polaris 路径重叠检查列出同 namespace 全部同级实体，
    # 单次建表 O(N) 查询 + 全量同步 O(N²)，Oracle 8 万张表会把 PG 容器内存撑爆 OOM。
    # 设 0 表示不限制；默认 10000 允许常规企业库同步、挡住超大库。
    polaris_max_tables_per_datasource: int = 10000
    # Notebook 文件增量同步（交互式编辑回写 MinIO）
    notebook_sync_enabled: bool = True
    notebook_sync_interval_seconds: int = 5
    # 单文件删除同步：本地已删除的文件也同步删除 MinIO 对象
    notebook_sync_delete_enabled: bool = True
    # 登记到「非结构化数据管理」：把 notebook 文件登记为 FileUpload 记录
    notebook_register_enabled: bool = True

    model_config = {"env_prefix": "MCP_", "case_sensitive": False}


settings = Settings()
