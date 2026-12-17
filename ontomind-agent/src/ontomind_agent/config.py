"""
OntoMind Agent 配置模块
使用 Pydantic Settings 管理所有服务配置
"""
import os
from functools import lru_cache

from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """服务配置类，支持从环境变量和 .env 文件读取"""

    # 数据库连接
    database_url: str = "postgresql://ontomind:ontomind123@localhost:5432/ontomind"

    # Redis 连接
    redis_url: str = "redis://localhost:6379/0"
    # Redis 密码（compose 单独注入 REDIS_PASSWORD，不再拼进 redis_url，避免密码含 @/: 等
    # 特殊字符破坏 URL 解析）。未设时回退 redis_url 内嵌密码，兼容旧式 redis://:pass@host。
    redis_password: str = ""
    # k8s 主从 + Sentinel：设了 sentinels + master_name 则走 Sentinel.master_for 主从自动发现，
    # 没设退回 redis_url（单机 compose 行为不变）。见 docs/DEPLOY.md §2。
    redis_sentinels: str = ""            # 逗号分隔 "host:port,host:port"
    redis_master_name: str = ""          # Sentinel 监控的主名（如 ontomind-master）

    # 环境标识
    environment: str = "development"

    # Java 后端服务地址
    server_api_url: str = "http://localhost:17387/api/v1"

    # HugeGraph 图数据库地址（暂未启用，使用 Jena TDB2 + Pellet 进行语义推理）
    # hugegraph_url: str = "http://localhost:8080"

    # Milvus 向量数据库地址
    milvus_url: str = "http://localhost:19530"

    # DeepSeek API 密钥（用于本体抽取和推理）
    deepseek_api_key: str = ""

    # Qwen API 密钥（用于自然语言查询）
    qwen_api_key: str = ""

    # 内部直连鉴权旁路：无 X-Real-IP 的内部直连请求（Java 后端 → agent）免 JWT，与 Java InternalServiceAuthFilter 对齐
    internal_auth_bypass: bool = True

    # 日志级别
    log_level: str = "INFO"

    # LLM 模型配置
    deepseek_model: str = "deepseek/deepseek-chat"
    deepseek_reasoner_model: str = "deepseek/deepseek-reasoner"
    qwen_model: str = "qwen/qwen-turbo"

    # 请求超时（秒）
    http_timeout: int = 60

    # Agent 配置
    max_retry_count: int = 3

    # Hermes 智能体单次对话/技能执行超时（秒）已下沉到平台「系统配置参数」
    # （tm_system_config: agent.chat.hermes-timeout-seconds / agent.dots.hermes-timeout-seconds），
    # 运行时由 routes/hermes.py 的 _resolve_agent_memory_config(scope) 按 scope 桶读取
    # （watch/modeling → agent.dots.*，其余 → agent.chat.*），60s 缓存，读取失败回退硬编码默认
    # 3600（60 分钟，见 hermes.py 的 _HERMES_TIMEOUT_DEFAULT 与 hermes_pool.py 的 DEFAULT_CHAT_TIMEOUT_SECONDS）。

    # KBQA 提示词版本（v1=旧版扁平回答, v2=新版三层递进分析）
    kbqa_prompt_version: str = "v2"

    # Hermes 智能体集成开关（生产环境建议关闭）
    hermes_enabled: bool = True

    # OntoMind MCP Server URL（用于 Hermes 技能连接）
    ontomind_mcp_url: str = "http://localhost:17387/mcp"

    # JupyterHub 访问（notebook chat/git 对外服务 façade 用）
    # jupyterhub_api_url 指向 Hub 对外地址（bind_url），service token 用于 mint 用户 token / ensure server
    jupyterhub_api_url: str = "http://ontomind-jupyterhub:8000/jupyter"
    jupyterhub_service_token: str = ""

    cors_allowed_origins: str = ""
    cors_allowed_methods: str = "GET,POST,PUT,DELETE,OPTIONS"
    cors_allowed_headers: str = "*"
    cors_allow_credentials: bool = True

    # MinIO 对象存储（Agent 生成文件的持久化；endpoint 为空时禁用并降级为本地存储）
    agent_minio_endpoint: str = ""  # 例如 http://minio:9000
    agent_minio_access_key: str = "minioadmin"
    agent_minio_secret_key: str = "minioadmin"
    agent_minio_bucket: str = "ontomind-files"
    agent_minio_prefix: str = "agent-chat"
    # Dots（主动值守/交互式建模）生成文件在「非结构化数据管理」下的独立顶层目录，
    # 与本体智能体（agent-chat）分开展示，互不混文件。
    agent_minio_prefix_dots: str = "agent-dots"
    agent_minio_secure: bool = False

    @property
    def minio_enabled(self) -> bool:
        """MinIO 是否启用（以 endpoint 是否配置为准）"""
        return bool(self.agent_minio_endpoint)

    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        case_sensitive=False,
    )


@lru_cache
def get_settings() -> Settings:
    """获取全局配置单例"""
    return Settings()
