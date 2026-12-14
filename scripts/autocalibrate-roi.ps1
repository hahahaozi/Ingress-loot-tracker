<#
.SYNOPSIS
  扫带自校准：在画面上扫若干候选横带，用 OCR 结果的「物品模式密度」打分，自动找出掉落面板的位置。

.DESCRIPTION
  为什么需要它：面板位置由游戏 UI 的 dp 布局 + 状态栏/导航栏安全区共同决定，
  不是单纯的屏幕百分比。换机型/换宽高比/换游戏 UI 缩放后，写死的比例 ROI 会切偏，
  切掉标题或首行。

  做法（不需要知道面板长什么样）：
    1. 在纵向 [TopPct, BottomPct] 区间内，以 StepPct 为步长扫候选带；
    2. 每条带按「整带」跑一次 OCR（不分区，列粘连不影响打分）；
    3. 用正则数出该带里出现多少个 `L<数字>`（等级）与 `x<数字>`（数量）——面板里这两个模式密集；
    4. 取得分最高的带，再按带内几何派生出「标题 + 左列 + 右列」三分区 ROI；
    5. 输出可直接喂给探针的 roiSpec。

  典型用途：换手机后跑一次，把输出的 roiSpec 记下来即可。

.PARAMETER Image
  本地图片路径（整屏截图）。

.PARAMETER DeviceFile
  推到手机上的文件名，默认沿用原名。

.PARAMETER TopPct / BottomPct / BandPct / StepPct
  扫描参数（百分比）。

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\autocalibrate-roi.ps1 -Image captures\hack\245a90b9-6ee5-4d2c-b060-5f465556e75b.png
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Image,
    [string]$DeviceFile = '',
    [double]$TopPct = 14,
    [double]$BottomPct = 74,
    [double]$BandPct = 16,
    [double]$StepPct = 4
)

$ErrorActionPreference = 'Continue'
$root = Split-Path -Parent $PSScriptRoot
$imgPath = if ([System.IO.Path]::IsPathRooted($Image)) { $Image } else { Join-Path $root $Image }
if (-not (Test-Path $imgPath)) { throw "图片不存在：$imgPath" }

$localEnv = Join-Path $PSScriptRoot 'local-env.ps1'
if (Test-Path $localEnv) { . $localEnv }
$adb = if ($env:ANDROID_HOME) { Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe' }
       elseif ($LocalAdb) { $LocalAdb }
       else { 'adb' }
$pkg = 'io.loottracker.ingress'
$devDir = "/sdcard/Android/data/$pkg/files/probe"
$devFrames = "$devDir/frames"
if (-not $DeviceFile) { $DeviceFile = [System.IO.Path]::GetFileName($imgPath) }
# 探针只扫 *.png
if ($DeviceFile -notmatch '\.png$') { $DeviceFile = [System.IO.Path]::GetFileNameWithoutExtension($DeviceFile) + '.png' }

Write-Host "=== 准备：把图片推到手机 ==="
& $adb shell "rm -rf $devFrames" | Out-Null
& $adb shell "mkdir -p $devFrames" | Out-Null
& $adb push $imgPath "$devFrames/$DeviceFile" | Out-Null
Write-Host ("  设备上: $devFrames/$DeviceFile")

function Invoke-OcrBand([double]$top, [double]$h) {
    $spec = ('{0:N4},{1:N4},{2:N4},{3:N4}' -f 0, ($top / 100), 1, (($top + $h) / 100))
    & $adb shell "am start -n $pkg/.ProbeActivity -e auto ocr_all -e roiSpec '$spec'" 2>&1 | Out-Null
    # 等 OCR 完成
    for ($i = 0; $i -lt 30; $i++) {
        Start-Sleep -Milliseconds 400
        $log = (& $adb logcat -d -s M0_PROBE:V 2>&1) -join "`n"
        if ($log -match 'ocr batch finished') { break }
    }
    $ocrTxt = "$devFrames/ocr/" + ($DeviceFile -replace '\.png$', '') + ".roi.ocr.txt"
    $txt = (& $adb shell "cat $ocrTxt" 2>&1) -join "`n"
    return $txt
}

Write-Host ""
Write-Host "=== 扫带中（每条带跑一次 OCR）===" -ForegroundColor Cyan
$results = New-Object System.Collections.Generic.List[object]
$top = $TopPct
while ($top -le $BottomPct) {
    & $adb logcat -c 2>&1 | Out-Null
    $txt = Invoke-OcrBand -top $top -h $BandPct
    $levels = ([regex]::Matches($txt, '(?i)L\s*\d')).Count
    $counts = ([regex]::Matches($txt, '(?i)x\s*\d')).Count
    $chars = $txt.Length
    $score = $levels + $counts
    $results.Add([pscustomobject]@{
            top = $top; height = $BandPct; levels = $levels; counts = $counts; score = $score; chars = $chars
        })
    Write-Host ("  top={0,5:N1}%  L命中={1,2}  x命中={2,2}  得分={3,2}  文本{4}字" -f $top, $levels, $counts, $score, $chars)
    $top += $StepPct
}

Write-Host ""
Write-Host "=== 得分排行 ===" -ForegroundColor Cyan
$ranked = $results | Sort-Object -Property score -Descending
$ranked | Select-Object -First 5 | Format-Table -AutoSize

$best = $ranked[0]
if ($best.score -le 0) {
    Write-Host "!! 没有任何候选带识别出物品模式，这张图可能不是面板截图" -ForegroundColor Red
    return
}

# 由最佳带派生三分区 ROI：标题带在面板顶部 0~24%，正文左右两列在 24%~100%
$bandT = $best.top / 100.0
$bandB = ($best.top + $best.height) / 100.0
$bandH = $bandB - $bandT
$hdrTop = $bandT
$hdrBot = $bandT + $bandH * 0.24
$bodyTop = $hdrBot
$bodyBot = $bandB
$spec = ("{0:N4},{1:N4},{2:N4},{3:N4};{4:N4},{5:N4},{6:N4},{7:N4};{8:N4},{9:N4},{10:N4},{11:N4}" -f `
        0.10, $hdrTop, 0.90, $hdrBot, `
        0.02, $bodyTop, 0.51, $bodyBot, `
        0.49, $bodyTop, 0.98, $bodyBot)

Write-Host ""
Write-Host "=== 校准结果 ===" -ForegroundColor Green
Write-Host ("  面板纵向区间: {0:N1}% ~ {1:N1}%  （得分 {2}）" -f $best.top, ($best.top + $best.height), $best.score)
Write-Host ("  三分区 roiSpec: {0}" -f $spec)
Write-Host ""
Write-Host "  用法：adb shell am start -n $pkg/.ProbeActivity -e auto ocr_all -e roiSpec '<上面的串>'" -ForegroundColor Yellow
