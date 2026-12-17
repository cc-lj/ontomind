"""服务层模块

延迟导入：MemoryService 依赖 redis 模块（仅知识服务安装），
ServerApiClient 无额外依赖，智能体服务和知识服务均可使用。
"""
# GraphService 暂未启用（HugeGraph 未部署），取消下方注释即可启用
# from src.ontomind_agent.services.graph_service import GraphService

from src.ontomind_agent.services.server_client import ServerApiClient


def get_memory_service():
    """延迟导入 MemoryService，避免智能体服务因缺失 redis 模块而启动失败"""
    from src.ontomind_agent.services.memory_service import MemoryService
    return MemoryService


__all__ = ["ServerApiClient", "get_memory_service"]
