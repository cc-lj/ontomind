"""
JupyterLab 启动器 — 从 ontomind-mcp 拉取平台模型配置，注入 LiteLLM 环境变量后启动
"""
import os
import sys
import json
import time
import urllib.request
import urllib.error


MODEL_CONFIG_URL = os.environ.get(
    "JUPYTER_AI_MODEL_CONFIG_ENDPOINT",
    "http://ontomind-mcp:8101/api/v1/mdp/notebooks/default-model-config",
)

# 启动重试：ontomind-mcp 依赖 polaris/ontomind-server 健康后才就绪，notebook 常比它先起来，
# 单次拉取会撞上 DNS「Name or service not known」/连接拒绝。带退避重试直至其可用，仍失败再走 env 兜底。
FETCH_RETRIES = int(os.environ.get("MODEL_CONFIG_FETCH_RETRIES", "10"))
FETCH_RETRY_BACKOFF_SECONDS = float(os.environ.get("MODEL_CONFIG_FETCH_BACKOFF", "3"))


def _log(msg: str) -> None:
    """确保日志在 os.execvp 前刷出（stderr 无缓冲）"""
    print(msg, file=sys.stderr, flush=True)


def fetch_model_config(url: str, timeout: int = 10) -> dict | None:
    """从 ontomind-mcp 获取默认模型配置；带退避重试，容忍 mcp 尚未就绪的启动竞态。"""
    last_err: Exception | None = None
    for attempt in range(FETCH_RETRIES):
        try:
            req = urllib.request.Request(url)
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                body = json.loads(resp.read().decode())
                return body.get("data", {})
        except Exception as e:
            last_err = e
            if attempt < FETCH_RETRIES - 1:
                _log(f">> model config 暂不可用，{FETCH_RETRY_BACKOFF_SECONDS:.0f}s 后重试 "
                     f"({attempt + 1}/{FETCH_RETRIES}): {e}")
                time.sleep(FETCH_RETRY_BACKOFF_SECONDS)
    _log(f">> WARNING: Cannot fetch model config from {url}: {last_err}")
    return None


def main():
    _log(">> Fetching model config from ontomind-mcp...")
    config = fetch_model_config(MODEL_CONFIG_URL)

    if config:
        api_url = config.get("apiUrl", "")
        api_key = config.get("apiKey", "")
        model_id = config.get("modelId", "")
        max_tokens = config.get("maxTokens", 65536)

        if api_key and api_url:
            os.environ["OPENAI_API_KEY"] = api_key
            os.environ["OPENAI_API_BASE"] = api_url
            os.environ["LITELLM_API_KEY"] = api_key
            os.environ["LITELLM_API_BASE"] = api_url
            # 忽略 https 证书校验开关（自签名/私有证书场景）
            os.environ["OPENAI_SSL_VERIFY"] = "false" if config.get("ignoreSslErrors") else "true"
            _log(f">> Model config loaded: {model_id} @ {api_url} (max_tokens={max_tokens})")
        else:
            _log(">> WARNING: Model config returned empty apiKey/apiUrl, using env fallback")

        if model_id:
            os.environ["LITELLM_MODEL"] = model_id
    else:
        _log(">> WARNING: Cannot reach ontomind-mcp, using env fallback")
        _log(f">> Fallback model: {os.environ.get('LITELLM_MODEL', 'not set')}")

    # 启动 JupyterLab（替换当前进程，继承全部环境变量）
    os.execvp("jupyter-lab", ["jupyter-lab", "--ip=0.0.0.0", "--port=8888"])


if __name__ == "__main__":
    main()
