# release.ps1 — 一条命令出一个可发布的版本
#
# 版本号在本仓库散落在 6 个地方（build.gradle.kts / CHANGELOG / AGENTS.md /
# AGENT_STATE.json / README.md / make_handoff_zip.ps1），
# 手改必漏一处，漏了就是「仓库说 1.6.2、APK 里是 1.6.1」。这个脚本把六处一次改齐，
# 然后跑测试、出包、复制到 dist/、把 README 徽章里的体积更新成实际值。
#
# 用法：
#   .\scripts\release.ps1 -Version 1.7.0 -Notes "新增：说话人分离","修复：Canary 切语言崩溃"
#   .\scripts\release.ps1 -Version 1.6.2 -Notes "修复：..." -DryRun      # 只看会改什么
#   .\scripts\release.ps1 -Version 1.7.0 -Code 12                       # 手工指定 versionCode
#
# 约定：
#   - Version 必须是三段 semver，且必须大于当前版本。
#   - versionCode 默认 +1（Android 要求安装包 code 单调递增，否则覆盖安装会失败）。
#   - 脚本只改文件 + 构建，不做 git commit / tag / push，最后的命令由人确认后执行。

param(
    [Parameter(Mandatory = $true)][string]$Version,
    [int]$Code = 0,
    [string[]]$Notes = @(),
    [switch]$SkipBuild,
    [switch]$SkipTests,
    [switch]$DryRun
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
if (-not (Test-Path (Join-Path $root "android-app\app\build.gradle.kts"))) {
    throw "找不到 android-app\app\build.gradle.kts，请在仓库内运行本脚本"
}

$gradleBat = "D:\Android\gradle-8.11.1\bin\gradle.bat"
$jdkHome   = "D:\Android\jdk-21"

# ---------- 文本读写：保持原有 BOM 状态，避免整文件 diff ----------
function Read-Text {
    param([string]$Path)
    $bytes = [System.IO.File]::ReadAllBytes($Path)
    $hasBom = ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF)
    $enc = New-Object System.Text.UTF8Encoding($hasBom)
    $offset = if ($hasBom) { 3 } else { 0 }
    return @{ Text = $enc.GetString($bytes, $offset, $bytes.Length - $offset); Bom = $hasBom }
}

function Write-Text {
    param([string]$Path, [string]$Text, [bool]$Bom)
    $enc = New-Object System.Text.UTF8Encoding($Bom)
    [System.IO.File]::WriteAllText($Path, $Text, $enc)
}

$changes = New-Object System.Collections.ArrayList

function Replace-Pattern {
    param([string]$Path, [string]$Pattern, [string]$Replacement, [string]$Label)

    $full = Join-Path $root $Path
    if (-not (Test-Path $full)) { throw "缺少文件：$Path" }

    # 同一个文件可能被替换多次（build.gradle.kts 有 versionCode 和 versionName 两处）。
    # 必须在上一次的结果上继续改，否则后写的会把先写的覆盖掉——曾经因此出现
    # 「versionName 变成 1.6.2，versionCode 还是 9」这种半成品。
    $prior = @($changes | Where-Object { $_.Path -eq $full })
    if ($prior.Count -gt 0) {
        $text = $prior[$prior.Count - 1].Text
        $bom = $prior[$prior.Count - 1].Bom
    }
    else {
        $f = Read-Text $full
        $text = $f.Text
        $bom = $f.Bom
    }

    $rx = [regex]$Pattern
    $hits = $rx.Matches($text).Count
    if ($hits -eq 0) {
        throw "在 $Path 里找不到 $Label（正则：$Pattern）。脚本中止，避免只改了一半。"
    }
    $new = $rx.Replace($text, $Replacement)
    [void]$changes.Add([pscustomobject]@{ File = $Path; Label = $Label; Hits = $hits; Text = $new; Bom = $bom; Path = $full })
}

# ---------- 读当前版本 ----------
$bgPath = Join-Path $root "android-app\app\build.gradle.kts"
$bg = (Read-Text $bgPath).Text
$curCode = [int]([regex]::Match($bg, 'versionCode\s*=\s*(\d+)').Groups[1].Value)
$curName = [regex]::Match($bg, 'versionName\s*=\s*"([^"]+)"').Groups[1].Value
if (-not $curName) { throw "读不到当前 versionName" }

function Get-Segments([string]$v) {
    $parts = $v.Split(".")
    if ($parts.Count -ne 3) { throw "版本号必须是三段 semver（如 1.6.2），收到：$v" }
    foreach ($p in $parts) { [void][int]$p }   # 顺带校验每段是数字
    return $parts
}

$newSeg = Get-Segments $Version
$curSeg = Get-Segments $curName
$cmp = 0
for ($i = 0; $i -lt 3; $i++) {
    $a = [int]$newSeg[$i]; $b = [int]$curSeg[$i]
    if ($a -gt $b) { $cmp = 1; break }
    if ($a -lt $b) { $cmp = -1; break }
}
if ($cmp -le 0) { throw "新版本 $Version 必须大于当前版本 $curName" }

if ($Code -le 0) { $Code = $curCode + 1 }
if ($Code -le $curCode) { throw "versionCode 必须递增：当前 $curCode，收到 $Code" }

$today = Get-Date -Format "yyyy-MM-dd"
if ($Notes.Count -eq 0) { $Notes = @("- （待补：这一版改了什么）") }
$noteBlock = ($Notes | ForEach-Object { if ($_ -match '^\s*[-*]') { $_ } else { "- $_" } }) -join "`r`n"

Write-Host ""
Write-Host "发布计划" -ForegroundColor Cyan
Write-Host "  版本   $curName (code $curCode)  ->  $Version (code $Code)"
Write-Host "  日期   $today"
Write-Host "  测试   $(if ($SkipTests) { '跳过' } else { '运行 testDebugUnitTest' })"
Write-Host "  构建   $(if ($SkipBuild) { '跳过' } else { '运行 assembleDebug 并复制到 dist/' })"
Write-Host ""

# ---------- 改六处 ----------
Replace-Pattern "android-app\app\build.gradle.kts" 'versionCode\s*=\s*\d+' "versionCode = $Code" "versionCode"
Replace-Pattern "android-app\app\build.gradle.kts" 'versionName\s*=\s*"[^"]+"' "versionName = `"$Version`"" "versionName"
Replace-Pattern "android-app\AGENTS.md" '`\d+\.\d+\.\d+`（versionCode \d+）' "``$Version``（versionCode $Code）" "AGENTS.md 当前版本"
Replace-Pattern "android-app\docs\AGENT_STATE.json" '"versionName":\s*"[^"]+"' "`"versionName`": `"$Version`"" "AGENT_STATE versionName"
Replace-Pattern "android-app\docs\AGENT_STATE.json" '"versionCode":\s*\d+' "`"versionCode`": $Code" "AGENT_STATE versionCode"
Replace-Pattern "scripts\make_handoff_zip.ps1" '\[string\]\$Version = "\d+\.\d+\.\d+"' "[string]`$Version = `"$Version`"" "handoff 脚本默认版本"

# CHANGELOG 插到第一个二级标题之前
$clPath = Join-Path $root "android-app\CHANGELOG.md"
$cl = Read-Text $clPath
$mHead = [regex]::Match($cl.Text, '(?m)^## ')
if (-not $mHead.Success) { throw "CHANGELOG.md 里没有二级标题，无法定位插入点" }
$entry = "## $Version — $today（versionCode $Code）`r`n`r`n$noteBlock`r`n`r`n"
$clNew = $cl.Text.Insert($mHead.Index, $entry)
[void]$changes.Add([pscustomobject]@{ File = "android-app\CHANGELOG.md"; Label = "插入新版本节"; Hits = 1; Text = $clNew; Bom = $cl.Bom; Path = $clPath })

# ---------- 应用（或演练）----------
foreach ($c in $changes) {
    if ($DryRun) {
        Write-Host ("[dry] {0,-42} {1} 处：{2}" -f $c.File, $c.Hits, $c.Label) -ForegroundColor DarkGray
    }
    else {
        Write-Text -Path $c.Path -Text $c.Text -Bom $c.Bom
        Write-Host ("[改] {0,-42} {1} 处：{2}" -f $c.File, $c.Hits, $c.Label) -ForegroundColor Green
    }
}
if ($DryRun) {
    Write-Host ""
    Write-Host "演练结束，没有写入任何文件。去掉 -DryRun 实际执行。" -ForegroundColor Yellow
    return
}

# ---------- 测试 + 构建 ----------
if (-not $SkipBuild) {
    if (-not (Test-Path $gradleBat)) { throw "找不到 Gradle：$gradleBat" }
    $taskList = if ($SkipTests) { " :app:assembleDebug" } else { " :app:testDebugUnitTest :app:assembleDebug" }
    Write-Host ""
    Write-Host "构建中：$($taskList.Trim())" -ForegroundColor Cyan

    # 不要用 & 直接调用 gradle.bat，也不要让它的 stdout 走 PowerShell 管道：
    # 在 Gradle daemon 场景下输出管道会一直挂着，脚本干完活却不退出（实测卡过十几分钟）。
    # 这里把 stdout/stderr 重定向到文件，用 cmd.exe /c 同步执行，退出码稳定、日志可回看。
    $buildLog = Join-Path $root "logs\release-build.log"
    New-Item -ItemType Directory -Force -Path (Split-Path $buildLog) | Out-Null
    $cmdLine = "`"$gradleBat`" `"-Dorg.gradle.java.home=$jdkHome`" -p `"$(Join-Path $root 'android-app')`"$taskList > `"$buildLog`" 2>&1"
    & cmd.exe /c $cmdLine
    $buildCode = $LASTEXITCODE
    if (Test-Path $buildLog) {
        Get-Content $buildLog -Encoding Default -Tail 12 | ForEach-Object { Write-Host "  $_" -ForegroundColor DarkGray }
    }
    if ($buildCode -ne 0) {
        throw "Gradle 退出码 $buildCode，版本号已改但包没出。完整日志：$buildLog"
    }

    $apk = Join-Path $root "android-app\app\build\outputs\apk\debug\app-debug.apk"
    if (-not (Test-Path $apk)) { throw "构建成功但找不到 $apk" }
    $dist = Join-Path $root "dist"
    if (-not (Test-Path $dist)) { New-Item -ItemType Directory -Path $dist | Out-Null }
    $out = Join-Path $dist "Yubi-arm64-v$Version.apk"
    Copy-Item $apk $out -Force
    $mb = [math]::Round((Get-Item $out).Length / 1MB, 1)

    # README 徽章里的体积跟着实际包走
    $readmePath = Join-Path $root "README.md"
    $rd = Read-Text $readmePath
    $rxMb = [regex]'APK-[\d.]+%20MB'
    if ($rxMb.IsMatch($rd.Text)) {
        Write-Text -Path $readmePath -Text $rxMb.Replace($rd.Text, "APK-$mb%20MB") -Bom $rd.Bom
        Write-Host ("[改] {0,-42} 徽章体积 -> {1} MB" -f "README.md", $mb) -ForegroundColor Green
    }
    Write-Host ""
    Write-Host "APK: $out  ($mb MB)" -ForegroundColor Green
}

# ---------- 下一步 ----------
Write-Host ""
Write-Host "下一步（确认无误后手工执行）：" -ForegroundColor Cyan
Write-Host "  git add -A"
Write-Host "  git commit -m `"release: v$Version`""
Write-Host "  git tag -a v$Version -m `"v$Version`""
Write-Host "  git push origin main --tags"
Write-Host ""
Write-Host "然后到 GitHub 建 Release（tag 选 v$Version），把 dist\Yubi-arm64-v$Version.apk 作为附件传上去，"
Write-Host "Release 说明直接从 CHANGELOG.md 顶部那一节复制。"
Write-Host ""
if (-not $SkipBuild) {
    Write-Host "装机验证：adb install -r `"$out`"" -ForegroundColor DarkGray
}
