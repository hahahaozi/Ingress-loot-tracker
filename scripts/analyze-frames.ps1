<#
.SYNOPSIS
  给 M0 采集帧做自动分诊：算出每帧的亮度/高亮占比，挑出「掉落结果面板」候选帧。

.DESCRIPTION
  Ingress 的主地图是深色星空底（meanLuma 约 25-30），而 hack 掉落 / 结果面板是一大块浅色卡片。
  所以「画面整体变亮 + 高亮像素占比变高」就是面板出现的强特征。

  本脚本把每帧缩到 1/20 再统计（快且够用）：
    - meanLuma   平均亮度 0-255
    - brightFrac 高亮像素（luma>180）占比
    - sizeKB     文件大小（面板帧通常比地图帧小，因为大片纯色）

  输出：按 brightFrac 降序的 CSV + 控制台 Top N。

.PARAMETER Dir
  帧目录，默认 captures\m0\dataset

.PARAMETER Out
  CSV 输出路径，默认 captures\m0\frame-stats.csv

.PARAMETER Top
  控制台打印前多少名，默认 25
#>
[CmdletBinding()]
param(
    [string]$Dir = 'captures\m0\dataset',
    [string]$Out = 'captures\m0\frame-stats.csv',
    [int]$Top = 25
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing

$root = Split-Path -Parent $PSScriptRoot
$dirFull = if ([System.IO.Path]::IsPathRooted($Dir)) { $Dir } else { Join-Path $root $Dir }
$outFull = if ([System.IO.Path]::IsPathRooted($Out)) { $Out } else { Join-Path $root $Out }

$files = Get-ChildItem -Path $dirFull -Filter '*.png' -File | Sort-Object Name
if ($files.Count -eq 0) { throw "目录里没有 PNG：$dirFull" }

$w = 63
$h = 139
$rows = New-Object System.Collections.Generic.List[object]
$i = 0

foreach ($f in $files) {
    $i++
    if ($i % 25 -eq 0) { Write-Host ("  进度 {0}/{1}" -f $i, $files.Count) }
    $img = $null
    $small = $null
    try {
        $img = [System.Drawing.Image]::FromFile($f.FullName)
        $small = New-Object System.Drawing.Bitmap($w, $h, [System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
        $g = [System.Drawing.Graphics]::FromImage($small)
        $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBilinear
        $g.DrawImage($img, 0, 0, $w, $h)
        $g.Dispose()

        $rect = New-Object System.Drawing.Rectangle(0, 0, $w, $h)
        $data = $small.LockBits($rect, [System.Drawing.Imaging.ImageLockMode]::ReadOnly,
            [System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
        $stride = $data.Stride
        $bytes = New-Object byte[] ($stride * $h)
        [System.Runtime.InteropServices.Marshal]::Copy($data.Scan0, $bytes, 0, $bytes.Length)
        $small.UnlockBits($data)

        $sum = 0.0
        $bright = 0L
        $n = 0L
        for ($y = 0; $y -lt $h; $y++) {
            $rowBase = $y * $stride
            for ($x = 0; $x -lt $w; $x++) {
                $o = $rowBase + $x * 3
                $b = $bytes[$o]; $g2 = $bytes[$o + 1]; $r = $bytes[$o + 2]
                $luma = 0.299 * $r + 0.587 * $g2 + 0.114 * $b
                $sum += $luma
                if ($luma -gt 180) { $bright++ }
                $n++
            }
        }
        $rows.Add([pscustomobject]@{
                file       = $f.Name
                meanLuma   = [math]::Round($sum / $n, 2)
                brightFrac = [math]::Round($bright / $n, 4)
                sizeKB     = [math]::Round($f.Length / 1KB, 1)
            })
    } catch {
        Write-Warning ("跳过 {0}: {1}" -f $f.Name, $_.Exception.Message)
    } finally {
        if ($small) { $small.Dispose() }
        if ($img) { $img.Dispose() }
    }
}

$sorted = $rows | Sort-Object -Property brightFrac -Descending
$sorted | Export-Csv -Path $outFull -NoTypeInformation -Encoding UTF8

Write-Host ''
Write-Host ("=== 共 {0} 帧，按高亮占比 Top {1} ===" -f $sorted.Count, $Top) -ForegroundColor Cyan
$sorted | Select-Object -First $Top | Format-Table -AutoSize

Write-Host ''
Write-Host "=== 亮度分布（看有几个峰）===" -ForegroundColor Cyan
$rows | Group-Object { [int]([math]::Floor($_.meanLuma / 20)) * 20 } |
    Sort-Object { [int]$_.Name } |
    ForEach-Object { Write-Host ("  luma {0,3}-{1,3}: {2} 帧" -f $_.Name, ([int]$_.Name + 19), $_.Count) }

Write-Host ''
Write-Host ("CSV: " + $outFull) -ForegroundColor Green
