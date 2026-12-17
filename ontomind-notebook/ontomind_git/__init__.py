"""ontomind_git — jupyter-server 扩展：全局 Git 同步。

每用户一个 GitLab 仓库，仓库根 = JUPYTER_SERVER_ROOT（用户工作区），
notebook 工程为仓库下子文件夹。REST 前缀 /ontomind-git/*（与 JupyterLab 同源，
经 JupyterHub 代理可达）。连接配置由 ontomind-server 统一存储。
"""


def _jupyter_server_extension_points():
    return [{"module": "ontomind_git"}]


def _load_jupyter_server_extension(server_app):
    # 延迟导入：本地单测（不依赖 jupyter_server）时顶层导入不会失败
    from jupyter_server.utils import url_path_join

    from .handlers import (
        GitConfigHandler,
        GitInitHandler,
        GitStatusHandler,
        GitTreeHandler,
        GitPullHandler,
        GitPushHandler,
    )

    web_app = server_app.web_app
    host_pattern = ".*$"
    base = url_path_join(web_app.settings["base_url"], "ontomind-git")
    handlers = [
        (url_path_join(base, "config"), GitConfigHandler),
        (url_path_join(base, "init"), GitInitHandler),
        (url_path_join(base, "tree"), GitTreeHandler),
        (url_path_join(base, "status"), GitStatusHandler),
        (url_path_join(base, "pull"), GitPullHandler),
        (url_path_join(base, "push"), GitPushHandler),
    ]
    web_app.add_handlers(host_pattern, handlers)
