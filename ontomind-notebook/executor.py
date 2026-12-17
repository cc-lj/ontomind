"""Notebook executor service — papermill + python script 执行引擎"""
import subprocess, os, json
from fastapi import FastAPI

app = FastAPI()


@app.post("/execute")
async def execute(data: dict):
    path = data.get("path", "")
    params = data.get("params", {})
    script_path = data.get("script_path", "")
    work_dir = "/home/jovyan/work"

    # ---- 用户选择了具体文件（.py 或 .ipynb）----
    if script_path:
        full_script = os.path.join(work_dir, script_path)
        if not os.path.isfile(full_script):
            return {"ok": False, "stdout": "", "stderr": f"Script not found: {full_script}"}

        env = os.environ.copy()
        for k, v in params.items():
            env[str(k).upper()] = str(v)

        if script_path.endswith(".ipynb"):
            # Notebook 模式：papermill 执行 .ipynb
            out_path = full_script.replace(".ipynb", "_out.ipynb")
            # -k python3: 空 notebook（无 kernelspec）时 papermill 会抛
            # "No kernel name found in notebook and no override provided."，
            # 显式指定默认 kernel 兜底，避免空白 notebook 直接把作业打到 failed
            cmd = ["papermill", full_script, out_path, "-k", "python3"]
            for k, v in params.items():
                cmd.extend(["-p", str(k), str(v)])
            r = subprocess.run(cmd, capture_output=True, text=True, timeout=600, cwd=work_dir)
            outputs = ""
            if os.path.exists(out_path):
                try:
                    nb = json.load(open(out_path))
                    for cell in nb.get("cells", []):
                        for out in cell.get("outputs", []):
                            txt = "".join(out.get("text", [])) if "text" in out else out.get("data", {}).get("text/plain", "")
                            if txt.strip():
                                outputs += txt + "\n"
                except Exception:
                    pass
            return {"ok": r.returncode == 0, "stdout": outputs or r.stdout[-2000:], "stderr": r.stderr[-2000:]}
        else:
            # Script 模式：python 直接执行 .py
            r = subprocess.run(
                ["python", full_script],
                capture_output=True, text=True, timeout=600,
                cwd=os.path.dirname(full_script),
                env=env,
            )
            return {
                "ok": r.returncode == 0,
                "stdout": r.stdout[-4000:],
                "stderr": r.stderr[-4000:],
            }

    # ---- 兜底：没有选具体文件时，用 papermill 跑默认 notebook ----
    full_path = os.path.join(work_dir, path)
    out_path = full_path.replace(".ipynb", "_out.ipynb")
    cmd = ["papermill", full_path, out_path, "-k", "python3"]
    for k, v in params.items():
        cmd.extend(["-p", str(k), str(v)])
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=600, cwd=work_dir)
    outputs = ""
    if os.path.exists(out_path):
        try:
            nb = json.load(open(out_path))
            for cell in nb.get("cells", []):
                for out in cell.get("outputs", []):
                    txt = "".join(out.get("text", [])) if "text" in out else out.get("data", {}).get("text/plain", "")
                    if txt.strip():
                        outputs += txt + "\n"
        except Exception:
            pass
    return {"ok": r.returncode == 0, "stdout": outputs or r.stdout[-2000:], "stderr": r.stderr[-2000:]}
