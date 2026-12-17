#!/usr/bin/env python3
"""Patch jupysql-plugin 0.4.5：修复首次进入时 `_onSettingsChanged` 空指针崩溃。

根因（已从镜像内静态 JS 逐字节确认）：

  jupysql-plugin（%%sql 的「Format SQL」工具栏按钮扩展）在 formatting 插件的
  widget extension `class k` 构造函数里，把 `_onSettingsChanged` 连到了模块级
  Signal `x`（`x.connect(this._onSettingsChanged)`）。

  而 `jupysql-plugin:settings` 插件在 activate 里，等 `app.restored` 和 settings
  load 完成后执行 `o(e)` → `x.emit({showFormatSQL, ...})`。此时正处于应用激活期，
  尚未打开任何 notebook，所以 `this.panel` 还是 `undefined`（`this.panel` 只在
  `createNew(e,n)` 里才被赋值 `this.panel=e`）。

  `_onSettingsChanged` 对 `showFormatSQL`（默认 true）无条件访问
  `this.panel.toolbar.insertItem(...)`，于是抛：

      TypeError: Cannot read properties of undefined (reading 'toolbar')
          at _onSettingsChanged (100.xxx.js:1:5705)

  这正好解释了「首次进入报错、重开正常」：首次是全新容器，settings 在激活期
  emit 触发崩溃；重开时 settings 已缓存/加载时序不同，不再在 panel 存在前触发。

修复：

  给 `_onSettingsChanged` 加 `this.panel` 空值守卫——若当前没有打开的 notebook
  就只记录 setting 后提前返回（此时按钮的增删本就不该发生）。等 notebook 真正
  打开时，`createNew` 会依据已记录的 `this.extensionSettings` 正确插入/移除按钮，
  因此提前返回不会丢失任何行为。

  同时给 else 分支的 `this.formatSQLButton` 也加守卫，避免极端时序下再抛一次。
"""
import glob
import os
import sys

STATIC_DIR = "/usr/local/share/jupyter/labextensions/jupysql-plugin/static"

# 原始 handler（minified）——精确匹配，避免误替换。
# 注意末尾的 `}` 是箭头函数体的收尾花括号，必须一并替换以保持括号配对。
OLD = (
    'this._onSettingsChanged=(e,n)=>{this.extensionSettings=n.showFormatSQL,'
    'n.showFormatSQL?this.panel.toolbar.insertItem(10,"formatSQL",this.formatSQLButton)'
    ':this.formatSQLButton.parent=null}'
)

# 替换：先记录 setting，再对 this.panel 做空值守卫。
# - this.panel 为空（尚无 notebook 打开）→ 提前 return，不碰 toolbar/button；
# - this.panel 存在 → 按 showFormatSQL 插入/移除按钮，else 分支守卫 button。
NEW = (
    'this._onSettingsChanged=(e,n)=>{this.extensionSettings=n.showFormatSQL;'
    'if(!this.panel)return;n.showFormatSQL?this.panel.toolbar.insertItem(10,'
    '"formatSQL",this.formatSQLButton):this.formatSQLButton&&'
    '(this.formatSQLButton.parent=null)}'
)


def main() -> int:
    if not os.path.isdir(STATIC_DIR):
        print(f"[patch-jupysql-settings] ERROR: {STATIC_DIR} not found")
        return 1

    patched = 0
    for path in glob.glob(os.path.join(STATIC_DIR, "*.js")):
        with open(path, "r", encoding="utf-8") as f:
            content = f.read()

        if OLD not in content:
            continue

        if NEW in content:
            print(f"[patch-jupysql-settings] already patched: {os.path.basename(path)}")
            patched += 1
            continue

        content = content.replace(OLD, NEW, 1)
        with open(path, "w", encoding="utf-8") as f:
            f.write(content)
        print(f"[patch-jupysql-settings] patched: {os.path.basename(path)}")
        patched += 1

    if patched == 0:
        print("[patch-jupysql-settings] WARNING: target '_onSettingsChanged' handler not found "
              "(jupysql-plugin version may have changed)")
        return 2

    print(f"[patch-jupysql-settings] done ({patched} file(s) patched)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
