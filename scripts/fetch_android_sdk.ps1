# 下载 Android SDK 三件套（platform-tools / build-tools 34.0.0 / platforms;android-35）
# 不用 cmdline-tools + sdkmanager：dl.google.com 单连接只有 ~150KB/s，改走本地多连接下载器。
param(
    [string]$Root = "",          # 项目根目录（默认脚本所在目录的上一级）
    [string]$Sdk = "",           # Android SDK 目录；默认 ANDROID_HOME / ANDROID_SDK_ROOT / <root>\android-sdk
    [string]$Python = ""         # Python 解释器；默认 YUBI_PYTHON 或 <root>\.venv\Scripts\python.exe 或 PATH
)

$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($Root)) { $Root = Split-Path -Parent $PSScriptRoot }
$root = (Resolve-Path $Root).Path
$dl   = Join-Path $root "download"

if ([string]::IsNullOrWhiteSpace($Sdk)) {
    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) { $Sdk = $env:ANDROID_HOME }
    elseif (-not [string]::IsNullOrWhiteSpace($env:ANDROID_SDK_ROOT)) { $Sdk = $env:ANDROID_SDK_ROOT }
    else { $Sdk = Join-Path $root "android-sdk" }
}
$sdk = $Sdk

if ([string]::IsNullOrWhiteSpace($Python)) {
    if (-not [string]::IsNullOrWhiteSpace($env:YUBI_PYTHON)) { $Python = $env:YUBI_PYTHON }
    else {
        $venvPy = Join-Path $root ".venv\Scripts\python.exe"
        if (Test-Path $venvPy) { $Python = $venvPy }
        else {
            $cmd = Get-Command python -ErrorAction SilentlyContinue
            if (-not $cmd) { $cmd = Get-Command py -ErrorAction SilentlyContinue }
            if ($cmd) { $Python = $cmd.Source }
        }
    }
}
if ([string]::IsNullOrWhiteSpace($Python) -or -not (Test-Path $Python)) {
    throw "找不到 Python 解释器：请用 -Python <路径> 指定，或设置环境变量 YUBI_PYTHON，或安装 Python 并加入 PATH。"
}
$py = $Python
$dlScript = Join-Path $PSScriptRoot "_dl2.py"
if (-not (Test-Path $dlScript)) { throw "找不到下载脚本：$dlScript" }
$dlDir = Split-Path -Parent $dlScript
New-Item -ItemType Directory -Force -Path $sdk, "$sdk\build-tools", "$sdk\platforms", $dl | Out-Null

$items = @(
    @{ name = "platform-tools"; url = "https://dl.google.com/android/repository/platform-tools-latest-windows.zip"; zip = "platform-tools.zip"; target = "$sdk\platform-tools" },
    @{ name = "build-tools";    url = "https://dl.google.com/android/repository/build-tools_r34-windows.zip";        zip = "build-tools.zip";    target = "$sdk\build-tools\34.0.0" },
    @{ name = "platform-35";    url = "https://dl.google.com/android/repository/platform-35_r02.zip";                  zip = "platform-35.zip";    target = "$sdk\platforms\android-35" }
)

foreach ($it in $items) {
    $zipPath = Join-Path $dl $it.zip
    Write-Host "== 下载 $($it.name) =="
    if (-not (Test-Path $zipPath)) {
        & $py $dlScript $it.url $zipPath --conns 16
    }
}

Add-Type -AssemblyName System.IO.Compression.FileSystem
foreach ($it in $items) {
    $zipPath = Join-Path $dl $it.zip
    if (Test-Path $it.target) { Remove-Item $it.target -Recurse -Force }
    $tmp = Join-Path $dl ("x_" + $it.name)
    if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }
    [System.IO.Compression.ZipFile]::ExtractToDirectory($zipPath, $tmp)
    $dirs = Get-ChildItem $tmp -Directory
    $src = if ($dirs.Count -eq 1) { $dirs[0].FullName } else { $tmp }
    New-Item -ItemType Directory -Force -Path (Split-Path $it.target) | Out-Null
    Move-Item $src $it.target
    Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue
    Write-Host "== 就位 $($it.target) =="
}

# 许可证（AGP 校验用）
$lic = Join-Path $sdk "licenses"
New-Item -ItemType Directory -Force -Path $lic | Out-Null
Set-Content -Path "$lic\android-sdk-license" -Value @(
    "8933bad161af4178b1185d1a37fbf41ea5269c55",
    "d56f5187479451eabf01fb78af6dfcb131a6481e",
    "24333f8a63b6825ea9c5514f83c2829b004d1fee"
) -Encoding ascii
Set-Content -Path "$lic\android-sdk-preview-license" -Value "84831b9409646a918e30573bab4c9c91346d8abd" -Encoding ascii

Write-Host "== SDK 结构 =="
Get-ChildItem $sdk | Select-Object Name | Format-Table -AutoSize | Out-String
Write-Host "build-tools: " ((Get-ChildItem "$sdk\build-tools" -Directory).Name -join ",")
Write-Host "platforms:   " ((Get-ChildItem "$sdk\platforms" -Directory).Name -join ",")
Write-Host "aapt2: " (Test-Path "$sdk\build-tools\34.0.0\aapt2.exe")
Write-Host "adb:   " (Test-Path "$sdk\platform-tools\adb.exe")
Write-Host "android.jar: " (Test-Path "$sdk\platforms\android-35\android.jar")
