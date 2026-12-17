#!/usr/bin/env python3
"""Patch jupyterlab-chat 0.23.2 Launcher 卡片排序：让 Chat 排到 Other 分类第一位。

根因：jupyterlab-chat 的 launcher.add({command: createAndOpen, category: 'Other'})
没有指定 rank，默认 rank = Infinity（排在分类最后）。而 ontomind-git 的「Git 同步」
卡片 rank=0、JupyterLab 内置的 Terminal 等 rank=2/3，Chat 永远排在最后。

修复：给 Chat 的 launcher.add 注入 rank:-1，使其排到 Other 分类第一位
（Git 同步 rank=0 紧随其后）。
"""
import glob
import os
import sys

STATIC_DIR = "/usr/local/share/jupyter/labextensions/jupyterlab-chat-extension/static"

# 编译后（minified）的原始调用，精确匹配避免误替换。
# 源文件为 packages/jupyterlab-chat-extension/src/index.ts：
#   launcher.add({ command: CommandIDs.createAndOpen, category: trans.__('Other') })
OLD = 'h.add({command:C.CommandIDs.createAndOpen,category:f.__("Other")})'

# 注入 rank:-1，使 Chat 排到 Other 分类第一位
NEW = 'h.add({command:C.CommandIDs.createAndOpen,category:f.__("Other"),rank:-1})'


def main() -> int:
    if not os.path.isdir(STATIC_DIR):
        print(f"[patch-chat-launcher-rank] ERROR: {STATIC_DIR} not found")
        return 1

    patched = 0
    for path in glob.glob(os.path.join(STATIC_DIR, "*.js")):
        with open(path, "r", encoding="utf-8") as f:
            content = f.read()

        if OLD not in content:
            continue

        if NEW in content:
            print(f"[patch-chat-launcher-rank] already patched: {os.path.basename(path)}")
            patched += 1
            continue

        content = content.replace(OLD, NEW, 1)
        with open(path, "w", encoding="utf-8") as f:
            f.write(content)
        print(f"[patch-chat-launcher-rank] patched: {os.path.basename(path)}")
        patched += 1

    if patched == 0:
        print("[patch-chat-launcher-rank] WARNING: launcher.add target not found "
              "(jupyterlab-chat version may have changed)")
        return 2

    print(f"[patch-chat-launcher-rank] done ({patched} file(s) patched)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
