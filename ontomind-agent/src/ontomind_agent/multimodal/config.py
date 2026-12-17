"""配置管理 — 复用 Agent 主配置，补充多模特定项"""
import os
from typing import Optional
from pydantic_settings import BaseSettings


class Settings(BaseSettings):
    # LLM (LiteLLM 兼容)
    llm_api_base: str = ""
    llm_api_key: str = ""
    llm_model: str = "deepseek-chat"

    # Java 后端 — 复用 Agent 的 SERVER_API_URL 环境变量
    server_api_url: str = "http://localhost:17387/api/v1"

    # LangGraph Checkpointer (Postgres) — 兼容 DATABASE_URL（Agent 环境变量）
    postgres_url: str = os.getenv(
        "DATABASE_URL",
        os.getenv("POSTGRES_URL", "postgresql://ontomind:ontomind123@localhost:5432/ontomind")
    )

    class Config:
        env_file = ".env"


_settings: Optional[Settings] = None


def get_settings() -> Settings:
    global _settings
    if _settings is None:
        _settings = Settings()
    return _settings
