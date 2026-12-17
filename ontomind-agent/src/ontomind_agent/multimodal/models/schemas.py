"""Pydantic 请求/响应模型"""
from typing import Optional

from pydantic import BaseModel, Field


class QueryRequest(BaseModel):
    """多模知识服务查询请求"""

    query: str = Field(..., min_length=1, description="用户问题")
    session_id: Optional[str] = Field(None, description="会话ID（用于多轮对话和checkpoint恢复）")
    model: Optional[str] = Field(None, description="模型标识，格式: providerId::modelId")

    # 三种知识库类型（均为可选，默认空列表）
    vector_kb_ids: list[str] = Field(
        default_factory=list, description="向量库ID列表"
    )
    graph_kb_ids: list[str] = Field(
        default_factory=list, description="图库ID列表"
    )
    ontology_kb_ids: list[str] = Field(
        default_factory=list, description="本体库ID列表（兼容旧接口）"
    )
    # 新增：本体实例ID列表（推荐，对应租户+实例版本）
    instance_ids: list[str] = Field(
        default_factory=list, description="本体实例ID列表"
    )

    # 向后兼容
    kb_ids: list[str] = Field(
        default_factory=list, description="选中的知识库ID列表（兼容旧接口）"
    )


class ChatResponse(BaseModel):
    """非流式对话响应"""
    answer: str
    status: str = "completed"


class KbInfo(BaseModel):
    """知识库信息"""
    id: str
    name: str
    version: Optional[str] = None
    ontologyId: Optional[str] = None
    description: Optional[str] = None
