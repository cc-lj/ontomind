#!/usr/bin/env python3
"""Patch jupyterlab-chat 0.23.2 用户消息：头像 + 名字 + 时间格式。

根因：jupyterlab-chat 的消息头（ChatMessageHeader）对「当前用户」和「非当前用户」
渲染逻辑不对称：
  - 头像/名字：只在「非当前用户」时渲染（!isCurrentUser），当前用户自己的消息
    只有时间、无头像无名字；且 human user 无 avatar_url/initials，Avatar 兜底返回 null。
  - 时间：当天消息只显示「时:分」，跨天才显示「年月日 时:分」。

改动（都在消息头函数里，字符串替换）：
  1. 当前用户头像：消息头末尾追加绿色 #87d068 + 白色 person 图标，
     与 ontomind-web「本体智能体」用户头像（UserOutlined / #87d068）一致。
  2. 当前用户名字：在头像左侧追加当前用户名字（username，与「非当前用户」同款样式）。
  3. 时间格式：去掉「当天只显示时:分」的 sameDay 分支，统一显示「年月日 时:分」
     （日期和时间都保留，不做删减）。

对应源文件（@jupyter/chat 0.23.2）：
  packages/chat/src/components/messages/header.tsx

必须在 jupyter lab build 之后运行（build 会重建前端资产），且需 root 权限
写入 labextensions（与 patch_chat_filepicker.py 一致）。
"""
import glob
import os
import re
import sys

STATIC_DIR = "/usr/local/share/jupyter/labextensions/jupyterlab-chat-extension/static"

# === 改动 1 + 2：当前用户消息在消息头末尾追加「名字 + 头像」 ===
# minified 后消息头渲染的时间字符串收尾（唯一锚点）：
#   ... `${r[s.time]}${s.raw_time?"*":""}` ) ) ) : <Fragment>
# 三个 ))) 依次是：关闭时间 Typography、关闭 flexBox、关闭 header Box。
# 在关闭 flexBox 后（第二个 ) 之后）插入「名字 + 头像」作为 header 的第三个子节点。
# 变量含义：e=props, l=onlyState, s=message, r=datetime, h=名字, S=Box, g=Typography,
#          m=MUI Avatar, _=React。
OLD_AVATAR = '`${r[s.time]}${s.raw_time?"*":""}`))):_().createElement(_().Fragment,null)}'

AVATAR = (
    '_().createElement(m.A,{sx:{bgcolor:"#87d068",width:"24px",height:"24px",flexShrink:0}},'
    '_().createElement("svg",{viewBox:"0 0 24 24",width:"60%",height:"60%",fill:"#fff",'
    'xmlns:"http://www.w3.org/2000/svg"},'
    '_().createElement("path",{d:"M12 12c2.21 0 4-1.79 4-4s-1.79-4-4-4-4 1.79-4 4 1.79 4 4 4zm0 2'
    'c-2.67 0-8 1.34-8 4v2h16v-2c0-2.66-5.33-4-8-4z"})))'
)

# 当前用户名字（与非当前用户名字同款样式：加粗 + 主色 + 右间距）
NAME = (
    '_().createElement(g.A,{sx:{fontWeight:700,color:"var(--jp-ui-font-color1)",'
    'paddingRight:"0.5em"}},h)'
)

# 名字 + 头像包一层 Box（flex 横排、垂直居中），作为 header 的第三个子节点
NAME_AVATAR = (
    '_().createElement(S.A,{sx:{display:"flex",alignItems:"center"}},'
    + NAME
    + ','
    + AVATAR
    + ')'
)

NEW_AVATAR = (
    '`${r[s.time]}${s.raw_time?"*":""}`)),e.isCurrentUser&&!l&&'
    + NAME_AVATAR
    + '):_().createElement(_().Fragment,null)}'
)

# === 改动 3：时间统一显示「年月日 时:分」（日期+时间都保留） ===
# 原逻辑：当天消息用 toLocaleTimeString（只显示「时:分」），跨天消息才用
#   toLocaleString（「年月日 时:分」）。这里直接把「当天分支」的
#   toLocaleTimeString 调用替换为 toLocaleString（日期+时间），使当天消息也显示日期。
#
# 为什么只匹配 toLocaleTimeString 调用点、而不匹配整个三元表达式：
#   minify 后 sameDay 判定可能被编译成 a(i)? / a? / 内联 toDateString() 比较 等多种形式，
#   之前用完整三元 `a(i)?...:...` 作锚点过于脆弱，一旦判定形式与预期不符就整段匹配失败
#   （且 patch 无警告，静默跳过）。这里退到「调用点」这一更稳定的锚：只要这个
#   toLocaleTimeString([],{hour:"numeric",minute:"2-digit"}) 字面量还在，就能命中。
# 替换后外层三元变成「两个分支都 toLocaleString」，无论 sameDay 判定结果如何都显示日期+时间。
TIME_CALL_RE = re.compile(
    r'toLocaleTimeString\s*\(\s*\[\s*\]\s*,\s*\{\s*'
    r'["\']?hour["\']?\s*:\s*["\']numeric["\']\s*,'
    r'\s*["\']?minute["\']?\s*:\s*["\']2-digit["\']?\s*\}\s*\)'
)
NEW_TIME_CALL = 'toLocaleString([],{day:"numeric",month:"numeric",year:"numeric",hour:"numeric",minute:"2-digit"})'

# === 改动 4：ontomind（非当前用户）消息的时间改为跟在名字后面（左侧） ===
# 原 flexBox 的 justifyContent:"space-between" 把「名字」顶到最左、「时间」顶到最右。
# 改为按 isCurrentUser 分流：当前用户保持 space-between（时间靠右、紧贴名字+头像），
# 非当前用户用 flex-start（时间紧跟名字；名字 Typography 自带 paddingRight:0.5em 作间隔）。
# 锚点用 flexBox 完整的 sx 对象，避免误伤其它组件里的 space-between。
OLD_LAYOUT = '{display:"flex",flexGrow:1,flexWrap:"wrap",justifyContent:"space-between",alignItems:"center"}'
NEW_LAYOUT = '{display:"flex",flexGrow:1,flexWrap:"wrap",justifyContent:e.isCurrentUser?"space-between":"flex-start",alignItems:"center"}'


def main() -> int:
    if not os.path.isdir(STATIC_DIR):
        print(f"[patch-chat-user-avatar] ERROR: {STATIC_DIR} not found")
        return 1

    patched = 0
    avatar_patched = False
    time_patched = False
    layout_patched = False
    for path in glob.glob(os.path.join(STATIC_DIR, "*.js")):
        with open(path, "r", encoding="utf-8") as f:
            content = f.read()

        changed = False
        file_avatar = False
        file_layout = False
        if OLD_AVATAR in content and NEW_AVATAR not in content:
            content = content.replace(OLD_AVATAR, NEW_AVATAR, 1)
            changed = True
            file_avatar = True
            avatar_patched = True
        content, n_time = TIME_CALL_RE.subn(NEW_TIME_CALL, content, count=1)
        if n_time > 0:
            changed = True
            time_patched = True
        if OLD_LAYOUT in content and NEW_LAYOUT not in content:
            content = content.replace(OLD_LAYOUT, NEW_LAYOUT, 1)
            changed = True
            file_layout = True
            layout_patched = True

        if changed:
            with open(path, "w", encoding="utf-8") as f:
                f.write(content)
            print(f"[patch-chat-user-avatar] patched: {os.path.basename(path)} "
                  f"(avatar={'Y' if file_avatar else 'n'}, time={n_time}, layout={'Y' if file_layout else 'n'})")
            patched += 1

    if not avatar_patched and not time_patched and not layout_patched:
        print("[patch-chat-user-avatar] WARNING: anchors not found "
              "(jupyterlab-chat version may have changed)")
        return 2
    if not time_patched:
        print("[patch-chat-user-avatar] WARNING: time anchor not found — "
              "消息时间仍可能只显示时:分，请核对 jupyterlab-chat 版本")
    if not layout_patched:
        print("[patch-chat-user-avatar] WARNING: layout anchor not found — "
              "ontomind 消息时间可能仍在右侧，请核对 jupyterlab-chat 版本")

    print(f"[patch-chat-user-avatar] done ({patched} file(s) patched, "
          f"avatar={'Y' if avatar_patched else 'N'}, time={'Y' if time_patched else 'N'}, "
          f"layout={'Y' if layout_patched else 'N'})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
