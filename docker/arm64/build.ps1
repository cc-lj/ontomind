# =============================================================
# OntoMind ARM64 (aarch64) 镜像构建 - PowerShell 入口
# 通过 WSL 调用 bash 脚本，方便在 PowerShell 中一键执行
#
# 前置条件:
#   WSL2 已安装，且 WSL 中已配置好 Docker + QEMU
#
# 用法:
#   .\docker\arm64\build.ps1                  # 全量构建
#   .\docker\arm64\build.ps1 -Service oxirs   # 仅构建 OxiRS
#   .\docker\arm64\build.ps1 -Service server  # 仅构建 Server + 前端
#   .\docker\arm64\build.ps1 -Service agent   # 仅构建 Python 服务
#   .\docker\arm64\build.ps1 -NoCache         # 强制重编译
#   .\docker\arm64\build.ps1 -DryRun          # 仅显示构建步骤
# =============================================================

param(
    [switch]$NoCache,
    [switch]$DryRun,
    [string]$Service
)

$ScriptDir = $PSScriptRoot
$ProjectRoot = Split-Path -Parent (Split-Path -Parent $ScriptDir)

$bashArgs = @()

if ($NoCache) { $bashArgs += "--no-cache" }
if ($DryRun)  { $bashArgs += "--dry-run" }
if ($Service) { $bashArgs += "--service"; $bashArgs += $Service }

Push-Location $ProjectRoot
try {
    # wsl 自动将 Windows 当前目录映射为 WSL 路径，无需手动转换
    wsl bash docker/arm64/build.sh $bashArgs
} finally {
    Pop-Location
}
