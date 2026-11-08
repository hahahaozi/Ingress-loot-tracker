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
    [string]$Adb = "C:\SoftData\toolchains\android-sdk\platform-tools\adb.exe",
    [string]$Apk = "dist\m0-probe-debug.apk",
    [switch]$SkipInstall
)

$ErrorActionPreference = 'Continue'
try { chcp 65001 | Out-Null } catch { }
[Console]::OutputEncoding = [Text.UTF8Encoding]::new()

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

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
$devices = & $Adb devices
if ($devices -notmatch [regex]::Escape($Device)) {
    Write-Host "找不到设备 $Device，先装好 adb / 打开 USB 调试。" -ForegroundColor Red
    exit 1
}
$pkg = Sh "dumpsys package io.loottracker.ingress" | Select-String 'versionName|versionCode'
$pkg | ForEach-Object { Write-Host "  $_" }
$vOk = ($pkg -join "`n") -match '0\.4\.0-m4' -and ($pkg -join "`n") -match 'versionCode=5'
Record "版本 0.4.0-m4 / 5" $vOk "（装完再看一次）"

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
Record "有 panel facts 事件" ([bool]$hasFacts) "（期望 panel facts portal rows=3 multiplied=0 rarity=0）"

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
    Record "facts 文件存在且可读" $false "（还没采集过新 hack 就是空的；先 hack 一次再看）"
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
        $expectEmpty = @('panel_effects','capture_mode','game_language_source',
                         'portal_faction','player_faction','portal_alignment')
        $unexpected = $empty | Where-Object { $expectEmpty -notcontains $_ }
        Record "非空列 = 46" ($filled -eq 46) "实际 $filled"
        Record "全空列只有预期的 6 列" ($unexpected.Count -eq 0) ("意外的空列：" + ($unexpected -join ', '))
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
