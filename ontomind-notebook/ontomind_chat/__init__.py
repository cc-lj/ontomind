"""ontomind_chat — jupyter-server 扩展：把 persona chat 导出为 HTTP。

子类化 OntoMindUnifiedPersona、覆写 send_message，把 chat 能力导出为
/ontomind-chat/* REST（供外部 API façade 代理），不碰 YDoc/WebSocket。
"""


def _jupyter_server_extension_points():
    return [{"module": "ontomind_chat"}]


def _load_jupyter_server_extension(server_app):
    # 延迟导入：本地单测（不依赖 jupyter_server）时顶层导入不会失败
    from jupyter_server.utils import url_path_join

    from .handlers import ChatHandler, ChatStreamHandler

    web_app = server_app.web_app
    host_pattern = ".*$"
    base = url_path_join(web_app.settings["base_url"], "ontomind-chat")
    handlers = [
        (url_path_join(base, "chat"), ChatHandler),
        (url_path_join(base, "chat", "stream"), ChatStreamHandler),
    ]
    web_app.add_handlers(host_pattern, handlers)
