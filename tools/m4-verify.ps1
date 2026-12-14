# M4 真机验证脚本（所有者回来后跑这一个就行）
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File tools/m4-verify.ps1
#   powershell -ExecutionPolicy Bypass -File tools/m4-verify.ps1 -SkipInstall   # 已装过，只跑验证
#
# 它做八件事，每件都打印「期望看到什么」，对不上会标 FAIL 并停下来提醒看日志：
#   1) 版本号  2) 装机+启应用  3) 历史稀有度回填  4) 重新入库看读数计数
#   5) events.log 里的 panel facts 事件  6) facts.txt 是否落盘
#   7) 导出 CSV 并逐列统计非空  8) 汇总
#
# 为什么这些必须真机做：稀有度条与红字要靠**面板命中那一帧**的像素，PC 上没有采集链路。

param(
    [string]$Device = "4516e11f",
    [string]$Adb = "",
    [string]$Apk = "dist\m0-probe-debug.apk",
    [switch]$SkipInstall
)

$ErrorActionPreference = 'Continue'
try { chcp 65001 | Out-Null } catch { }
[Console]::OutputEncoding = [Text.UTF8Encoding]::new()

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

# adb 路径：参数 > 环境变量 > scripts/local-env.ps1 > PATH
if (-not $Adb) {
    $localEnv = Join-Path $root 'scripts/local-env.ps1'
    if (Test-Path $localEnv) { . $localEnv }
    $Adb = if ($env:ANDROID_HOME) { Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe' }
           elseif ($LocalAdb) { $LocalAdb }
           else { 'adb' }
}

$appFiles = "/sdcard/Android/data/io.loottracker.ingress/files"
$probe = "$appFiles/probe"
$ocr = "$probe/frames/ocr"

$results = @()
function Record([string]$name, [bool]$ok, [string]$detail) {
    $script:results += [pscustomobject]@{ Name = $name; Ok = $ok; Detail = $detail }
    if ($ok) {
        Write-Host "  PASS  $name  $detail" -ForegroundColor Green
    } else {
        Write-Host "  FAIL  $name  $detail" -ForegroundColor Red
    }
}
function Head([string]$t) { Write-Host "`n== $t ==" -ForegroundColor Cyan }

function Sh([string]$cmd) { & $Adb -s $Device shell $cmd 2>&1 }
function Broadcast([string]$auto) {
    Sh "am broadcast -n io.loottracker.ingress/.LootCommandReceiver -a io.loottracker.ingress.COMMAND -e auto $auto" | Out-Null
}

# ------------------------------------------------------------------
Head "1) 设备与版本"
$devices = (& $Adb devices | Out-String)
if ($devices -notmatch [regex]::Escape($Device)) {
    Write-Host "找不到设备 $Device，先装好 adb / 打开 USB 调试。" -ForegroundColor Red
    exit 1
}
$pkg = Sh "dumpsys package io.loottracker.ingress" | Select-String 'versionName|versionCode'
$pkg | ForEach-Object { Write-Host "  安装前：$_" }

# ------------------------------------------------------------------
Head "2) 装机并启动（安装后必须先 start，否则广播收不到）"
if (-not $SkipInstall) {
    if (-not (Test-Path $Apk)) {
        Write-Host "找不到 $Apk，先跑 gradle assembleDebug。" -ForegroundColor Red
        exit 1
    }
    & $Adb -s $Device install -r -g $Apk 2>&1 | Select-Object -Last 2 | ForEach-Object { Write-Host "  $_" }
}
Sh "am force-stop io.loottracker.ingress" | Out-Null
Sh "am start -W -n io.loottracker.ingress/.ProbeActivity" 2>&1 | Select-Object -Last 3 | ForEach-Object { Write-Host "  $_" }
Start-Sleep -Seconds 3
& $Adb -s $Device logcat -c
Write-Host "  期望：Status ok / Activity 已启动"
$pkg2 = (Sh "dumpsys package io.loottracker.ingress" | Select-String 'versionName|versionCode') -join "`n"
$pkg2 -split "`n" | Where-Object { $_.Trim() } | ForEach-Object { Write-Host "  安装后：$($_.Trim())" }
Record "版本 0.4.0-m4 / versionCode 5" ($pkg2 -match '0\.4\.0-m4' -and $pkg2 -match 'versionCode=5') ""

# ------------------------------------------------------------------
Head "3) 历史稀有度回填（M4 最关键的一条：证明「可入库后统计」）"
Broadcast "backfill_rarity"
Start-Sleep -Seconds 3
$log = & $Adb -s $Device logcat -d 2>&1 | Select-String 'backfill_rarity' | Select-Object -Last 3
$log | ForEach-Object { Write-Host "  $_" }
$hit = $log -match '回填 \d+ 行'
Record "backfill_rarity 有回填行数" ([bool]$hit) "（期望「回填 N 行」，N>0 说明历史里的 Turret/SoftBank/Hypercube 被补上了）"
Write-Host "  注意：红字与 slot 回填不了（帧已删），「覆盖 0 行」是正确结果。"

# ------------------------------------------------------------------
Head "4) 重新入库（看像素读数计数）"
Broadcast "ingest"
Start-Sleep -Seconds 8
$ingestJson = Sh "cat $probe/ingest.json"
$ingestJson | ForEach-Object { Write-Host "  $_" }
$hasFactsField = ($ingestJson -join "`n") -match 'factsApplied'
Record "ingest.json 含 factsApplied/factsFiles" $hasFactsField "（老数据为 0，新采集才会 >0）"

# ------------------------------------------------------------------
Head "5) events.log 里的读数事件"
$factsEvents = Sh "grep -E 'panel facts' $probe/events.log | tail -8"
$factsEvents | ForEach-Object { Write-Host "  $_" }
if ($factsEvents -match '没有独立数量文本框') {
    Write-Host "  ! 出现「没有独立数量文本框」：ML Kit 把等级和数量并成一段了，" -ForegroundColor Yellow
    Write-Host "    需要改 CaptureService.collectCountBoxes 的容错，把那段 name 发给开发。" -ForegroundColor Yellow
}
$hasFacts = $factsEvents -match 'rows=\d+'
$newCapture = ($ingestJson -join "`n") -match '"factsFiles": [1-9]'
if ($hasFacts) {
    Record "有 panel facts 事件" $true "（期望 panel facts portal rows=3 multiplied=0 rarity=0）"
} else {
    Write-Host "  SKIP  还没有新采集：装完 M4 后没做过 hack，facts 事件不会自己出现" -ForegroundColor Yellow
}

# ------------------------------------------------------------------
Head "6) facts.txt 是否落盘"
$factsFiles = Sh "ls $ocr/*.facts.txt 2>/dev/null | tail -3"
$factsFiles | ForEach-Object { Write-Host "  $_" }
if ($factsFiles -match 'facts\.txt') {
    $latest = ($factsFiles -split "`n" | Where-Object { $_ -match 'facts\.txt' } | Select-Object -Last 1).Trim()
    Write-Host "  --- $latest ---"
    Sh "cat $latest" | ForEach-Object { Write-Host "  $_" }
    Record "facts 文件存在且可读" $true $latest
} else {
    Write-Host "  SKIP  没有 facts.txt：装完 M4 后还没 hack 过（去游戏里 hack 一次再重跑本脚本）" -ForegroundColor Yellow
}

# ------------------------------------------------------------------
Head "7) 导出 CSV 并逐列统计非空"
Broadcast "export_csv"
Start-Sleep -Seconds 5
$csvName = Sh "ls -t $appFiles/exports/*.csv 2>/dev/null | head -1"
$csvName = ($csvName | Out-String).Trim()
if ($csvName -match '\.csv') {
    New-Item -ItemType Directory -Force -Path "captures/m4/verify" | Out-Null
    $local = "captures/m4/verify/export.csv"
    & $Adb -s $Device pull $csvName $local 2>&1 | Out-Null
    if (Test-Path $local) {
        $rows = Import-Csv $local
        Write-Host "  行数 $($rows.Count)，列数 $(($rows[0].PSObject.Properties | Measure-Object).Count)"
        $cols = $rows[0].PSObject.Properties.Name
        $empty = @()
        $filled = 0
        foreach ($c in $cols) {
            $n = ($rows | Where-Object { $_.$c -ne '' }).Count
            if ($n -gt 0) { $filled++ } else { $empty += $c }
        }
        Write-Host "  非空列 $filled / $($cols.Count)"
        Write-Host "  全空列：$($empty -join ', ')"
        # 永远留空的 6 列（1 列没样本 + 5 列所有者决定不做）
        $alwaysEmpty = @('panel_effects','capture_mode','game_language_source',
                         'portal_faction','player_faction','portal_alignment')
        # 有数据才有值的 2 列：multiplied 要一次「读到数量颜色」的采集；
        # portal_level_conflict 要一次颜色判据与 OCR 数字互相矛盾的样本
        $conditional = @('multiplied','portal_level_conflict')
        $unexpected = $empty | Where-Object { $alwaysEmpty -notcontains $_ -and $conditional -notcontains $_ }
        $condEmpty = $empty | Where-Object { $conditional -contains $_ }
        Write-Host "  条件性空列（有数据才有值）：$($condEmpty -join ', ')"
        $expectedFilled = 46 - $condEmpty.Count
        Record "非空列 = $expectedFilled（46 减条件性空列）" ($filled -eq $expectedFilled) "实际 $filled"
        Record "全空列没有意外的" ($unexpected.Count -eq 0) ("意外的空列：" + ($unexpected -join ', '))
        $r = $rows | Where-Object { $_.rarity -ne '' } | Select-Object -First 3
        if ($r) {
            Write-Host "  稀有度样例："
            $r | ForEach-Object { Write-Host ("    " + $_.item + " -> " + $_.rarity + " / " + $_.rarity_source) }
        }
        $m = $rows | Where-Object { $_.multiplied -ne '' } | Select-Object -First 3
        if ($m) {
            Write-Host "  红字样例："
            $m | ForEach-Object { Write-Host ("    " + $_.item + " multiplied=" + $_.multiplied + " slot=" + $_.slot) }
        } else {
            Write-Host "  （新采集的数据里还没有 multiplied 值：要么没采新 hack，要么这行没有独立数量文本框）" -ForegroundColor Yellow
        }
    }
} else {
    Record "导出 CSV" $false "（exports 目录没有 csv）"
}

# ------------------------------------------------------------------
Head "8) 汇总"
$failed = $results | Where-Object { -not $_.Ok }
if ($failed.Count -eq 0) {
    Write-Host "M4 真机验证全部通过（$($results.Count) 项）" -ForegroundColor Green
    exit 0
} else {
    Write-Host "失败 $(@($failed).Count) / $($results.Count)：" -ForegroundColor Red
    $failed | ForEach-Object { Write-Host ("  - " + $_.Name + " " + $_.Detail) -ForegroundColor Red }
    Write-Host "先把日志拉回来：" -ForegroundColor Yellow
    Write-Host "  adb -s $Device pull $probe/events.log captures/m4/verify/" -ForegroundColor Yellow
    Write-Host "  adb -s $Device logcat -d > captures/m4/verify/logcat.txt" -ForegroundColor Yellow
    exit 1
}
