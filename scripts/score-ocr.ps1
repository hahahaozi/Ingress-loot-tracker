<#
.SYNOPSIS
  把探针导出的 OCR 文本与人工标注（groundtruth.csv）逐字段比对，算准确率。

.DESCRIPTION
  评测口径（三层，越往下越严）：
    - 字段级：等级/数量/物品名 三个字段各自是否出现在「该物品匹配到的那一行 OCR 里」
    - 物品级：该物品的三个字段是否全对
    - 面板级：该面板的所有物品是否全对

  匹配方式：对每件标注物品，在 OCR 文本里找「包含物品名」的那一行作为归属行，
  再在这一行里找 L<等级> 与 x<数量>。宁可判错也不放水（不做模糊纠错，纠错是下一步的事）。

.PARAMETER Truth
  标注 CSV，默认 captures\m0\groundtruth.csv

.PARAMETER OcrDir
  探针导出的 *.ocr.txt 所在目录，默认 captures\m0\ocr-eval

.PARAMETER Out
  明细输出 CSV，默认 captures\m0\ocr-eval\score-detail.csv

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\score-ocr.ps1
#>
[CmdletBinding()]
param(
    [string]$Truth = 'captures\m0\groundtruth.csv',
    [string]$OcrDir = 'captures\m0\ocr-eval',
    [string]$Out = 'captures\m0\ocr-eval\score-detail.csv'
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$truthPath = if ([System.IO.Path]::IsPathRooted($Truth)) { $Truth } else { Join-Path $root $Truth }
$ocrRoot = if ([System.IO.Path]::IsPathRooted($OcrDir)) { $OcrDir } else { Join-Path $root $OcrDir }
$outPath = if ([System.IO.Path]::IsPathRooted($Out)) { $Out } else { Join-Path $root $Out }

function Normalize([string]$s) {
    if ($null -eq $s) { return '' }
    $x = $s -replace '\s+', ''
    $x = $x -replace '（', '(' -replace '）', ')'
    return $x.ToLowerInvariant()
}

# 收集所有 OCR 文本（key = 图片文件名去扩展，value = 全文）
$ocrMap = @{}
foreach ($f in (Get-ChildItem -Path $ocrRoot -Recurse -Filter '*.ocr.txt' -File)) {
    $key = $f.Name -replace '\.roi\.ocr\.txt$', '' -replace '\.ocr\.txt$', ''
    $txt = Get-Content $f.FullName -Raw -Encoding UTF8
    if ($ocrMap.ContainsKey($key)) {
        $ocrMap[$key] += "`n" + $txt
    } else {
        $ocrMap[$key] = $txt
    }
}

$truthRows = Import-Csv $truthPath
if ($truthRows.Count -eq 0) { throw "标注文件为空：$truthPath" }

$detail = New-Object System.Collections.Generic.List[object]
$fieldTotal = 0; $fieldOk = 0
$itemTotal = 0; $itemOk = 0
$panelStats = @{}
# 每条 OCR 行只能被一件物品占用（否则同名物品互相抢行，会产生假失败）
$used = @{}
$curImg = ''

foreach ($row in $truthRows) {
    $imgKey = [System.IO.Path]::GetFileNameWithoutExtension($row.image)
    $ocr = $ocrMap[$imgKey]
    if ($row.image -ne $curImg) {
        $curImg = $row.image
        $used = @{}
    }
    if (-not $ocr) {
        # 没找到对应 OCR（可能文件名对不上），整条记为失败
        $detail.Add([pscustomobject]@{
                image = $row.image; level = $row.item_level; count = $row.item_count; name = $row.item_name
                found = $false; levelOk = $false; countOk = $false; nameOk = $false; line = ''
            })
        $fieldTotal += if ($row.item_level) { 3 } else { 2 }
        $itemTotal++
        continue
    }

    $lines = $ocr -split "`r?`n"
    $normLines = $lines | ForEach-Object { Normalize $_ }

    $nameN = Normalize $row.item_name
    $countN = Normalize ('x' + ($row.item_count -replace '^[xX]', ''))
    $levelN = if ($row.item_level) { Normalize $row.item_level } else { '' }

    # 归属行：在「尚未被占用」的行里，选名称命中且等级/数量命中最多的一行
    $bestIdx = -1
    $bestScore = -1
    for ($i = 0; $i -lt $normLines.Count; $i++) {
        if ($used.ContainsKey($i)) { continue }
        $nl = $normLines[$i]
        if (-not ($nameN -and $nl.Contains($nameN))) { continue }
        $s = 4
        if ($nl.Contains($countN)) { $s += 2 }
        if ($levelN -and $nl.Contains($levelN)) { $s += 1 }
        if ($s -gt $bestScore) { $bestScore = $s; $bestIdx = $i }
    }
    if ($bestIdx -ge 0) { $used[$bestIdx] = $true }

    $line = if ($bestIdx -ge 0) { $lines[$bestIdx].Trim() } else { '' }
    $norm = if ($bestIdx -ge 0) { $normLines[$bestIdx] } else { '' }

    $nameOk = ($bestIdx -ge 0) -and $norm.Contains($nameN)
    $countOk = ($bestIdx -ge 0) -and $norm.Contains($countN)
    $levelOk = $true
    if ($levelN) {
        $levelOk = ($bestIdx -ge 0) -and $norm.Contains($levelN)
    }

    $fields = if ($row.item_level) { 3 } else { 2 }
    $okCount = ($(if ($nameOk) { 1 } else { 0 }) + $(if ($countOk) { 1 } else { 0 }) + $(if ($levelOk) { 1 } else { 0 }))

    $fieldTotal += $fields
    $fieldOk += $okCount
    $itemTotal++
    if ($okCount -eq $fields) { $itemOk++ }

    if (-not $panelStats.ContainsKey($row.image)) {
        $panelStats[$row.image] = [pscustomobject]@{ total = 0; ok = 0; name = $row.panel_header }
    }
    $panelStats[$row.image].total++
    if ($okCount -eq $fields) { $panelStats[$row.image].ok++ }

    $detail.Add([pscustomobject]@{
            image    = $row.image
            level    = $row.item_level
            count    = $row.item_count
            name     = $row.item_name
            found    = ($bestIdx -ge 0)
            levelOk  = $levelOk
            countOk  = $countOk
            nameOk   = $nameOk
            line     = $line
        })
}

$detail | Export-Csv -Path $outPath -NoTypeInformation -Encoding UTF8

Write-Host ''
Write-Host '================ 逐件明细 ================' -ForegroundColor Cyan
$detail | Format-Table -AutoSize

Write-Host ''
Write-Host '================ 面板汇总 ================' -ForegroundColor Cyan
$panelStats.GetEnumerator() | Sort-Object Name | ForEach-Object {
    $v = $_.Value
    Write-Host ("  {0,-42} {1}/{2} 件全对   标题: {3}" -f (Split-Path $_.Key -Leaf), $v.ok, $v.total, $v.name)
}

Write-Host ''
Write-Host '================ 总体准确率 ================' -ForegroundColor Green
Write-Host ("  字段级 : {0}/{1} = {2:N1}%" -f $fieldOk, $fieldTotal, (100.0 * $fieldOk / $fieldTotal))
Write-Host ("  物品级 : {0}/{1} = {2:N1}%   （三个字段全对）" -f $itemOk, $itemTotal, (100.0 * $itemOk / $itemTotal))
Write-Host ("  面板级 : {0}/{1} = {2:N1}%" -f (($panelStats.Values | Where-Object { $_.ok -eq $_.total }).Count), $panelStats.Count,
    (100.0 * (($panelStats.Values | Where-Object { $_.ok -eq $_.total }).Count) / $panelStats.Count))

Write-Host ''
Write-Host ("明细 CSV: " + $outPath) -ForegroundColor Green
