"""
Jupyter AI v2 兼容配置（Legacy）
⚠ Jupyter AI v3 已废弃 c.JupyterAi.* API，实际配置请使用：
  - .jupyter/mcp_settings.json（MCP 服务器）
  - .jupyter/personas/（自定义 AI Persona）
  - LiteLLM 环境变量（模型配置）

此文件保留供 Web 面板 AiChatPanel 通过环境变量引用模型配置，
以及 Jupyter AI v2 向后兼容。v3 运行时优先使用上述新配置。
"""
import os

c = get_config()  # noqa: E402

# ---- MCP Server ----
mcp_url = os.environ.get("JUPYTER_AI_MCP_SERVERS_URL", "http://ontomind-mcp:8101/mcp")
c.JupyterAi.mcp_servers = [{"name": "ontomind-mcp", "url": mcp_url}]

# ---- 模型配置代理 URL（运行时动态获取 apiKey/apiUrl） ----
c.JupyterAi.model_config_url = os.environ.get(
    "JUPYTER_AI_MODEL_CONFIG_URL",
    "http://ontomind-mcp:8101/api/v1/mdp/notebooks/{notebook_id}/model-config"
)

# ---- System Prompt 已移除 ----
# v3 的对话提示词由自定义 persona 提供：.jupyter/personas/ontomind_persona.py
# （源文件 ontomind-notebook/personas/ontomind_unified_persona.py）。
# 此处保留 c.JupyterAi.* 仅用于 Web 面板/V2 向后兼容；不要再在这里改提示词，
# 否则会与 persona 的系统提示词重复/冲突，且 v3 实际不读取。

# ---- 错误修复 ----
c.JupyterAi.enable_fix_command = True
c.JupyterAi.enable_explain_command = True
c.JupyterAi.enable_optimize_command = True
