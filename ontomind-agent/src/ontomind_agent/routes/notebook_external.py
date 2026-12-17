"""notebook chat/git 对外服务 API 路由。

外部调用方持 ontonb_ Token → nginx /ontomind/agent/notebook/* → 本路由：
  ① require_notebook_auth → username
  ② JupyterHubClient：ensure server + mint 用户 token
  ③ 代理到 {hub}/user/{username}/ontomind-chat/* 或 /ontomind-git/*

chat 走 /ontomind-chat/chat（缓冲）与 /ontomind-chat/chat/stream（NDJSON 流式）；
git 完整代理 /ontomind-git/*（config/init/tree/status/pull/push）。
"""
import json
from typing import Optional

import httpx
from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import JSONResponse, Response, StreamingResponse
from pydantic import BaseModel, Field

from src.ontomind_agent.config import get_settings
from src.ontomind_agent.security import require_notebook_auth
from src.ontomind_agent.services.jupyterhub_client import JupyterHubClient
from src.ontomind_agent.utils.logger import logger

router = APIRouter(dependencies=[Depends(require_notebook_auth)])


class NotebookChatRequest(BaseModel):
    message: str = Field(..., description="当前用户消息")
    notebook_id: Optional[str] = Field(None, description="可选：notebook 作业 id，用于文件落地目录")
    history: Optional[list[dict]] = Field(None, description="可选：多轮历史 [{\"role\",\"content\"}]")


_jhub: Optional[JupyterHubClient] = None


def _get_jhub() -> JupyterHubClient:
    global _jhub
    if _jhub is None:
        _jhub = JupyterHubClient(get_settings())
    return _jhub


def _hub_username(username: str) -> str:
    """返回 JupyterHub 侧的用户身份（原始 JWT sub，不消毒）。

    JupyterHub 的 OntoMindJwtAuthenticator 用原始 sub 作为 user name
    （ontomind_jwt_auth.py 的 authenticate() 直接返回 {"name": sub}），
    路由 /user/{username}/... 与 Hub REST /hub/api/users/{username}/... 都用它。
    而 _safe_username 只用于容器内文件目录与 JUPYTERHUB_USER 环境变量。
    因此 façade 调 Hub REST / 代理用户服务器时必须用原始 sub，
    否则含特殊字符的用户名会定位到不存在的用户（404）。
    """
    return username or ""


def _username_from(auth: dict) -> str:
    username = _hub_username((auth or {}).get("sub") or "")
    if not username:
        raise HTTPException(status_code=401, detail="无法解析用户身份")
    return username


def _relay(resp: httpx.Response) -> Response:
    """把上游（用户服务器）响应原样透传。"""
    content_type = resp.headers.get("content-type", "application/json")
    return Response(content=resp.content, status_code=resp.status_code, media_type=content_type)


@router.get("/status")
async def status():
    settings = get_settings()
    return {
        "status": "ok",
        "service": "ontomind-notebook-external",
        "jupyterhub": settings.jupyterhub_api_url,
        "token_configured": bool(settings.jupyterhub_service_token),
    }


# ============================================================
# chat（/ontomind-chat/*）
# ============================================================

@router.post("/chat")
async def chat(req: NotebookChatRequest, auth: dict = Depends(require_notebook_auth)):
    username = _username_from(auth)
    payload = {"message": req.message}
    if req.notebook_id:
        payload["notebook_id"] = req.notebook_id
    if req.history:
        payload["history"] = req.history
    try:
        resp = await _get_jhub().proxy(
            "POST",
            username,
            "/ontomind-chat/chat",
            body=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            headers={"Content-Type": "application/json"},
        )
    except RuntimeError as e:
        raise HTTPException(status_code=502, detail=str(e))
    return _relay(resp)


@router.post("/chat/stream")
async def chat_stream(req: NotebookChatRequest, auth: dict = Depends(require_notebook_auth)):
    username = _username_from(auth)
    payload = {"message": req.message}
    if req.notebook_id:
        payload["notebook_id"] = req.notebook_id
    if req.history:
        payload["history"] = req.history
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")

    async def gen():
        try:
            async for chunk in _get_jhub().proxy_stream(
                "POST",
                username,
                "/ontomind-chat/chat/stream",
                body=body,
                headers={"Content-Type": "application/json"},
            ):
                yield chunk
        except RuntimeError as e:
            yield json.dumps({"type": "error", "detail": str(e)}, ensure_ascii=False).encode("utf-8") + b"\n"

    return StreamingResponse(
        gen(),
        media_type="application/x-ndjson",
        headers={"X-Accel-Buffering": "no", "Cache-Control": "no-cache"},
    )


# ============================================================
# git（/ontomind-git/*）
# ============================================================

@router.get("/git/config")
async def git_config(auth: dict = Depends(require_notebook_auth)):
    return await _git_relay("GET", auth, "/ontomind-git/config")


@router.post("/git/init")
async def git_init(auth: dict = Depends(require_notebook_auth)):
    return await _git_relay("POST", auth, "/ontomind-git/init")


@router.get("/git/tree")
async def git_tree(request: Request, auth: dict = Depends(require_notebook_auth)):
    qs = f"?{request.query_params}" if request.query_params else ""
    return await _git_relay("GET", auth, f"/ontomind-git/tree{qs}")


@router.get("/git/status")
async def git_status(request: Request, auth: dict = Depends(require_notebook_auth)):
    qs = f"?{request.query_params}" if request.query_params else ""
    return await _git_relay("GET", auth, f"/ontomind-git/status{qs}")


@router.post("/git/pull")
async def git_pull(auth: dict = Depends(require_notebook_auth)):
    return await _git_relay("POST", auth, "/ontomind-git/pull")


@router.post("/git/push")
async def git_push(request: Request, auth: dict = Depends(require_notebook_auth)):
    body = await request.body()
    return await _git_relay("POST", auth, "/ontomind-git/push", body=body)


async def _git_relay(method: str, auth: dict, path: str, body: Optional[bytes] = None) -> Response:
    username = _username_from(auth)
    try:
        resp = await _get_jhub().proxy(
            method,
            username,
            path,
            body=body,
            headers={"Content-Type": "application/json"},
        )
    except RuntimeError as e:
        raise HTTPException(status_code=502, detail=str(e))
    return _relay(resp)
