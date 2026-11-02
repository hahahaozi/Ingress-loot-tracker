<#
.SYNOPSIS
  从 Ingress 截图里自动定位并裁出「掉落/奖励面板」区域。

.DESCRIPTION
  背景：面板是深色半透明卡片，整屏平均亮度和地图几乎一样（都是 luma≈28），
  所以**不能靠亮度阈值找**。本脚本用的是「文字行密度」：

    1. 缩到宽 320 的小图（快且够用）
    2. 取亮像素（luma>140）作为「文字/图标」掩码
    3. 逐行统计亮点占比 → 找出连续多行都有较多亮点的「文字带」
    4. 在文字带内逐列统计 → 得到左右边界
    5. 取面积最大的那条文字带作为面板，外扩一点边距

  这样对整屏截图和已裁切的面板图都能用，不依赖固定分辨率。

.PARAMETER InDir
  输入目录，默认 captures\hack

.PARAMETER OutDir
  输出目录，默认 captures\hack\cropped

.PARAMETER Width
  分析用缩略宽度，默认 320

.PARAMETER Margin
  检测框外扩比例（相对框尺寸），默认 0.03

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\crop-panels.ps1
#>
[CmdletBinding()]
param(
    [string]$InDir = 'captures\hack',
    [string]$OutDir = 'captures\hack\cropped',
    [int]$Width = 320,
    [double]$Margin = 0.03
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing

$root = Split-Path -Parent $PSScriptRoot
$inFull = if ([System.IO.Path]::IsPathRooted($InDir)) { $InDir } else { Join-Path $root $InDir }
$outFull = if ([System.IO.Path]::IsPathRooted($OutDir)) { $OutDir } else { Join-Path $root $OutDir }
New-Item -ItemType Directory -Force -Path $outFull | Out-Null

$files = Get-ChildItem -Path $inFull -File |
    Where-Object { $_.Extension -match '^\.(png|jpg|jpeg|webp)$' } |
    Sort-Object Name
if ($files.Count -eq 0) { throw "输入目录没有图片：$inFull" }

$results = New-Object System.Collections.Generic.List[object]
$idx = 0

foreach ($f in $files) {
    $idx++
    $img = $null
    $small = $null
    try {
        $img = [System.Drawing.Image]::FromFile($f.FullName)
        $sw = [math]::Min($Width, $img.Width)
        $sh = [int]($img.Height * $sw / $img.Width)
        $small = New-Object System.Drawing.Bitmap($sw, $sh, [System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
        $g = [System.Drawing.Graphics]::FromImage($small)
        $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBilinear
        $g.DrawImage($img, 0, 0, $sw, $sh)
        $g.Dispose()

        # 读出缩略图像素
        $rect = New-Object System.Drawing.Rectangle(0, 0, $sw, $sh)
        $data = $small.LockBits($rect, [System.Drawing.Imaging.ImageLockMode]::ReadOnly,
            [System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
        $stride = $data.Stride
        $bytes = New-Object byte[] ($stride * $sh)
        [System.Runtime.InteropServices.Marshal]::Copy($data.Scan0, $bytes, 0, $bytes.Length)
        $small.UnlockBits($data)

        # 亮像素掩码 + 行/列统计
        $rowBright = New-Object int[] $sh
        $luma = New-Object 'double[,]' $sh, $sw
        for ($y = 0; $y -lt $sh; $y++) {
            $rowBase = $y * $stride
            $c = 0
            for ($x = 0; $x -lt $sw; $x++) {
                $o = $rowBase + $x * 3
                $b = $bytes[$o]; $g2 = $bytes[$o + 1]; $r = $bytes[$o + 2]
                $lv = 0.299 * $r + 0.587 * $g2 + 0.114 * $b
                $luma[$y, $x] = $lv
                if ($lv -gt 140) { $c++ }
            }
            $rowBright[$y] = $c
        }

        # 行阈值：亮点占宽度 7% 以上算「有文字」
        $rowThr = [math]::Max(3, [int]($sw * 0.07))
        $runs = New-Object System.Collections.Generic.List[object]
        $y0 = -1
        for ($y = 0; $y -lt $sh; $y++) {
            $on = $rowBright[$y] -ge $rowThr
            if ($on -and $y0 -lt 0) { $y0 = $y }
            elseif (-not $on -and $y0 -ge 0) {
                $runs.Add([pscustomobject]@{ y0 = $y0; y1 = $y - 1; rows = ($y - $y0) })
                $y0 = -1
            }
        }
        if ($y0 -ge 0) { $runs.Add([pscustomobject]@{ y0 = $y0; y1 = $sh - 1; rows = ($sh - $y0) }) }

        # ★ 合并相邻 run：面板内部「文字行 + 行间空隙」属于同一块，
        #   不合并的话每行都会成为独立候选，最后只能抓到一条细带。
        $gapThr = [math]::Max(4, [int]($sh * 0.035))
        $merged = New-Object System.Collections.Generic.List[object]
        foreach ($r in $runs) {
            if ($merged.Count -eq 0) {
                $merged.Add([pscustomobject]@{ y0 = $r.y0; y1 = $r.y1 })
            } else {
                $last = $merged[$merged.Count - 1]
                if (($r.y0 - $last.y1 - 1) -le $gapThr) {
                    $last.y1 = $r.y1
                } else {
                    $merged.Add([pscustomobject]@{ y0 = $r.y0; y1 = $r.y1 })
                }
            }
        }
        foreach ($m in $merged) {
            $m | Add-Member -NotePropertyName rows -NotePropertyValue ($m.y1 - $m.y0 + 1) -Force
        }

        # 面板一般占全图高度的 12%~75%；太薄的（单行）不要，贴底的 HUD 带也不要
        $minRows = [int]($sh * 0.12)
        $maxRows = [int]($sh * 0.75)
        $cands = @($merged | Where-Object {
                $_.rows -ge $minRows -and $_.rows -le $maxRows -and
                ((($_.y0 + $_.y1) / 2) -lt ($sh * 0.85))
            })

        if ($cands.Count -eq 0) {
            # 兜底：整图（对已经裁好的面板图来说，这本来就是正确答案）
            $box = @{ x = 0; y = 0; w = $img.Width; h = $img.Height; conf = 'fallback-full' }
        } else {
            # 取「最高」的那条带（面板是多行卡片；HUD 带通常更薄）
            $best = $cands | Sort-Object -Property rows -Descending | Select-Object -First 1
            # 在带内求左右边界
            $colBright = New-Object int[] $sw
            for ($x = 0; $x -lt $sw; $x++) {
                $c = 0
                for ($y = $best.y0; $y -le $best.y1; $y++) {
                    if ($luma[$y, $x] -gt 140) { $c++ }
                }
                $colBright[$x] = $c
            }
            $colThr = [math]::Max(2, [int](($best.rows) * 0.05))
            $x0 = -1; $x1 = -1
            for ($x = 0; $x -lt $sw; $x++) {
                if ($colBright[$x] -ge $colThr) { if ($x0 -lt 0) { $x0 = $x }; $x1 = $x }
            }
            if ($x0 -lt 0) { $x0 = 0; $x1 = $sw - 1 }

            # 映射回原图 + 外扩
            $sx = $img.Width / $sw
            $sy = $img.Height / $sh
            $px0 = $x0 * $sx; $px1 = ($x1 + 1) * $sx
            $py0 = $best.y0 * $sy; $py1 = ($best.y1 + 1) * $sy
            $mw = ($px1 - $px0) * $Margin
            $mh = ($py1 - $py0) * $Margin
            $px0 = [math]::Max(0, $px0 - $mw); $py0 = [math]::Max(0, $py0 - $mh)
            $px1 = [math]::Min($img.Width, $px1 + $mw); $py1 = [math]::Min($img.Height, $py1 + $mh)
            $box = @{
                x = [int]$px0; y = [int]$py0
                w = [int]($px1 - $px0); h = [int]($py1 - $py0)
                conf = 'detected'
            }
        }

        if ($box.w -lt 40 -or $box.h -lt 20) {
            $box = @{ x = 0; y = 0; w = $img.Width; h = $img.Height; conf = 'fallback-small' }
        }

        # 裁切并保存
        $cropRect = New-Object System.Drawing.Rectangle($box.x, $box.y, $box.w, $box.h)
        $crop = New-Object System.Drawing.Bitmap($box.w, $box.h)
        $g2d = [System.Drawing.Graphics]::FromImage($crop)
        $g2d.DrawImage($img, (New-Object System.Drawing.Rectangle(0, 0, $box.w, $box.h)), $cropRect, [System.Drawing.GraphicsUnit]::Pixel)
        $g2d.Dispose()
        $name = [System.IO.Path]::GetFileNameWithoutExtension($f.Name) + '_panel.png'
        $crop.Save((Join-Path $outFull $name), [System.Drawing.Imaging.ImageFormat]::Png)
        $crop.Dispose()

        $results.Add([pscustomobject]@{
                file   = $f.Name
                out    = $name
                imgW   = $img.Width
                imgH   = $img.Height
                boxX   = $box.x
                boxY   = $box.y
                boxW   = $box.w
                boxH   = $box.h
                conf   = $box.conf
            })
        Write-Host ("[{0}/{1}] {2} -> {3} ({4}x{5} @ {6},{7}) {8}" -f $idx, $files.Count, $f.Name, $name, $box.w, $box.h, $box.x, $box.y, $box.conf)
    } catch {
        Write-Warning ("跳过 {0}: {1}" -f $f.Name, $_.Exception.Message)
    } finally {
        if ($small) { $small.Dispose() }
        if ($img) { $img.Dispose() }
    }
}

$csv = Join-Path $outFull '_panels.csv'
$results | Export-Csv -Path $csv -NoTypeInformation -Encoding UTF8
Write-Host ''
Write-Host ("完成 {0} 张，输出目录：{1}" -f $results.Count, $outFull) -ForegroundColor Green
Write-Host ("清单：{0}" -f $csv) -ForegroundColor Green
