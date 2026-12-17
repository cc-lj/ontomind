"""配置管理"""
import json
from typing import Any, Optional
from pydantic import field_validator
from pydantic_settings import BaseSettings


class Settings(BaseSettings):
    # 服务
    host: str = "0.0.0.0"
    port: int = 8090

    # Java 后端
    server_api_url: str = "http://localhost:17387/api/v1"

    # LLM (LiteLLM 兼容)
    llm_api_base: str = ""
    llm_api_key: str = ""
    llm_model: str = "deepseek-chat"

    # LangGraph Checkpointer (Postgres)
    postgres_url: str = "postgresql://ontomind:ontomind123@localhost:5432/ontomind"

    # 日志
    log_dir: str = "logs"
    log_level: str = "DEBUG"

    # CORS — Any 类型避免 pydantic-settings env source 做 JSON 解码，也避免 pydantic 类型校验
    # validator 统一解析为 list[str]
    cors_allowed_origins: Any = "http://localhost:5173"

    @field_validator("cors_allowed_origins", mode="before")
    @classmethod
    def parse_cors_origins(cls, v: object) -> list[str]:
        if isinstance(v, list):
            return v
        if isinstance(v, str):
            v = v.strip()
            if not v:
                return ["http://localhost:5173"]
            if v.startswith("["):
                try:
                    return json.loads(v)
                except json.JSONDecodeError:
                    pass
            return [origin.strip() for origin in v.split(",") if origin.strip()]
        return ["http://localhost:5173"]

    class Config:
        env_file = ".env"


_settings: Optional[Settings] = None


def get_settings() -> Settings:
    global _settings
    if _settings is None:
        _settings = Settings()
    return _settings
