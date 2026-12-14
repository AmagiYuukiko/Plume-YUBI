# parameters
param(
    [string]$Package = "com.yg.frenchasr",
    [string]$Serial = "",
    [string[]]$Models = @(),          # 例如 -Models canary,whisper；留空=推送本地全部已就绪模型
    [switch]$PushArchives,            # 同时推送 .tar.bz2 到 App 的 downloads 目录（App 内需自行解压）
    [switch]$LocalEngines,            # 同时推送端侧翻译模型 models\onnx\{opus-fr-en,opus-en-zh,nllb-600m}
    [switch]$OnlyLocalEngines,        # 只推端侧翻译模型，跳过四个 ASR 模型
    [string]$LocalModels = "",
    [string]$Adb = ""
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)   # 项目根
if ([string]::IsNullOrWhiteSpace($LocalModels)) { $LocalModels = Join-Path $root "models" }

function Find-Adb {
    if (-not [string]::IsNullOrWhiteSpace($Adb)) {
        if (Test-Path $Adb) { return $Adb }
        throw "指定的 -Adb 路径不存在：$Adb"
    }
    $cands = @()
    if (-not [string]::IsNullOrWhiteSpace($env:ADB_PATH)) { $cands += $env:ADB_PATH }
    foreach ($sdkEnv in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)) {
        if (-not [string]::IsNullOrWhiteSpace($sdkEnv)) {
            $cands += (Join-Path $sdkEnv "platform-tools\adb.exe")
            $cands += (Join-Path $sdkEnv "platform-tools/adb")
        }
    }
    if (-not [string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) {
        $cands += (Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe")
    }
    $cands += (Join-Path $root "download\platform-tools\adb.exe")
    foreach ($c in $cands) { if ($c -and (Test-Path $c)) { return $c } }
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    throw "找不到 adb：请用 -Adb <路径> 指定，或设置环境变量 ADB_PATH / ANDROID_HOME / ANDROID_SDK_ROOT，或安装 Android platform-tools 并加入 PATH。"
}

# 与 App 内 ModelSpecs 完全一致的目录名与必需文件
$catalog = @(
    @{ id = "canary";   label = "NVIDIA Canary 180M Flash INT8"; dir = "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8";
       need = @("encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt") },
    @{ id = "qwen";     label = "Qwen3-ASR INT8（0.6B / 1.7B）";
       dirs = @("sherpa-onnx-qwen3-asr-1.7B-int8", "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25");
       need = @("conv_frontend.onnx", "encoder.int8.onnx", "decoder.int8.onnx", "tokenizer") },
    @{ id = "whisper";  label = "Whisper Large-v3-Turbo INT8"; dir = "sherpa-onnx-whisper-turbo";
       need = @("turbo-encoder.int8.onnx", "turbo-decoder.int8.onnx", "turbo-tokens.txt") },
    @{ id = "cohere";   label = "Cohere Transcribe 2B INT8"; dir = "sherpa-onnx-cohere-transcribe-14-lang-int8-2026-04-01";
       need = @("encoder.int8.onnx", "encoder.int8.onnx.data", "decoder.int8.onnx", "tokens.txt") }
)

function Get-ReadyDir($entry) {
    $dirs = if ($entry.dirs) { $entry.dirs } else { @($entry.dir) }
    foreach ($d in $dirs) {
        $p = Join-Path $LocalModels $d
        if (-not (Test-Path $p)) { continue }
        $ok = $true
        foreach ($n in $entry.need) {
            $f = Join-Path $p $n
            if (Test-Path $f -PathType Container) { continue }
            if (-not (Test-Path $f)) { $ok = $false; break }
            if ((Get-Item $f).Length -le 0) { $ok = $false; break }
        }
        if ($ok) { return $p }
    }
    return $null
}

$adbPath = Find-Adb
Write-Host "adb: $adbPath" -ForegroundColor DarkGray

$devArgs = @()
if ($Serial) { $devArgs = @("-s", $Serial) }
$devices = & $adbPath devices | Select-Object -Skip 1 | Where-Object { $_ -match "\sdevice$" }
if (-not $devices) {
    Write-Host "没有检测到已连接并授权的设备。" -ForegroundColor Yellow
    Write-Host "请先：手机开启「开发者选项 → USB 调试」→ 用数据线连接 → 手机上点「允许调试」" -ForegroundColor Yellow
    Write-Host "然后重跑本脚本；或按下面第 5 节用 MTP 手动拷贝。" -ForegroundColor Yellow
    exit 1
}
Write-Host "已连接设备：" -ForegroundColor Green
$devices | ForEach-Object { "  " + $_.Trim() }

$remoteRoot = "/sdcard/Android/data/$Package/files/models"
$remoteDl   = "/sdcard/Android/data/$Package/files/downloads"

$wanted = $catalog
if ($Models.Count -gt 0) {
    $wanted = $catalog | Where-Object { $Models -contains $_.id }
    if (-not $wanted) { throw "未知模型名，可用：" + (($catalog | ForEach-Object { $_.id }) -join ", ") }
}

$plan = @()
foreach ($e in $wanted) {
    $local = Get-ReadyDir $e
    if ($local) {
        $plan += [pscustomobject]@{ entry = $e; dir = $local; size = (Get-ChildItem $local -Recurse -File | Measure-Object Length -Sum).Sum }
    } else {
        Write-Host ("跳过 {0}：本地 models\{1} 不完整" -f $e.label, $(if ($e.dirs) { $e.dirs[0] } else { $e.dir })) -ForegroundColor DarkYellow
    }
}
if ($plan.Count -eq 0 -and -not $LocalEngines) { throw "没有可推送的模型：$LocalModels 下没有完整模型目录" }

if ($plan.Count -gt 0 -and -not $OnlyLocalEngines) {
    Write-Host ""
    Write-Host "将推送以下模型到 $remoteRoot ：" -ForegroundColor Cyan
    $plan | ForEach-Object { "  {0,-34} {1,8:N0} MB  ← {2}" -f $_.entry.label, ($_.size / 1MB), (Split-Path $_.dir -Leaf) }

    & $adbPath @devArgs shell "mkdir -p '$remoteRoot'" | Out-Null
    $t0 = Get-Date
    foreach ($p in $plan) {
        $name = Split-Path $p.dir -Leaf
        Write-Host ""
        Write-Host ("→ adb push {0}" -f $name) -ForegroundColor Green
        # /sdcard/Android/data 在部分机型/系统版本上 adb push 会被拦，失败时提示用 MTP 或 App 内下载
        & $adbPath @devArgs push $p.dir "$remoteRoot/"
        if ($LASTEXITCODE -ne 0) {
            Write-Host "  push 失败：该机型可能禁止 adb 写 Android/data（Android 11+ 部分 ROM）。" -ForegroundColor Yellow
            Write-Host "  替代方案：① App 内「模型管理」直接下载；② 用手机文件管理器/MTP 手动拷贝（手机文件管理器里进入 Android/data/com.yg.frenchasr/files/models）。" -ForegroundColor Yellow
        }
    }
}

# 端侧翻译模型（OPUS-MT 两段级联 / NLLB-600M），只推 int8 权重与词表
if ($LocalEngines) {
    $onnxRoot = Join-Path $LocalModels "onnx"
    $remoteOnnx = "$remoteRoot/onnx"
    $keeps = @("encoder.int8.onnx", "decoder.int8.onnx", "spm_source.json", "spm_target.json",
               "nllb_vocab.txt", "nllb_merges.txt", "nllb_meta.txt")
    $engineList = @(
        @{ name = "opus-fr-en"; label = "OPUS-MT fr→en"; need = @("encoder.int8.onnx", "decoder.int8.onnx", "spm_source.json", "spm_target.json") },
        @{ name = "opus-en-zh"; label = "OPUS-MT en→zh"; need = @("encoder.int8.onnx", "decoder.int8.onnx", "spm_source.json", "spm_target.json") },
        @{ name = "nllb-600m";  label = "NLLB-600M fr→zh"; need = @("encoder.int8.onnx", "decoder.int8.onnx", "nllb_vocab.txt", "nllb_merges.txt") }
    )
    foreach ($e in $engineList) {
        $src = Join-Path $onnxRoot $e.name
        if (-not (Test-Path $src)) { Write-Host ("跳过本地引擎 {0}：{1} 不存在" -f $e.label, $src) -ForegroundColor DarkYellow; continue }
        $missing = $e.need | Where-Object { -not (Test-Path (Join-Path $src $_)) }
        if ($missing) { Write-Host ("跳过本地引擎 {0}：缺少 {1}" -f $e.label, ($missing -join ", ")) -ForegroundColor DarkYellow; continue }
        $files = Get-ChildItem $src -File | Where-Object { $keeps -contains $_.Name }
        $size = ($files | Measure-Object Length -Sum).Sum
        Write-Host ("→ 本地引擎 {0}（{1:N0} MB）" -f $e.label, ($size / 1MB)) -ForegroundColor Green
        & $adbPath @devArgs shell "mkdir -p '$remoteOnnx/$($e.name)'" | Out-Null
        foreach ($f in $files) { & $adbPath @devArgs push $f.FullName "$remoteOnnx/$($e.name)/" | Out-Null }
    }
}

if ($PushArchives) {
    $dl = Join-Path $root "download"
    $archives = Get-ChildItem $dl -Filter "*.tar.bz2" -ErrorAction SilentlyContinue
    if ($archives) {
        & $adbPath @devArgs shell "mkdir -p '$remoteDl'" | Out-Null
        foreach ($a in $archives) {
            Write-Host ("→ adb push {0}" -f $a.Name) -ForegroundColor Green
            & $adbPath @devArgs push $a.FullName "$remoteDl/"
        }
    } else {
        Write-Host "download\ 下没有 .tar.bz2，跳过压缩包推送。" -ForegroundColor DarkYellow
    }
}

$dt = (Get-Date) - $(if ($t0) { $t0 } else { Get-Date })
Write-Host ""
Write-Host ("完成：{0:N1} 秒。请回到 App，「模型管理 → 重新扫描本地目录」即可看到「已就绪」。" -f $dt.TotalSeconds) -ForegroundColor Green
Write-Host "远端路径：$remoteRoot" -ForegroundColor DarkGray
Write-Host ""
Write-Host "若 adb push 被系统拒绝，用 MTP 手动拷贝（无需 root）：" -ForegroundColor Cyan
Write-Host "  1) 数据线连电脑 → 手机下拉通知选「文件传输 / MTP」"
Write-Host "  2) 电脑打开 此电脑\<手机型号>\内部存储\Android\data\$Package\files\models\"
Write-Host "  3) 把整个模型目录（如 sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8）拖进去"
Write-Host "  4) App 里点「重新扫描本地目录」"
