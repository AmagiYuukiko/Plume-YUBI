# 打交付包：把「可编译工程 + 已构建 APK + 运维脚本 + 文档」压成一个 zip。
# 用法： powershell -ExecutionPolicy Bypass -File scripts\make_handoff_zip.ps1
# 注意：本文件必须保存为 UTF-8 with BOM，否则 PowerShell 5.1 会按 GBK 读中文而报语法错。

param(
    [string]$Repo = (Split-Path -Parent $PSScriptRoot),
    [string]$Version = "1.6.1",
    [string]$Tag = "Yubi"
)

$ErrorActionPreference = "Stop"

$name    = "$Tag-v$Version"
$apkName = "$Tag-arm64-v$Version.apk"
$stage   = Join-Path $Repo "logs\handoff-stage\$name"
$zipPath = Join-Path $Repo "dist\$name-handoff.zip"
$distApk = Join-Path $Repo "dist\$apkName"

if (-not (Test-Path $distApk)) { throw "缺少 APK：$distApk（先跑 :app:assembleDebug 再复制到 dist）" }

# 顶层目录名必须是纯 ASCII：AGP 明确拒绝非 ASCII 工程路径
if ($name -match '[^\x00-\x7F]') { throw "顶层目录名含非 ASCII 字符：$name" }

if (Test-Path $stage) { Remove-Item $stage -Recurse -Force }
New-Item -ItemType Directory -Path $stage -Force | Out-Null

# ---- APK ----
New-Item -ItemType Directory -Path (Join-Path $stage "apk") -Force | Out-Null
Copy-Item $distApk (Join-Path $stage "apk\$apkName")

# ---- 工程源码（排除构建产物与本地缓存）----
$excludeDirs = @('build', '.gradle', '.kotlin', '.idea', '.cxx')
$src = Join-Path $Repo "android-app"
$dst = Join-Path $stage "android-app"
robocopy $src $dst /E /NFL /NDL /NJH /NJS /NP /XD $excludeDirs | Out-Null
if ($LASTEXITCODE -ge 8) { throw "robocopy 失败，exit=$LASTEXITCODE" }
$global:LASTEXITCODE = 0

# ---- 顶层文档 ----
Copy-Item (Join-Path $Repo "HANDOFF.md") $stage
Copy-Item (Join-Path $src "AGENTS.md")   $stage
Copy-Item (Join-Path $src "CHANGELOG.md") $stage

# ---- 运维脚本 ----
New-Item -ItemType Directory -Path (Join-Path $stage "scripts") -Force | Out-Null
foreach ($s in @('push_models_to_phone.ps1', 'phone_mt_autotest.ps1', 'make_handoff_zip.ps1')) {
    Copy-Item (Join-Path $Repo "scripts\$s") (Join-Path $stage "scripts\$s")
}

# ---- 入口说明 ----
$startHere = @"
$name —— 交付包

1. 想先看全貌        -> HANDOFF.md
2. 想直接装到手机    -> apk\$apkName
3. 想改代码          -> android-app\AGENTS.md，按里面的命令构建与测试

两条硬约束：
* 解压路径不能含中文。AGP 会直接报 "Your project path contains non-ASCII characters"。
* 依赖已随包（android-app\app\libs 下的 AAR/jar、app\src\main\jniLibs 下的 .so），
  但 ASR / 翻译模型权重不在包里（数百 MB ~ 2.9 GB），装机后按 App 内指引下载，
  或用 scripts\push_models_to_phone.ps1 从电脑推。
"@
$startHerePath = Join-Path $stage "START-HERE.txt"
[System.IO.File]::WriteAllText($startHerePath, $startHere, (New-Object System.Text.UTF8Encoding($false)))

# ---- 压缩 ----
if (-not (Test-Path (Split-Path -Parent $zipPath))) { New-Item -ItemType Directory -Path (Split-Path -Parent $zipPath) -Force | Out-Null }
if (Test-Path $zipPath) { Remove-Item $zipPath -Force }

Add-Type -AssemblyName System.IO.Compression.FileSystem
[System.IO.Compression.ZipFile]::CreateFromDirectory($stage, $zipPath, [System.IO.Compression.CompressionLevel]::Optimal, $true)

$zip = Get-Item $zipPath
$files = ([System.IO.Compression.ZipFile]::OpenRead($zipPath)).Entries.Count
Write-Output ("zip : {0}" -f $zip.FullName)
Write-Output ("size: {0:N1} MB / {1} files" -f ($zip.Length / 1MB), $files)
Write-Output ("stage kept at: {0}" -f $stage)
