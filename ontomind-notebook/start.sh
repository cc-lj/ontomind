#!/bin/bash
# ============================================================
# OntoMind Notebook 启动脚本
# 1. 启动 papermill executor 服务（后台）
# 2. 通过 Python 启动器从 ontomind-mcp 拉取模型配置并启动 JupyterLab
# ============================================================

set -e
cd /opt/ontomind

# 启动 papermill executor (后台)
python3 -m uvicorn executor:app --host 0.0.0.0 --port 8899 &

# 启动模型配置加载 + JupyterLab
exec python3 /opt/ontomind/launch_jupyter.py
