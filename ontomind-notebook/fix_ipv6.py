"""固化 sitecustomize.py：禁用 IPv6（FastMCP/uvicorn 绑定 ::1 崩溃）"""
import socket as _s, site as _s2

_code = """import socket
_orig = socket.getaddrinfo
def _ipv4(host, port, family=0, *a, **kw):
    if family == 0:
        family = socket.AF_INET
    return _orig(host, port, family, *a, **kw)
socket.getaddrinfo = _ipv4
"""

for _p in _s2.getsitepackages():
    try:
        path = _p + "/sitecustomize.py"
        with open(path, "w") as _f:
            _f.write(_code)
        print("[IPv6 fix] Written " + path)
    except Exception as _e:
        print("[IPv6 fix] Skip " + _p + ": " + str(_e))
