"""
Agent 路由 Token 认证

鉴权规则（与 Java 侧 InternalServiceAuthFilter 对齐）：
- 带 JWT → 委托 Java 后端集中验签（agent 不本地持有 JWT_SECRET，堵住 terminal 经
  /proc/<pid>/environ 读到该密钥自签任意用户 JWT 横向越权），后端回传 claims
- 带对外 API Token（无点号随机串）→ 经 Java 后端 SHA-256 哈希匹配校验
- 不带 token 且无 X-Real-IP → 内部直连（Java 后端 → agent），放行
- 不带 token 且有 X-Real-IP → 外部未认证（经 Nginx），返回 401
"""
from typing import Optional

from fastapi import HTTPException, Request

from src.ontomind_agent.config import get_settings
from src.ontomind_agent.services.server_client import ServerApiClient
from src.ontomind_agent.utils.logger import logger


_server_client: Optional[ServerApiClient] = None


def _get_server_client() -> ServerApiClient:
    """获取全局单例的 Java 后端客户端（用于对外 API Token 校验）"""
    global _server_client
    if _server_client is None:
        _server_client = ServerApiClient(get_settings())
    return _server_client


def _looks_like_jwt(token: str) -> bool:
    """JWT 固定为 header.payload.signature 三段式；对外 API Token 为无点号的随机串"""
    return token.count(".") == 2


def _extract_token(request: Request) -> Optional[str]:
    """提取 Token：优先 Authorization Bearer，其次 X-API-Key，兜底 Query Param（与 Java 一致）"""
    auth = request.headers.get("Authorization")
    if auth and auth.startswith("Bearer "):
        return auth[7:]
    api_key = request.headers.get("X-API-Key")
    if api_key:
        return api_key
    token = request.query_params.get("token")
    if token:
        return token
    return None


async def require_auth(request: Request) -> dict:
    """hermes 路由鉴权依赖，返回已校验的 claims（内部旁路时为 {}）

    支持两类凭据：
    - JWT（内部登录用户 / 前端）：HS512 本地验签
    - 对外服务 API Token：经 Java 后端 SHA-256 哈希匹配校验（可逐 token 吊销）
    """
    token = _extract_token(request)
    if token:
        if _looks_like_jwt(token):
            # JWT 验签委托后端集中处理：agent 不再本地持有 JWT_SECRET（terminal 与 agent 同容器
            # 能经 /proc 读到该密钥自签任意用户 JWT），由后端（唯一持钥方）验签回传 claims。
            claims = await _get_server_client().validate_jwt(token)
            if claims:
                return claims
            logger.warning("[auth] JWT 后端验签失败")
            raise HTTPException(status_code=401, detail="认证失败，请重新登录")
        else:
            try:
                info = await _get_server_client().validate_api_token(token)
                if info:
                    logger.debug(f"[auth] API Token 校验通过: user={info.get('username')}")
                    return {
                        "sub": info.get("username"),
                        "auth_type": "api_token",
                        "token_id": info.get("tokenId"),
                    }
            except Exception as e:  # noqa: BLE001 - 后端不可达等异常统一 fail-closed
                logger.warning(f"[auth] API Token 校验异常: {e}")
            raise HTTPException(status_code=401, detail="认证失败，请重新登录")

    # 无 token：内部直连（未经过 Nginx，无 X-Real-IP）放行；外部（经 Nginx，带 X-Real-IP）拒绝
    settings = get_settings()
    real_ip = request.headers.get("X-Real-IP")
    if settings.internal_auth_bypass and (real_ip is None or real_ip == ""):
        logger.debug(f"[auth] 内部直连放行: {request.method} {request.url.path}")
        return {}
    raise HTTPException(status_code=401, detail="未认证")


async def require_notebook_auth(request: Request) -> dict:
    """notebook chat/git 对外服务鉴权依赖，返回已校验的 claims。

    与 require_auth 的区别：API Token 校验走 notebook 作用域（ontonb_），
    与本体智能体 ontoagent_ 完全隔离。JWT 仍可通行（平台内登录用户）。
    """
    token = _extract_token(request)
    if token:
        if _looks_like_jwt(token):
            # JWT 验签委托后端集中处理（与 require_auth 同因：不本地持有 JWT_SECRET）。
            claims = await _get_server_client().validate_jwt(token)
            if claims:
                return claims
            logger.warning("[auth] JWT 后端验签失败")
            raise HTTPException(status_code=401, detail="认证失败，请重新登录")
        else:
            try:
                info = await _get_server_client().validate_notebook_api_token(token)
                if info:
                    logger.debug(f"[auth] Notebook API Token 校验通过: user={info.get('username')}")
                    return {
                        "sub": info.get("username"),
                        "auth_type": "notebook_api_token",
                        "token_id": info.get("tokenId"),
                    }
            except Exception as e:  # noqa: BLE001
                logger.warning(f"[auth] Notebook API Token 校验异常: {e}")
            raise HTTPException(status_code=401, detail="认证失败，请重新登录")

    settings = get_settings()
    real_ip = request.headers.get("X-Real-IP")
    if settings.internal_auth_bypass and (real_ip is None or real_ip == ""):
        logger.debug(f"[auth] 内部直连放行: {request.method} {request.url.path}")
        return {}
    raise HTTPException(status_code=401, detail="未认证")
