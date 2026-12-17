#!/usr/bin/env python3
"""Patch @jupyter/docprovider-extension：把 YDoc 文档加载超时从 5s 提到 30s。

根因（已从镜像内 minified JS 逐字节确认）：

  文档通过 YDoc 文档提供器（@jupyter/docprovider-extension）加载，即使
  `c.LabApp.collaborative = False`（协作 UI 关闭），文档加载仍走 YDoc 链路。
  docprovider 的 `_startLoadTimeout()` 里 setTimeout 超时值是 5e3（5000ms），
  网络较慢时 5 秒内没完成同步就弹：

      "The document is taking some time to load. What would you like to do?"

  该超时在前端编译进 JS，nginx / ServerApp 配置均不生效，只能字符串替换。

修复：

  把 `_loadTimeoutId` 的 setTimeout 超时 5e3 换成 3e4（30000ms），给慢网络
  留足余量，避免误弹「加载太久」对话框。

  注：@jupyter/collaboration-extension 已被 page_config.json 禁用
  （disabledExtensions），真正管文档加载的是本扩展，故只 patch docprovider。
"""
import glob
import os
import sys

STATIC_DIR = "/usr/local/share/jupyter/labextensions/@jupyter/docprovider-extension/static"

# 原始 setTimeout（minified）——精确匹配，避免误替换其它 5e3 超时。
# 带 _loadTimeoutId 赋值前缀，确保只命中「文档加载超时」这一处。
OLD = "this._loadTimeoutId=window.setTimeout(()=>{this._onLoadTimeout()},5e3)"
NEW = "this._loadTimeoutId=window.setTimeout(()=>{this._onLoadTimeout()},3e4)"


def main() -> int:
    if not os.path.isdir(STATIC_DIR):
        print(f"[patch-loading-timeout] ERROR: {STATIC_DIR} not found")
        return 1

    patched = 0
    for path in glob.glob(os.path.join(STATIC_DIR, "*.js")):
        with open(path, "r", encoding="utf-8") as f:
            content = f.read()

        if OLD not in content:
            continue

        if NEW in content:
            print(f"[patch-loading-timeout] already patched: {os.path.basename(path)}")
            patched += 1
            continue

        content = content.replace(OLD, NEW, 1)
        with open(path, "w", encoding="utf-8") as f:
            f.write(content)
        print(f"[patch-loading-timeout] patched: {os.path.basename(path)}")
        patched += 1

    if patched == 0:
        print("[patch-loading-timeout] WARNING: target '_onLoadTimeout' setTimeout not found "
              "(docprovider-extension version may have changed)")
        return 2

    print(f"[patch-loading-timeout] done ({patched} file(s) patched)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
