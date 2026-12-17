"""ontomind_git.gitops 纯逻辑单元测试（不依赖真实 git）"""
import os

import pytest

from ontomind_git import gitops


def test_resolve_path_joins_root(monkeypatch):
    monkeypatch.setenv("JUPYTER_SERVER_ROOT", "/home/jovyan/work/alice")
    assert gitops.resolve_path("nb.ipynb") == "/home/jovyan/work/alice/nb.ipynb"
    assert gitops.resolve_path("sub/nb.ipynb") == "/home/jovyan/work/alice/sub/nb.ipynb"


def test_resolve_path_rejects_traversal(monkeypatch):
    monkeypatch.setenv("JUPYTER_SERVER_ROOT", "/home/jovyan/work/alice")
    with pytest.raises(gitops.GitError):
        gitops.resolve_path("../bob/nb.ipynb")


def test_credential_helper_embeds_username_and_token_env():
    helper = gitops.credential_helper("alice")
    assert "username=alice" in helper
    assert "$GIT_TOKEN" in helper


def test_list_tree_skips_hidden_and_cache(tmp_path, monkeypatch):
    monkeypatch.setenv("JUPYTER_SERVER_ROOT", str(tmp_path))
    (tmp_path / "proj1").mkdir()
    (tmp_path / "proj1" / "nb.ipynb").write_text("{}")
    (tmp_path / "proj1" / "project.json").write_text("{}")
    (tmp_path / ".jupyter").mkdir()
    (tmp_path / "proj1" / ".hidden").write_text("x")
    (tmp_path / "__pycache__").mkdir()

    entries = gitops.list_tree()
    paths = {(e["path"], e["type"]) for e in entries}
    assert ("proj1", "dir") in paths
    assert ("proj1/nb.ipynb", "file") in paths
    assert ("proj1/project.json", "file") in paths
    assert not any(p.startswith(".jupyter") for p, _ in paths)
    assert not any(p == "__pycache__" for p, _ in paths)
    assert not any(p.startswith("proj1/.hidden") for p, _ in paths)


def test_list_tree_scoped_to_subdir(tmp_path, monkeypatch):
    monkeypatch.setenv("JUPYTER_SERVER_ROOT", str(tmp_path))
    (tmp_path / "proj1").mkdir()
    (tmp_path / "proj1" / "nb.ipynb").write_text("{}")
    (tmp_path / "proj1" / "sub").mkdir()
    (tmp_path / "proj1" / "sub" / "x.py").write_text("")
    (tmp_path / "other").mkdir()
    (tmp_path / "other" / "y.ipynb").write_text("{}")

    entries = gitops.list_tree("proj1")
    paths = {(e["path"], e["type"]) for e in entries}
    # 只返回 proj1 子目录下的内容，路径相对 proj1
    assert ("nb.ipynb", "file") in paths
    assert ("sub", "dir") in paths
    assert ("sub/x.py", "file") in paths
    assert not any(p.startswith("other") for p, _ in paths)


def test_ensure_repo_rejects_different_origin(monkeypatch, tmp_path):
    monkeypatch.setenv("JUPYTER_SERVER_ROOT", str(tmp_path))
    # 模拟已有 .git 且 origin 指向不同 URL → 应报错避免误连
    # 只对 .git 路径返回 True，其余沿用真实判断（避免破坏 os.makedirs 内部调用）
    real_isdir = os.path.isdir

    def fake_isdir(p):
        return True if p.endswith(".git") else real_isdir(p)

    monkeypatch.setattr(os.path, "isdir", fake_isdir)

    def fake_run(repo_dir, args, token=None, username=None, timeout=120):
        if args[:2] == ["remote", "get-url"]:
            return gitops.GitResult(ok=True, stdout="https://other/repo.git")
        return gitops.GitResult(ok=True)

    monkeypatch.setattr(gitops, "_run", fake_run)
    with pytest.raises(gitops.GitError):
        gitops.ensure_repo("https://mine/repo.git")
