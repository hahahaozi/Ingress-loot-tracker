# 一键离线回归：编译纯 Java 类并跑所有离线检查
#
# 用法：powershell -ExecutionPolicy Bypass -File tools/check-all.ps1
# 退出码：0 = 全部通过；1 = 有失败项
$ErrorActionPreference = 'Continue'
try { chcp 65001 | Out-Null } catch { }
[Console]::OutputEncoding = [Text.UTF8Encoding]::new()

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root
# 本机 JDK 路径：环境变量优先，其次 scripts/local-env.ps1（不进版本库）
$localEnv = Join-Path $root 'scripts/local-env.ps1'
if (Test-Path $localEnv) { . $localEnv }
if (-not $env:JAVA_HOME -and $LocalJdkHome) { $env:JAVA_HOME = $LocalJdkHome }
if (-not $env:JAVA_HOME) {
    Write-Host '需要 JDK 17：设 JAVA_HOME，或在 scripts/local-env.ps1 里填 $LocalJdkHome（模板 local-env.example.ps1）' -ForegroundColor Red
    exit 1
}
$javac = "$env:JAVA_HOME\bin\javac.exe"
$java = "$env:JAVA_HOME\bin\java.exe"
$out = Join-Path $root 'build\tools'

# 只编译纯 Java 的类（依赖 android.* 的由 Gradle 负责，这里引不到）
$pureJava = @(
    'GlyphGrid', 'GlyphDetector', 'GlyphTable', 'GlyphStrokeReader',
    'PanelParser', 'ItemCatalog', 'HackFrame', 'HackRecord', 'HackGrouper',
    'CsvExporter', 'AppInfo', 'ResultPageReader', 'HackContext', 'CommandVocab', 'CommandLog',
    'RarityCatalog', 'GearColorReader', 'PanelFacts', 'GearCountBoxes',
    'StatsRange', 'ChartSeries'
)
$appSrc = $pureJava | ForEach-Object {
    Join-Path $root "app/src/main/java/io/loottracker/ingress/$_.java"
}
$tools = Get-ChildItem 'tools/*.java' | ForEach-Object { $_.FullName }

Write-Host "== 编译 ==" -ForegroundColor Cyan
$compileOut = & $javac -encoding UTF-8 -d $out @($appSrc + $tools) 2>&1 | Out-String
if ($LASTEXITCODE -ne 0) {
    Write-Host "编译失败：" -ForegroundColor Red
    Write-Host ($compileOut -split "`n" | Select-Object -First 10 | Out-String)
    exit 1
}

$results = @()
function Run-Check([string]$name, [string]$mainClass, [string[]]$mainArgs) {
    $callArgs = @('-cp', $out, $mainClass) + $mainArgs
    & $java @callArgs 2>&1 | Out-Null
    $code = $LASTEXITCODE
    $ok = ($code -eq 0)
    $script:results += [pscustomobject]@{ Name = $name; Ok = $ok; Code = $code }
    if ($ok) {
        Write-Host "  PASS  $name" -ForegroundColor Green
    } else {
        Write-Host "  FAIL  $name (exit=$code)" -ForegroundColor Red
    }
}

Write-Host "`n== 检查 ==" -ForegroundColor Cyan
Run-Check '归组（D4e 现场 8 hack / 28 原始 / 20 奖励）' 'GrouperCheck' @('captures/m0/ocr-eval/D4e', '8', '28', '20')
Run-Check '归组（同一奖励面板不重复建记录）' 'GrouperCheck' @('captures/synth-drop/ocr', '0', '0', '2')
Run-Check 'CSV 导出（iOS v1 / 52 列）' 'CsvCheck' @()
Run-Check '画符识别机制（几何 / 边集）' 'GlyphCheck' @()
Run-Check '画符全量准确性（142 个画符）' 'GlyphAccuracy' @('captures/glyph-data')
Run-Check '符阵检测（正负样本）' 'GlyphDetectCheck' @('captures/detect-samples')
Run-Check '矩阵配置不变量（16 项）' 'MatrixCheck' @()
Run-Check '连续 10 次 hack 关联（真值构造）' 'AssocCheck' @()
Run-Check '结果页/门等级解析（M3 样本）' 'ResultPageCheck' @()
Run-Check '面板判据（浮动条 vs 真面板，真机样本）' 'PanelCheck' @()
Run-Check '命令频道 4 词归类（M3-3）' 'CommandCheck' @()
Run-Check '提示屏符格计数（hack_glyph_count）' 'GlyphCountCheck' @()
Run-Check '物品稀有度目录（M4-1）' 'RarityCheck' @()
Run-Check '稀有度斜条 / 数量红字读色（M4-2、M4-3）' 'GearColorCheck' @()
Run-Check '面板像素读数落盘 / 挂载（M4）' 'PanelFactsCheck' @()
Run-Check '数量段定位（真实 OCR 形态，M4）' 'GearCountCheck' @()
Run-Check '统计图表算数（M4.5）' 'ChartCheck' @()
# 合成端到端：需要本地题库（不入库，没有就跳过）
if (Test-Path 'captures/glyph-data/glyph_line.csv') {
    Run-Check '笔画识别合成端到端（142 个画符）' 'StrokeSynthCheck' @('captures/glyph-data', 'captures/synth-glyph')
} else {
    Write-Host '  SKIP  笔画识别合成端到端（缺 captures/glyph-data）' -ForegroundColor Yellow
}

Write-Host "`n== 汇总 ==" -ForegroundColor Cyan
$failed = $results | Where-Object { -not $_.Ok }
if ($failed.Count -eq 0) {
    Write-Host "全部通过（$($results.Count) 项）" -ForegroundColor Green
    exit 0
} else {
    Write-Host "失败 $(@($failed).Count) / $($results.Count)" -ForegroundColor Red
    $failed | ForEach-Object { Write-Host ("  - " + $_.Name) -ForegroundColor Red }
    exit 1
}