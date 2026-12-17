#!/usr/bin/env python3
"""Patch jupyterlab-chat 0.23.2 附件选择器：锁定到当前 notebook 所在目录。

根因：jupyterlab-chat 的「Select files to attach」按钮调用
  FileDialog.getOpenFiles({title, manager})
时未传 defaultPath，导致文件选择器始终从根目录 / 打开，能看到工作区下
所有 notebook 工程文件夹（与 git 同步面板修复前的问题一致）。

修复：复用扩展内已有的 notebook tracker。AttachButton 收到的 props.model 是
  IInputModel（而非 IChatModel），它直接暴露 activeCellManager/documentManager，
  没有 input 属性。故经
    model.activeCellManager._notebookTracker
  获取当前 notebook 路径，取其目录 _fp，注入 FileDialog.getOpenFiles 的：
  1. defaultPath —— 让选择器默认打开到当前 notebook 目录；
  2. root —— 限制导航范围到该目录。jupyterlab OpenDialog 原生支持 root，
     用户无法再向上导航到目录之外，等效「锁定当前 notebook 工程文件夹」。

关键坑（两个，都是旧 patch 失效的根因）：
  1. ⚠️ model 是 IInputModel，没有 input 属性。旧版写 model.input.activeCellManager
     恒为 undefined → _tr 恒空 → _fp 恒空 → defaultPath/root 全失效、选择器仍从
     根目录打开。正确写法是 model.activeCellManager（去掉 .input）。
  2. ⚠️ 点击附件按钮时焦点在 chat 侧边栏，notebook 已失焦，
     NotebookTracker.currentWidget 为 null（WidgetTracker 内部 pool.current 被
     设为 chat 等非 notebook 部件后归 null）；而 WidgetTracker 并不暴露 widgets
     数组（IWidgetTracker 接口只有 currentWidget/find/filter/forEach/size）。
     故用 _tr.find(w => w.isVisible) 取第一个可见 notebook 作为 fallback。

说明：旧版用 defaultPath + filter 字符串前缀过滤实现锁定，但 filter 会把
  根目录的父文件夹也一并隐藏、面包屑无法导航；而 root 是 FileDialog 官方
  提供的目录锁定机制（FilterFileBrowserModel._root + cd() 越界自动回落 root），
  更干净可靠。本版改用 defaultPath + root。
"""
import glob
import os
import sys

STATIC_DIR = "/usr/local/share/jupyter/labextensions/jupyterlab-chat-extension/static"

# 原始调用（minified）——精确匹配，避免误替换
OLD = (
    'K.FileDialog.getOpenFiles({title:n.__("Select files to attach"),'
    'manager:t.documentManager})'
)

# 替换：IIFE 先算当前 notebook 目录 _fp，再注入 defaultPath（默认打开该目录）
# 与 root（限制导航范围，等效锁定）。变量名加下划线前缀避免与 minified 作用域冲突。
NEW = (
    'K.FileDialog.getOpenFiles((()=>{let _fp="";try{'
    'const _tr=t.activeCellManager&&t.activeCellManager._notebookTracker;'
    'const _cw=_tr&&(_tr.currentWidget||_tr.find(_w=>_w.isVisible));'
    'if(_cw&&_cw.context&&_cw.context.path){'
    'const _p=_cw.context.path;_fp=_p.substring(0,_p.lastIndexOf("/"))}'
    '}catch(_e){}return{title:n.__("Select files to attach"),'
    'manager:t.documentManager,defaultPath:_fp,root:_fp}})())'
)


def main() -> int:
    if not os.path.isdir(STATIC_DIR):
        print(f"[patch-chat-filepicker] ERROR: {STATIC_DIR} not found")
        return 1

    patched = 0
    for path in glob.glob(os.path.join(STATIC_DIR, "*.js")):
        with open(path, "r", encoding="utf-8") as f:
            content = f.read()

        if OLD not in content:
            continue

        if NEW in content:
            print(f"[patch-chat-filepicker] already patched: {os.path.basename(path)}")
            patched += 1
            continue

        content = content.replace(OLD, NEW, 1)
        with open(path, "w", encoding="utf-8") as f:
            f.write(content)
        print(f"[patch-chat-filepicker] patched: {os.path.basename(path)}")
        patched += 1

    if patched == 0:
        print("[patch-chat-filepicker] WARNING: target 'Select files to attach' call not found "
              "(jupyterlab-chat version may have changed)")
        return 2

    print(f"[patch-chat-filepicker] done ({patched} file(s) patched)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
