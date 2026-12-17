"""Git 子进程封装 — 供 ontomind_git jupyter-server 扩展调用。

设计：每用户一个 Git 仓库，仓库根 = JUPYTER_SERVER_ROOT（用户工作区根），
该用户的每个 notebook 工程作为仓库下的子文件夹（目录名即 notebook_id）。
路径解析 / 命令构建等纯函数可脱离 git 单测；真正执行 git 的 _run 是薄封装。
凭据经一次性 credential helper 注入（环境变量 GIT_TOKEN），不落盘明文，
用完随子进程结束消失。
"""
from __future__ import annotations

import os
import posixpath
import shutil
import subprocess
from dataclasses import dataclass
from datetime import datetime, timezone, timedelta

CN_TZ = timezone(timedelta(hours=8))


def _now_cn() -> datetime:
    """当前北京时间（naive）。容器默认时区是 UTC，datetime.now() 会晚 8 小时。"""
    return datetime.now(CN_TZ).replace(tzinfo=None)


GITIGNORE = """\
__pycache__/
*.py[cod]
.ipynb_checkpoints/
.jupyter/
.model_config
.DS_Store
*.chat
"""


class GitError(Exception):
    """git 操作失败（携带面向用户的提示）"""


@dataclass
class GitResult:
    ok: bool
    stdout: str = ""
    stderr: str = ""
    exit_code: int = 0


def root_dir() -> str:
    """用户工作区根目录（= 该用户 Git 仓库根）。"""
    return os.environ.get("JUPYTER_SERVER_ROOT", "/home/jovyan/work")


def resolve_path(relative_path: str) -> str:
    """把前端传来的（相对 root_dir 的）路径解析为绝对路径，拒绝 .. 逃逸。

    Jupyter/git 路径始终是 POSIX（Linux 容器），故用 posixpath 保证跨平台一致。
    """
    base = root_dir()
    abs_path = posixpath.normpath(posixpath.join(base, relative_path))
    base_norm = posixpath.normpath(base)
    if abs_path != base_norm and not abs_path.startswith(base_norm + "/"):
        raise GitError("非法的路径")
    return abs_path


def credential_helper(username: str) -> str:
    """git 一次性 credential helper：输出 username + 环境变量里的 token。"""
    return f'!f() {{ printf "username={username}\\npassword=%s\\n" "$GIT_TOKEN"; }}; f'


def _run(repo_dir: str, args: list, token: str | None = None,
         username: str | None = None, timeout: int = 120) -> GitResult:
    env = dict(os.environ)
    cmd = ["git"]
    if token:
        env["GIT_TOKEN"] = token
        env["GIT_TERMINAL_PROMPT"] = "0"
        cmd += ["-c", f"credential.helper={credential_helper(username or 'ontomind')}"]
    cmd += args
    try:
        proc = subprocess.run(cmd, cwd=repo_dir, env=env,
                              capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        raise GitError("Git 操作超时")
    return GitResult(ok=proc.returncode == 0,
                     stdout=proc.stdout.strip(),
                     stderr=proc.stderr.strip(),
                     exit_code=proc.returncode)


def _clean_nested_git(root: str) -> None:
    """清理旧「每 notebook 一个仓库」模型遗留的嵌套 .git 目录。

    新模型每用户一个仓库（root 即仓库根），子文件夹里的 .git 是旧代码在每个
    notebook 工程目录下 `git init` 的遗留。不清理的话 git add 会把子文件夹当成
    嵌套仓库、静默跳过其中的文件（push 后远端无任何提交）。
    根目录的 .git 是仓库本体，保留。
    """
    root_abs = os.path.abspath(root)
    for dirpath, dirnames, _ in os.walk(root):
        if os.path.abspath(dirpath) != root_abs:
            nested = os.path.join(dirpath, ".git")
            if os.path.isdir(nested):
                shutil.rmtree(nested, ignore_errors=True)
            elif os.path.isfile(nested):  # 防御：子模块 .git 文件（gitdir 指针）
                try:
                    os.remove(nested)
                except OSError:
                    pass
        # 不递归进入任何 .git（根仓库本体 + 可能残留的嵌套 .git）
        dirnames[:] = [d for d in dirnames if d != ".git"]


def ensure_repo(repo_url: str, branch: str = "main") -> None:
    """在用户工作区根 git init + remote add + 写 .gitignore（幂等）。

    用 `git init -b <branch>` 固定初始分支名，避免 git 默认 master 与配置 main
    不一致导致后续 push/pull 的 refspec 不匹配（push origin main 却只有 master）。
    已有 .git 则只确保 origin 与分支名；origin 不一致报错，避免误连其他仓库。
    """
    root = root_dir()
    os.makedirs(root, exist_ok=True)
    _clean_nested_git(root)
    if not os.path.isdir(os.path.join(root, ".git")):
        r = _run(root, ["init", "-b", branch])
        if not r.ok:
            raise GitError("git init 失败: " + r.stderr)
    else:
        # 已存在仓库（旧代码 `git init` 默认成 master）：当前分支名与配置不符时重命名，
        # 覆盖「已本地 commit 但从未 push 成功」的旧状态（此前 push origin main 会因
        # 只有 master 而报 "src refspec main does not match any"）。
        # 无提交的 unborn 分支用 symbolic-ref 改符号引用；有提交则用 branch -M 真重命名。
        # ⚠️ 取当前分支名必须用 `symbolic-ref --short HEAD`，不能用 `rev-parse --abbrev-ref HEAD`：
        # 后者在 unborn 分支（尚无提交）上返回 exit 128「ambiguous argument 'HEAD'」，
        # 导致 cur.ok=False、下面重命名条件短路被整体跳过（master→main 从未生效的根因）。
        cur = _run(root, ["symbolic-ref", "--short", "HEAD"])
        if cur.ok and cur.stdout and cur.stdout != branch:
            has_commit = _run(root, ["rev-parse", "--verify", "HEAD"])
            if has_commit.ok:
                r = _run(root, ["branch", "-M", branch])
            else:
                r = _run(root, ["symbolic-ref", "HEAD", f"refs/heads/{branch}"])
            if not r.ok:
                raise GitError(f"切换分支到 {branch} 失败: " + r.stderr)
    existing = _run(root, ["remote", "get-url", "origin"])
    if existing.ok:
        if existing.stdout != repo_url:
            raise GitError("工作区已绑定其他仓库")
    else:
        r = _run(root, ["remote", "add", "origin", repo_url])
        if not r.ok:
            raise GitError("git remote add 失败: " + r.stderr)
    # 确保 .gitignore 存在且包含标准忽略项（不覆盖用户自定义，缺失时写入/追加；
    # 追加是为了让已初始化的老仓库也能拿到后续新增的规则，如 *.chat）
    gi_path = os.path.join(root, ".gitignore")
    std = [l for l in GITIGNORE.splitlines() if l.strip()]
    if not os.path.isfile(gi_path):
        with open(gi_path, "w", encoding="utf-8") as f:
            f.write(GITIGNORE)
    else:
        with open(gi_path, "r", encoding="utf-8") as f:
            content = f.read()
        current = {l.strip() for l in content.splitlines() if l.strip()}
        missing = [p for p in std if p not in current]
        if missing:
            with open(gi_path, "a", encoding="utf-8") as f:
                # 旧文件末尾无换行时先补一个，避免与最后一行拼接
                if content and not content.endswith("\n"):
                    f.write("\n")
                f.write("\n".join(missing) + "\n")


def list_tree(base: str | None = None) -> list[dict]:
    """递归列目录树（相对 base 的路径），跳过隐藏项与缓存。

    base 为空时列出整个工作区（相对 root）；否则仅列 base 子目录（相对 base）。
    返回扁平列表 [{path, type}]，type ∈ {"dir", "file"}，前端据此重建文件树。
    路径统一为 POSIX 风格（正斜杠），保证与 Jupyter 前端约定一致。
    """
    root = root_dir()
    start = root if not base else resolve_path(base)
    entries: list[dict] = []
    if not os.path.isdir(start):
        return entries
    for dirpath, dirnames, filenames in os.walk(start):
        # 跳过 .git 与隐藏目录（.jupyter 等）
        dirnames[:] = sorted(
            d for d in dirnames
            if not d.startswith(".") and d != "__pycache__"
        )
        rel_dir = os.path.relpath(dirpath, start)
        rel_dir = "" if rel_dir == "." else rel_dir.replace(os.sep, "/")
        for d in dirnames:
            rel = d if not rel_dir else f"{rel_dir}/{d}"
            entries.append({"path": rel, "type": "dir"})
        for f in sorted(filenames):
            if f.startswith(".") or f.endswith(".pyc"):
                continue
            rel = f if not rel_dir else f"{rel_dir}/{f}"
            entries.append({"path": rel, "type": "file"})
    return entries


def status(path: str | None = None) -> GitResult:
    """工作区状态。path 非空时只列该子目录的变更，并把路径转为相对该子目录。

    -c core.quotepath=false 关闭 git 对非 ASCII 文件名的八进制转义（否则中文名显示成 \\347\\224\\265...）。
    """
    if not path:
        return _run(root_dir(), ["-c", "core.quotepath=false", "status", "--porcelain"])
    r = _run(root_dir(), ["-c", "core.quotepath=false", "status", "--porcelain", "--", path])
    if r.ok and r.stdout:
        prefix = path.rstrip("/") + "/"
        out = []
        for line in r.stdout.splitlines():
            # porcelain 前 3 字符是状态码（"?? "、" M " 等），其后是相对仓库根的路径
            rest = line[3:] if len(line) > 3 else ""
            # 只剥掉「目录前缀后仍有内容」的路径；rest 恰等于目录本身（整个目录未跟踪，
            # git 折叠成 "?? <dir>/"）时保留原样，避免剥成悬空的 "?? "
            if rest.startswith(prefix) and rest != prefix:
                out.append(line[:3] + rest[len(prefix):])
            else:
                out.append(line)
        r.stdout = "\n".join(out)
    return r


def log(n: int = 10) -> GitResult:
    # --name-only 列出每次提交涉及的文件，方便看到 push 成功的文件列表
    # -c core.quotepath=false 让中文文件名直接按 UTF-8 显示，不做八进制转义
    return _run(root_dir(), ["-c", "core.quotepath=false", "log",
                             "--name-only", "--format=%h %s", f"-{n}"])


def current_branch() -> str:
    r = _run(root_dir(), ["symbolic-ref", "--short", "HEAD"])
    return r.stdout if r.ok else ""


def head_time() -> str:
    """HEAD 提交时间，返回可被后端 LocalDateTime.parse 解析的 ISO 字符串（无时区偏移）。"""
    r = _run(root_dir(), ["log", "-1", "--format=%cI"])
    if not r.ok or not r.stdout:
        return _now_cn().isoformat(timespec="seconds")
    # %cI 形如 2026-08-24T12:00:00+08:00，取前 19 字符（YYYY-MM-DDTHH:MM:SS）
    return r.stdout[:19]


def pull(branch: str, token: str) -> GitResult:
    """拉取远端。本地尚无提交（unborn 分支，如刚 git init 的空仓库）时，
    普通 `git pull` 会报 "You are on a branch yet to be born"，这里改为
    fetch + checkout -B 建立跟踪分支；有提交则走常规 pull（--allow-unrelated-histories
    兼容 GitLab 自动 README 的首次拉取）。"""
    root = root_dir()
    has_commit = _run(root, ["rev-parse", "--verify", "HEAD"])
    if not has_commit.ok:
        f = _run(root, ["fetch", "origin", branch], token=token)
        if not f.ok:
            return f
        return _run(root, ["checkout", "-B", branch, f"origin/{branch}"])
    return _run(root, ["pull", "origin", branch, "--allow-unrelated-histories"],
                token=token)


def push(branch: str, token: str, username: str, paths: list[str],
         message: str | None = None) -> str:
    """选择性提交并推送：git add <paths> → commit → pull --rebase → push → 返回 commit hash。"""
    root = root_dir()
    if not paths:
        raise GitError("请选择要推送的文件或目录")

    # 校验所有路径都在工作区内
    clean_paths = []
    for p in paths:
        abs_p = resolve_path(p)
        if not os.path.exists(abs_p):
            raise GitError(f"路径不存在: {p}")
        clean_paths.append(p)

    r = _run(root, ["add", "--", *clean_paths])
    if not r.ok:
        raise GitError("git add 失败: " + r.stderr)

    commit_msg = message or f"{username} 提交于 {_now_cn().strftime('%Y-%m-%d %H:%M:%S')}"
    r = _run(root, ["-c", f"user.name={username}",
                    "-c", "user.email=noreply@localhost",
                    "commit", "-m", commit_msg])
    if not r.ok:
        if "nothing to commit" in r.stdout or "nothing added to commit" in r.stdout:
            raise GitError("没有可提交的变更")
        raise GitError("git commit 失败: " + r.stderr)

    # 推送前尝试 rebase 拉取，容忍远端已有内容（首次或他人已推送）
    _run(root, ["pull", "origin", branch, "--rebase", "--allow-unrelated-histories"],
         token=token, timeout=180)

    r = _run(root, ["push", "-u", "origin", branch], token=token, username=username)
    if not r.ok:
        raise GitError("git push 失败: " + r.stderr)

    h = _run(root, ["rev-parse", "HEAD"])
    return h.stdout if h.ok else ""
