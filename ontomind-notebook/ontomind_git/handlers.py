"""tornado APIHandler — 暴露 /ontomind-git/* REST（同源，供前端调用）。

全局 Git 能力：仓库根 = JUPYTER_SERVER_ROOT（用户工作区），每用户一个 GitLab 仓库，
各 notebook 工程为仓库下子文件夹。连接配置由 ontomind-server 统一存储（每用户一份）。
"""
import json
import os
import posixpath
import urllib.error
import urllib.parse
import urllib.request

from jupyter_server.base.handlers import APIHandler
from tornado import web

from . import gitops

SERVER_API = os.environ.get("ONTOMIND_SERVER_API", "http://ontomind-server:17387/api/v1")


def _username() -> str:
    return os.environ.get("JUPYTERHUB_USER", "default")


def _call_server(path: str, method: str = "GET", body=None):
    """调 ontomind-server 内部接口（直连 → InternalServiceAuthFilter 注入 OPERATOR）。

    ontomind-server 统一响应体 {code, message, data, timestamp}；data 为 null 时
    因 @JsonInclude(NON_NULL) 会省略 data 字段。这里统一用 payload.get("data")，
    避免把整个 {code,message,timestamp} 当成有效数据返回。
    """
    url = SERVER_API + path
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            payload = json.loads(resp.read().decode())
    except urllib.error.HTTPError as e:
        detail = ""
        try:
            err = json.loads(e.read().decode())
            detail = err.get("message", "") if isinstance(err, dict) else ""
        except Exception:
            detail = ""
        raise web.HTTPError(e.code, detail or f"后端接口错误 ({e.code})")
    except urllib.error.URLError as e:
        raise web.HTTPError(502, f"无法连接后端服务: {e.reason}")

    if isinstance(payload, dict):
        code = payload.get("code")
        if code is not None and code != 200:
            raise web.HTTPError(400, payload.get("message") or "后端接口错误")
        return payload.get("data")
    return payload


class BaseGitHandler(APIHandler):
    def _finish_json(self, payload: dict) -> None:
        """显式 ensure_ascii=False 序列化再 finish，避免中文被转成十六进制转义码。"""
        self.set_header("Content-Type", "application/json")
        self.finish(json.dumps(payload, ensure_ascii=False))

    def _config(self) -> dict:
        """从 ontomind-server 取当前用户连接配置（未配置返回空 dict）"""
        username = _username()
        data = _call_server(f"/git-config?username={urllib.parse.quote(username)}")
        return data if isinstance(data, dict) else {}

    def _credential(self) -> dict:
        """取 {repoUrl, branch, token}（解密后的 token）"""
        username = _username()
        cred = _call_server(
            f"/git-config/credential?username={urllib.parse.quote(username)}")
        return cred if isinstance(cred, dict) else {}

    def _ensure_config(self) -> dict:
        config = self._config()
        if not config.get("repoUrl"):
            raise web.HTTPError(400, "尚未配置 Git 连接，请先在 Notebook AI 首页配置")
        return config


class GitConfigHandler(BaseGitHandler):
    @web.authenticated
    def get(self):
        config = self._config()
        if config.get("repoUrl"):
            self._finish_json({"bound": True, "repoUrl": config.get("repoUrl"),
                               "branch": config.get("branch", "main"),
                               "projectPath": config.get("projectPath", "")})
        else:
            self._finish_json({"bound": False})


class GitInitHandler(BaseGitHandler):
    @web.authenticated
    def post(self):
        config = self._ensure_config()
        branch = config.get("branch", "main")
        try:
            # 初始化只做 git init + remote add + .gitignore + 固定分支名。
            # 远端同步交给「拉取/推送」按钮；这里不做 pull，避免空仓库 / 无本地提交时
            # pull 失败（"You are on a branch yet to be born"）被误报成「初始化失败」。
            gitops.ensure_repo(config.get("repoUrl"), branch)
        except gitops.GitError as e:
            self._finish_json({"ok": False, "stderr": str(e)})
            return
        self._finish_json({"ok": True, "stdout": "本地仓库已初始化，可拉取或勾选文件推送",
                           "stderr": ""})


class GitTreeHandler(BaseGitHandler):
    @web.authenticated
    def get(self):
        base = self.get_query_argument("path", default="")
        self._finish_json({"entries": gitops.list_tree(base)})


class GitStatusHandler(BaseGitHandler):
    @web.authenticated
    def get(self):
        config = self._config()
        bound = bool(config.get("repoUrl")) and os.path.isdir(
            os.path.join(gitops.root_dir(), ".git"))
        if not bound:
            self._finish_json({"bound": False, "branch": "", "status": "", "log": ""})
            return
        path = self.get_query_argument("path", default="").strip()
        st = gitops.status(path or None)
        lg = gitops.log()
        self._finish_json({"bound": True, "branch": config.get("branch", gitops.current_branch()),
                           "status": st.stdout, "log": lg.stdout})


class GitPullHandler(BaseGitHandler):
    @web.authenticated
    def post(self):
        config = self._ensure_config()
        cred = self._credential()
        branch = config.get("branch", "main")
        try:
            gitops.ensure_repo(config.get("repoUrl"), branch)
            r = gitops.pull(branch, cred.get("token", ""))
        except gitops.GitError as e:
            self._finish_json({"ok": False, "stderr": str(e)})
            return
        self._finish_json({"ok": r.ok, "stdout": r.stdout, "stderr": r.stderr})


class GitPushHandler(BaseGitHandler):
    @web.authenticated
    def post(self):
        body = json.loads(self.request.body.decode() or "{}")
        config = self._ensure_config()
        cred = self._credential()
        branch = config.get("branch", "main")
        paths = body.get("paths") or []
        try:
            gitops.ensure_repo(config.get("repoUrl"), branch)
            commit_hash = gitops.push(branch, cred.get("token", ""),
                                      _username(), paths, body.get("message"))
        except gitops.GitError as e:
            self._finish_json({"ok": False, "stderr": str(e)})
            return

        # 回写每个工程文件夹的 git 信息到 ontomind-server
        commit_time = gitops.head_time()
        self._report_git_info(paths, branch, commit_hash, commit_time,
                              body.get("message"))
        self._finish_json({"ok": True, "commitHash": commit_hash,
                           "stdout": f"已推送 commit {commit_hash[:12]}"})

    def _report_git_info(self, paths, branch, commit_hash, commit_time, message=None):
        """按 pushed 路径中的顶层工程文件夹，读 project.json 回写 git 信息"""
        root = gitops.root_dir()
        top_folders = set()
        for p in paths:
            # 取相对 root 的顶层目录名（= notebook_id）
            rel = posixpath.normpath(p)
            first = rel.split("/")[0] if "/" in rel else rel
            if first and not first.startswith("."):
                top_folders.add(first)
        for folder in top_folders:
            meta = self._read_project_meta(os.path.join(root, folder, "project.json"))
            notebook_id = (meta or {}).get("id")
            if not notebook_id:
                # 无 project.json 的目录不是 notebook 工程（用户手建目录/单文件），跳过回写
                continue
            try:
                _call_server("/git-info", "PUT", {
                    "username": _username(),
                    "notebookId": notebook_id,
                    "projectFolder": folder,
                    "branch": branch,
                    "commitHash": commit_hash,
                    "commitMessage": message or f"{_username()} push",
                    "commitTime": commit_time,
                })
            except Exception:
                # 回写失败不阻断 push 结果
                pass

    def _read_project_meta(self, meta_path: str) -> dict:
        try:
            with open(meta_path, "r", encoding="utf-8") as f:
                data = json.load(f)
            return data if isinstance(data, dict) else {}
        except Exception:
            return {}
