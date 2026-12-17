"""
OntoMind JWT Authenticator — JupyterHub 无缝 SSO
从 URL 参数 ontomind_token 提取 JWT → 验证 → 自动登录

登录 JWT 同时存入 JupyterHub 加密的 auth_state（按用户隔离，不落共享卷），并通过
/hub/ontomind/session-token 提供给单用户 notebook（persona / magics）现取——它们直连
平台 REST 时带 Authorization，避免「内部服务未转发身份 → 后端 IAM 匿名 → 403 未认证」。
"""
import base64
import json
import os
import re

import jwt as pyjwt
from jupyterhub.auth import Authenticator
from jupyterhub.handlers import BaseHandler
try:
    from jupyterhub.apihandlers import APIHandler      # JupyterHub >= 4
except ImportError:                                     # 兼容旧版本
    from jupyterhub.handlers import APIHandler
from tornado import web

AUTH_STATE_TOKEN_KEY = "_ontomind_token"


class OntoMindSessionTokenHandler(APIHandler):
    """向已登录用户返回其平台 JWT（单用户服务器用自带的 JUPYTERHUB_API_TOKEN 调用）。

    身份取自 JupyterHub 加密的 auth_state（每用户独立），不落共享卷——notebook 用户卷
    所有容器同 uid 挂载，若把 JWT 写成文件会被同卷其它用户读到并冒充。
    """

    @web.authenticated
    async def get(self):
        state = await self.current_user.get_auth_state() or {}
        token = state.get(AUTH_STATE_TOKEN_KEY)
        if not token:
            raise web.HTTPError(404, "会话 token 不存在，请重新从平台进入 JupyterLab")
        self.set_header("Content-Type", "application/json")
        self.finish(json.dumps({"token": token}))


class OntoMindJwtAuthenticator(Authenticator):
    """
    验证 ontomind 平台的 JWT Token，实现零操作 SSO。
    用户从 ontomind-web 点击"打开 JupyterLab"时，JWT 通过 URL query 传入。
    """

    auto_login = True
    # 保留 auth_state（JWT 载荷，含 role/tenantId），供 pre_spawn_hook 按角色自动指定 notebook 镜像
    enable_auth_state = True

    def get_handlers(self, app):
        return [
            (r"/login", OntoMindLoginHandler),
            # 单用户 notebook 现取平台 JWT（同属 Hub 路由，最终路径 /hub/ontomind/session-token）；
            # 走 authenticator 的 handler 注册而非已废弃的 JupyterHub.extra_handlers
            (r"/ontomind/session-token", OntoMindSessionTokenHandler),
        ]

    async def authenticate(self, handler, data):
        """标准 POST 登录（保留，供 fallback）"""
        token = data.get("ontomind_token", None)
        if not token:
            return None
        return self._verify_token(token)

    def _verify_token(self, token: str):
        """验证 JWT，返回 auth dict 或 None"""
        secret_b64 = os.environ.get(
            "ONTOMIND_JWT_SECRET", "change_me_in_production_please"
        )
        try:
            secret_bytes = base64.b64decode(secret_b64)
        except Exception:
            secret_bytes = secret_b64.encode("utf-8")

        try:
            payload = pyjwt.decode(
                token,
                secret_bytes,
                algorithms=["HS512"],
                options={"verify_exp": True},
            )
            username = payload.get("sub")
            if username:
                self.log.info(f"JWT SSO: authenticated {username}")
                # 原始 JWT 一并存入加密 auth_state：notebook 内取身份用（payload 里没有原 token）
                auth_state = dict(payload)
                auth_state[AUTH_STATE_TOKEN_KEY] = token
                return {"name": username, "auth_state": auth_state}
        except pyjwt.ExpiredSignatureError:
            self.log.warning("JWT expired")
        except pyjwt.InvalidTokenError as e:
            self.log.warning(f"Invalid JWT: {e}")

        return None


class OntoMindLoginHandler(BaseHandler):
    """
    拦截 /hub/login GET：
    - 有 ontomind_token → 直接验证 JWT → 设置 cookie → 302 跳转
    - 无 ontomind_token → 重定向到 ontomind-web 登录页
    """

    async def get(self):
        token = self.get_argument("ontomind_token", default=None)
        if not token:
            self.redirect("/ontomind/login")
            return

        authenticator = self.authenticator
        result = authenticator._verify_token(token)
        if result:
            username = result["name"]
            user = self.find_user(username)
            if user is None:
                user = self.user_from_username(username)
            # 每次登录都刷新 auth_state（含原始 JWT）：persona / magics 经
            # /hub/ontomind/session-token 现取，JWT 续期无需重启 notebook 容器
            await self.auth_to_user(result, user)
            # 传递模型选择到 spawner 环境变量
            model = self.get_argument("model", default=None)
            if model:
                # 将模型配置写入共享卷文件（spawner env 在容器重启后会丢失）
                username_safe = re.sub(r"[^\w\-]", "_", username).strip("_")
                config_dir = f"/host-notebooks/{username_safe}"
                os.makedirs(config_dir, exist_ok=True)
                config_file = f"{config_dir}/.model_config"
                old_model = ""
                try:
                    with open(config_file, "r") as f:
                        old_model = f.read().strip()
                except Exception:
                    pass

                if model != old_model:
                    with open(config_file, "w") as f:
                        f.write(model)
                    # 模型变更 → 重启运行中的单用户服务器（方案 B）：
                    # 只写 .model_config 时，已运行容器的 LITELLM_MODEL 等环境变量与
                    # Jupyter AI config.json 仍是旧模型，「切换模型后进入 JupyterLab」仍
                    # 看到旧模型的根因就在于此。这里 stop 后由下方 `if not user.running`
                    # 分支重新 spawn，新容器读到新 .model_config 才生效。
                    # 代价：同一用户多设备共享同一容器时，切模型会踢掉另一设备的会话；
                    # 这是明确选择的取舍（方案 B），换取「切换后进入即生效」。
                    if user.running:
                        self.log.info(
                            f"Model changed for {username}, stopping server to apply new model"
                        )
                        try:
                            await user.stop()
                        except Exception as e:
                            self.log.error(f"Stop server for model switch failed: {e}")
            self.set_login_cookie(user)

            # 自动 spawn 用户服务器（如果尚未运行）
            if not user.running:
                try:
                    await user.spawn()
                except Exception as e:
                    self.log.error(f"Auto-spawn failed for {username}: {e}")

            # 确保 proxy 路由已注册
            if user.running and user.server:
                try:
                    await self.app.proxy.add_user(user)
                    self.log.info(f"Proxy route added for {username}")
                except Exception as e:
                    self.log.error(f"Proxy add failed for {username}: {e}")

            # 构建目标 URL（支持 notebook_id 直接定位 + workspace 隔离）
            notebook_id = self.get_argument("notebook_id", default=None)
            workspace = self.get_argument("workspace", default=None)

            # 写入当前 notebook 作业 id 到共享卷标记文件，供 persona 解析 chat 生成文件的落地目录。
            # 共享卷在 Hub 容器内挂载为 /host-notebooks，在用户容器内挂载为 /home/jovyan/work，
            # 因此这里写 /host-notebooks/{safe_username}/.ontomind_notebook_id，
            # persona 在容器内读到的是 /home/jovyan/work/{safe_username}/.ontomind_notebook_id。
            # 无 notebook_id 时删除标记，避免残留旧作业 id 误导落地目录。
            _safe = re.sub(r"[^\w\-]", "_", username).strip("_") or "unknown"
            try:
                _marker_dir = f"/host-notebooks/{_safe}"
                os.makedirs(_marker_dir, exist_ok=True)
                _marker_file = f"{_marker_dir}/.ontomind_notebook_id"
                if notebook_id:
                    with open(_marker_file, "w") as _f:
                        _f.write(notebook_id)
                elif os.path.exists(_marker_file):
                    os.remove(_marker_file)
            except Exception as _e:
                self.log.warning(f"Write notebook_id marker failed: {_e}")

            if notebook_id:
                target_url = f"/jupyter/user/{username}/lab/tree/{notebook_id}"
            else:
                target_url = f"/jupyter/user/{username}/lab"

            # 每次打开不同 notebook 时清理工作区，避免残留旧作业的标签页
            if workspace:
                sep = "&" if "?" in target_url else "?"
                target_url += f"{sep}reset&workspace={workspace}"

            # 如果 server 已在运行，直接跳转；否则走 spawn 流程
            if user.running:
                self.redirect(target_url)
            else:
                self.redirect(f"/jupyter/hub/spawn?next={target_url}")
        else:
            self.set_status(403)
            self.finish("JWT 验证失败，请返回 ontomind 平台重新登录后重试。")
