"""
OntoMind Agent 数据模型
Pydantic v2 模型定义，用于请求/响应和内部数据结构
"""
from __future__ import annotations

from enum import Enum
from typing import Any, Optional

from pydantic import BaseModel, Field


# ============================================================
# 枚举类型
# ============================================================

class TaskStatus(str, Enum):
    """构建任务状态"""
    PENDING = "pending"
    INITIALIZING = "initializing"
    PLANNING = "planning"
    EXECUTING = "executing"
    VERIFYING = "verifying"
    COMPLETED = "completed"
    FAILED = "failed"
    CANCELLED = "cancelled"


class AgentType(str, Enum):
    """Agent 类型"""
    INIT = "init"
    PLAN = "plan"
    EXECUTE = "execute"
    VERIFY = "verify"


# ============================================================
# 构建任务相关模型
# ============================================================

class BuildTaskRequest(BaseModel):
    """本体构建任务请求"""
    ontologyId: Optional[str] = Field(None, description="本体 ID（兼容旧接口）")
    instanceId: Optional[str] = Field(None, description="本体实例 ID（推荐）")
    tenantId: Optional[str] = Field(None, description="租户 ID")
    name: str = Field(..., description="构建任务名称")
    sources: list[dict[str, Any]] = Field(
        default_factory=list,
        description="数据源列表，每个包含 type 和 config"
    )
    options: dict[str, Any] = Field(
        default_factory=dict,
        description="构建选项，如 industry, language, extractionDepth 等"
    )

    model_config = {"json_schema_extra": {
        "examples": [{
            "instanceId": "inst-uuid-123456",
            "tenantId": "default",
            "name": "银行信贷风控本体构建",
            "sources": [{"type": "jdbc", "config": {"datasourceId": "ds-001"}}],
            "options": {"industry": "finance", "language": "zh"}
        }]
    }}


class BuildTaskResponse(BaseModel):
    """本体构建任务响应"""
    taskId: str = Field(..., description="任务 ID")
    status: TaskStatus = Field(..., description="任务状态")
    progress: BuildProgress = Field(default_factory=lambda: BuildProgress(), description="任务进度")


class BuildProgress(BaseModel):
    """构建任务进度"""
    total: int = Field(0, description="总步骤数")
    completed: int = Field(0, description="已完成步骤数")
    current: str = Field("", description="当前步骤名称")
    currentStep: int = Field(0, description="当前步骤序号")
    percentage: float = Field(0.0, description="完成百分比 0-100")


# ============================================================
# 自然语言查询相关模型
# ============================================================

class NLQueryRequest(BaseModel):
    """自然语言查询请求"""
    question: str = Field(..., description="自然语言问题", min_length=1)
    ontologyId: Optional[str] = Field(None, description="本体 ID（兼容旧接口，新接口优先使用 instanceId）")
    instanceId: Optional[str] = Field(None, description="本体实例 ID（推荐，对应租户+实例版本）")
    tenantId: Optional[str] = Field(None, description="租户 ID")
    model: Optional[str] = Field(None, description="LLM 模型 key（格式: providerId::modelId）")
    messages: Optional[list[dict[str, str]]] = Field(None, description="对话历史")

    model_config = {"json_schema_extra": {
        "examples": [{
            "question": "哪些客户的风险评级为高？",
            "instanceId": "inst-uuid-123456",
            "tenantId": "default",
            "model": "provider1::deepseek-chat",
            "messages": [{"role": "user", "content": "什么是风险评级？"}, {"role": "assistant", "content": "风险评级是..."}]
        }]
    }}


class NLQueryResponse(BaseModel):
    """自然语言查询响应"""
    answer: str = Field(..., description="自然语言回答")
    sparqlQuery: Optional[str] = Field(None, description="生成的 SPARQL 查询")
    results: Optional[list[dict[str, Any]]] = Field(None, description="查询结果")
    confidence: float = Field(0.0, description="置信度 0-1")
    # 知识更新字段
    knowledgeUpdate: Optional[dict[str, Any]] = Field(None, description="知识更新结果（仅 knowledge_update 意图时返回）")


# ============================================================
# Agent 状态模型
# ============================================================

class AgentState(BaseModel):
    """Agent 执行状态"""
    taskId: str = Field(..., description="任务 ID")
    agentType: AgentType = Field(..., description="Agent 类型")
    status: TaskStatus = Field(TaskStatus.PENDING, description="任务状态")
    progress: BuildProgress = Field(default_factory=lambda: BuildProgress(), description="进度")
    result: Optional[dict[str, Any]] = Field(None, description="Agent 执行结果")
    error: Optional[str] = Field(None, description="错误信息")


# ============================================================
# 数据源相关模型
# ============================================================

class DatasourceInfo(BaseModel):
    """数据源信息"""
    id: str = Field(..., description="数据源 ID")
    name: str = Field(..., description="数据源名称")
    type: str = Field(..., description="数据源类型: jdbc/api/file")
    config: dict[str, Any] = Field(default_factory=dict, description="数据源配置")


class TableInfo(BaseModel):
    """表信息"""
    name: str = Field(..., description="表名")
    columns: list[dict[str, str]] = Field(
        default_factory=list, description="列信息列表 [{name, type, comment}]"
    )
    rowCount: Optional[int] = Field(None, description="行数估算")
    comment: Optional[str] = Field(None, description="表注释")
    foreignKeys: list[dict[str, str]] = Field(
        default_factory=list, description="外键关系 [{column, refTable, refColumn}]"
    )
