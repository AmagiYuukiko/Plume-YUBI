# 真机自动跑分：本地翻译引擎（local-opus / local-nllb）
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File scripts\phone_mt_autotest.ps1 -Engine local-opus
#   powershell -ExecutionPolicy Bypass -File scripts\phone_mt_autotest.ps1 -Engine local-nllb -Model parakeet-0.6b
#
# 做的事：改 shared_prefs 里的 settings_json（开自动翻译 + 指定引擎）→ 开 autotest 标志 →
# 冷启 App → 等内置法语示例跑完（SOURCE_DONE）→ 打印 autotest.txt 里的 FINAL / MT_LOAD / TRANSLATION 行。
#
# 前置：onnx 权重已用 `scripts\push_models_to_phone.ps1 -LocalEngines` 推到手机。

param(
    [ValidateSet("local-opus", "local-nllb")]
    [string]$Engine = "local-opus",
    [string]$Model = "cohere-2b",
    [int]$Threads = 4,
    [int]$TimeoutSec = 180,
    [string]$Serial = "",
    [string]$Adb = ""
)

$ErrorActionPreference = "Stop"
function Resolve-Adb {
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
    $cands += (Join-Path $PSScriptRoot "..\download\platform-tools\adb.exe")
    foreach ($c in $cands) { if ($c -and (Test-Path $c)) { return $c } }
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    throw "找不到 adb：请用 -Adb <路径> 指定，或设置环境变量 ADB_PATH / ANDROID_HOME / ANDROID_SDK_ROOT，或安装 Android platform-tools 并加入 PATH。"
}
$adb = Resolve-Adb
$tmp = Join-Path $PSScriptRoot "..\logs\adbtmp"
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
$env:TMP = (Resolve-Path $tmp).Path
$env:TEMP = $env:TMP

function Adb {
    param([Parameter(ValueFromRemainingArguments = $true)][string[]]$Cmd)
    # adb 把进度写 stderr（"1 file pushed..."），在 $ErrorActionPreference="Stop" 下会被
    # 当成 NativeCommandError 直接中断脚本，所以这里临时放宽并合并输出。
    $old = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        if ($Serial) { & $adb -s $Serial @Cmd 2>&1 } else { & $adb @Cmd 2>&1 }
    } finally {
        $ErrorActionPreference = $old
    }
}

# 1) 写 settings_json（XML 转义后 push 到 /data/local/tmp，再用 run-as 覆盖）
$settings = [ordered]@{
    modelId          = $Model
    threads          = $Threads
    rollingPreview   = $true
    previewIntervalMs = 500
    minPreviewSec    = 0.6
    vadThreshold     = 0.5
    vadMinSilence    = 0.25
    vadMinSpeech     = 0.25
    vadMaxSpeech     = 20.0
    languageLock     = $true
    language         = "fr"
    prompt           = ""
    autoTranslate    = $true
    targetLang       = "zh"
    geminiModel      = "gemini-2.5-flash"
    translateEngine  = $Engine
    contextSentences = 4
    proxyUrl         = ""
}
$json = ($settings | ConvertTo-Json -Compress)
$esc = $json.Replace("&", "&amp;").Replace("<", "&lt;").Replace(">", "&gt;").Replace('"', "&quot;")
$xml = @"
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <string name="settings_json">$esc</string>
</map>
"@
$local = Join-Path $tmp "french_asr.xml"
[System.IO.File]::WriteAllText($local, $xml, (New-Object System.Text.UTF8Encoding($false)))

# 2) 停机 → 换配置 → 开标志（顺序很重要：先 force-stop，否则 App 会把内存里的旧配置写回去）
Adb shell am force-stop com.yg.frenchasr | Out-Null
Start-Sleep -Seconds 1
Adb push $local /data/local/tmp/french_asr.xml | Out-Null
Adb shell "run-as com.yg.frenchasr mkdir -p shared_prefs" | Out-Null
Adb shell "run-as com.yg.frenchasr cp /data/local/tmp/french_asr.xml shared_prefs/french_asr.xml"
Adb shell "run-as com.yg.frenchasr rm -f files/autotest.txt" | Out-Null
Adb shell "run-as com.yg.frenchasr touch files/autotest.flag" | Out-Null

# 3) 冷启
Adb shell input keyevent KEYCODE_WAKEUP | Out-Null
Adb shell wm dismiss-keyguard | Out-Null
Adb shell am start -n com.yg.frenchasr/.MainActivity | Out-Null
Write-Host "启动完成，engine=$Engine model=$Model threads=$Threads，等待 autotest（最多 $TimeoutSec s）..."

# 4) 等 SOURCE_DONE
$deadline = (Get-Date).AddSeconds($TimeoutSec)
$log = ""
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 4
    $log = (Adb shell "run-as com.yg.frenchasr cat files/autotest.txt" 2>$null) -join "`n"
    if ($log -match "SOURCE_DONE") { break }
}

Write-Host ""
Write-Host "== autotest.txt =="
$log

if ($log -notmatch "TRANSLATION") {
    Write-Host ""
    Write-Host "提示：日志里没有 TRANSLATION 行。可能是本地模型没推上去（先跑 push_models_to_phone.ps1 -LocalEngines），" -ForegroundColor Yellow
    Write-Host "      或者自动翻译没被触发（${Engine} 需要在「云端翻译」卡里选中）" -ForegroundColor Yellow
}

# 5) 截图留档
$png = Join-Path $tmp "mt_$Engine.png"
Adb shell screencap -p /sdcard/_mt.png | Out-Null
Adb pull /sdcard/_mt.png $png | Out-Null
Adb shell rm /sdcard/_mt.png | Out-Null
Write-Host ""
Write-Host "截图：$png"
