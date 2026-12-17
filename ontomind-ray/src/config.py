"""
ontomind-ray 配置
"""
from pydantic_settings import BaseSettings


class Settings(BaseSettings):
    host: str = "0.0.0.0"
    port: int = 8102
    ray_api_url: str = "http://ontomind-notebook:8265"
    # notebook papermill 执行器地址（execute_job 真正 POST /execute 的目标；compose 下为
    # ontomind-notebook:8899，k8s 下由 configMap 覆盖为 notebook:8899）
    notebook_executor_url: str = "http://ontomind-notebook:8899"
    mcp_api_url: str = "http://ontomind-mcp:8101/api/v1/mdp"
    database_url: str = "postgresql+asyncpg://ontomind:ontomind_prod_2026@postgres:5432/ontomind"
    # 数据库密码（compose 单独注入 RAY_DB_PASSWORD，不再拼进 database_url，避免密码含 @/:
    # 等特殊字符破坏 URL 解析）。未设时回退 database_url 内嵌密码。
    db_password: str = ""
    # 执行时下载 notebook 的本地暂存目录（与 executor 共享同一卷）
    notebooks_dir: str = "/notebooks"
    # MinIO 对象存储（Notebook 文件读取）
    minio_endpoint: str = "minio:9000"
    minio_access_key: str = "minioadmin"
    minio_secret_key: str = "minioadmin"
    minio_secure: bool = False
    minio_bucket: str = "ontomind-files"
    notebook_prefix: str = "notebook"
    # 是否运行 APScheduler 定时调度器（k8s 多副本时仅 scheduler 单副本 pod 置 true，
    # CRUD 副本置 false，避免同一 cron 被多副本重复触发）
    scheduler_enabled: bool = True
    # scheduler pod 周期性从 DB 重载定时任务的间隔（CRUD 改动经 DB 收敛，无需跨 pod 通信）
    scheduler_resync_seconds: int = 30

    model_config = {"env_prefix": "RAY_", "case_sensitive": False}


settings = Settings()
