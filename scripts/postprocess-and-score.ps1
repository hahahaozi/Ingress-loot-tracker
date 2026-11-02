<#
.SYNOPSIS
  对探针导出的原始 OCR 文本做后处理（词表纠错 / 行锚点合并 / 图标噪声剥离），并与人工标注对比算准确率。

.DESCRIPTION
  为什么不直接在 App 里改：这三条规则的阈值需要反复调，先用已有的 OCR 文本在 PC 上迭代最快；
  规则定稿后再原样移植进 Java（PanelParser）。

  处理链（逐行）：
    1. 图标噪声剥离：丢掉第一个 L<数字> 或 x<数字> 之前的所有字符（物品图标会被 OCR 成乱码）
    2. 结构化抽取：L<等级> x<数量> <名称>  /  x<数量> <名称>
    3. 行锚点合并：某行有等级+数量但没有名称时，把紧邻的「纯名称行」接上来
    4. 词表纠错：名称与官方物品词表做编辑距离就近匹配（生僻字识别错误的主要补救手段）

.PARAMETER Truth
  人工标注 CSV

.PARAMETER OcrDir
  探针导出的 *.ocr.txt 目录（可递归）

.PARAMETER VocabCsv
  官方中英物品对照表（参考工程里的 GAME_TEXT_TRANSLATIONS_ALL.csv）

.PARAMETER Out
  解析结果 CSV

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\postprocess-and-score.ps1
#>
[CmdletBinding()]
param(
    [string]$Truth = 'captures\m0\groundtruth.csv',
    [string]$OcrDir = 'captures\m0\ocr-eval',
    [string]$VocabCsv = '_ref\Dynamic-Glyph\Docs\GAME_TEXT_TRANSLATIONS_ALL.csv',
    [string]$Out = 'captures\m0\ocr-eval\parsed.csv'
)

$ErrorActionPreference = 'Continue'
$root = Split-Path -Parent $PSScriptRoot
function Full([string]$p) { if ([System.IO.Path]::IsPathRooted($p)) { $p } else { Join-Path $root $p } }

$truthPath = Full $Truth
$ocrRoot = Full $OcrDir
$vocabPath = Full $VocabCsv
$outPath = Full $Out

# ---------------- 词表 ----------------
$vocab = New-Object System.Collections.Generic.List[string]
if (Test-Path $vocabPath) {
    foreach ($r in (Import-Csv $vocabPath)) {
        $en = ($r.'English (as the game shows it)')
        $zh = ($r.'Simplified Chinese')
        if ($en -and $en.Trim()) { $vocab.Add($en.Trim()) }
        if ($zh -and $zh.Trim()) { $vocab.Add($zh.Trim()) }
    }
}
# 补上对照表没覆盖但实测出现的名称
foreach ($extra in @('Portal Key', 'Power Cube', 'Link Amp', 'Turret', 'Heat Sink', 'Hypercube',
                     'Battle Beacon', 'Apex', 'SoftBank Ultra Link', 'ITO EN Transmuter (+)',
                     'ITO EN Transmuter (-)', 'Kinetic Capsule', '战斗信号灯', '埃癸斯盾',
                     '能量塔护盾', '破甲弹', '储存胶囊', '动能储存胶囊')) {
    if (-not $vocab.Contains($extra)) { $vocab.Add($extra) }
}
$vocab = $vocab | Sort-Object -Unique

function Norm([string]$s) {
    if ($null -eq $s) { return '' }
    $x = $s -replace '\s+', ''
    $x = $x -replace '×', 'x' -replace 'Ｘ', 'x' -replace 'Ｘ', 'x'
    $x = $x -replace '（', '(' -replace '）', ')'
    return $x.ToLowerInvariant()
}

function Levenshtein([string]$a, [string]$b) {
    $n = $a.Length; $m = $b.Length
    if ($n -eq 0) { return $m }
    if ($m -eq 0) { return $n }
    $prev = New-Object int[] ($m + 1)
    $cur = New-Object int[] ($m + 1)
    for ($j = 0; $j -le $m; $j++) { $prev[$j] = $j }
    for ($i = 1; $i -le $n; $i++) {
        $cur[0] = $i
        for ($j = 1; $j -le $m; $j++) {
            $cost = if ($a[$i - 1] -eq $b[$j - 1]) { 0 } else { 1 }
            $v1 = $cur[$j - 1] + 1
            $v2 = $prev[$j] + 1
            $v3 = $prev[$j - 1] + $cost
            $cur[$j] = [math]::Min($v1, [math]::Min($v2, $v3))
        }
        $tmp = $prev; $prev = $cur; $cur = $tmp
    }
    return $prev[$m]
}

$vocabNorm = @{}
foreach ($v in $vocab) { $vocabNorm[(Norm $v)] = $v }

function FixName([string]$name) {
    $n = Norm $name
    if (-not $n) { return @{ name = ''; fixed = $false } }
    if ($vocabNorm.ContainsKey($n)) { return @{ name = $vocabNorm[$n]; fixed = $false } }
    $best = ''
    $bestD = [int]::MaxValue
    foreach ($k in $vocabNorm.Keys) {
        $d = Levenshtein $n $k
        if ($d -lt $bestD) { $bestD = $d; $best = $k }
    }
    $thr = [math]::Max(1, [int][math]::Floor($n.Length / 4))
    if ($bestD -le $thr -and $bestD -gt 0) {
        return @{ name = $vocabNorm[$best]; fixed = $true }
    }
    return @{ name = $name; fixed = $false }
}

# ---------------- 解析单张图的 OCR 文本 ----------------
function ParseOcr([string]$text) {
    $items = New-Object System.Collections.Generic.List[object]
    $lines = ($text -split "`r?`n") | ForEach-Object { $_.Trim() } | Where-Object { $_ -ne '' }

    $pending = $null   # 等待名称补齐的条目
    foreach ($ln in $lines) {
        # 1) 图标噪声剥离：截到第一个 L<数字> 或 x<数字>
        $work = $ln
        $mLevel = [regex]::Match($work, '(?i)L\s*\d')
        if ($mLevel.Success) {
            $work = $work.Substring($mLevel.Index)
        } else {
            $mCnt = [regex]::Match($work, '(?i)x\s*\d')
            if ($mCnt.Success) { $work = $work.Substring($mCnt.Index) }
        }
        $work = $work -replace '\s+', ''

        # 2) 结构化抽取
        $m1 = [regex]::Match($work, '(?i)^L(\d)[x×](\d+)(.*)$')
        $m2 = [regex]::Match($work, '(?i)^[x×](\d+)(.*)$')
        if ($m1.Success) {
            if ($pending) { $items.Add($pending); $pending = $null }
            $pending = [pscustomobject]@{
                level = ('L' + $m1.Groups[1].Value)
                count = ('x' + $m1.Groups[2].Value)
                name  = $m1.Groups[3].Value.Trim()
            }
        } elseif ($m2.Success) {
            if ($pending) { $items.Add($pending); $pending = $null }
            $pending = [pscustomobject]@{
                level = ''
                count = ('x' + $m2.Groups[1].Value)
                name  = $m2.Groups[2].Value.Trim()
            }
        } else {
            # 3) 行锚点合并：上一行缺名称，本行是纯文本 → 接上
            if ($pending -and -not $pending.name -and $work.Length -ge 2) {
                $pending.name = $work
            }
        }
    }
    if ($pending) { $items.Add($pending) }

    # 4) 词表纠错 + 过滤垃圾行
    $fixed = New-Object System.Collections.Generic.List[object]
    foreach ($it in $items) {
        if (-not $it.name -or $it.name.Length -lt 2) { continue }
        $r = FixName $it.name
        $fixed.Add([pscustomobject]@{
                level      = $it.level
                count      = $it.count
                name       = $r.name
                nameRaw    = $it.name
                corrected  = $r.fixed
            })
    }
    return $fixed
}

# ---------------- 汇总 ----------------
$ocrMap = @{}
foreach ($f in (Get-ChildItem -Path $ocrRoot -Recurse -Filter '*.ocr.txt' -File)) {
    $key = $f.Name -replace '\.roi\.ocr\.txt$', '' -replace '\.ocr\.txt$', ''
    $t = Get-Content $f.FullName -Raw -Encoding UTF8
    if ($ocrMap.ContainsKey($key)) { $ocrMap[$key] += "`n" + $t } else { $ocrMap[$key] = $t }
}

$truthRows = Import-Csv $truthPath
$parsedOut = New-Object System.Collections.Generic.List[object]
$fieldTotal = 0; $fieldOk = 0; $itemTotal = 0; $itemOk = 0; $correctedCount = 0
$panelStats = @{}

foreach ($row in $truthRows) {
    $imgKey = [System.IO.Path]::GetFileNameWithoutExtension($row.image)
    if (-not $panelStats.ContainsKey($row.image)) {
        $panelStats[$row.image] = [pscustomobject]@{ total = 0; ok = 0; parsed = (ParseOcr $ocrMap[$imgKey]) }
    }
    $parsed = $panelStats[$row.image].parsed

    $lv = Norm $row.item_level
    $ct = Norm ('x' + ($row.item_count -replace '^[xX]', ''))
    $nm = Norm $row.item_name

    $hit = $null
    foreach ($p in $parsed) {
        if ($p.used) { continue }
        $pn = Norm $p.name
        $okName = ($pn -eq $nm)
        $okLevel = (-not $lv) -or ((Norm $p.level) -eq $lv)
        $okCount = ((Norm $p.count) -eq $ct)
        if ($okName -and $okCount -and $okLevel) { $hit = $p; break }
    }
    # 退回：只按名称匹配（用于统计「错在哪」）
    if (-not $hit) {
        foreach ($p in $parsed) {
            if ($p.used) { continue }
            if ((Norm $p.name) -eq $nm) { $hit = $p; break }
        }
    }

    $okCount2 = $false; $okLevel2 = $false; $okName2 = $false
    if ($hit) {
        $hit | Add-Member -NotePropertyName used -NotePropertyValue $true -Force
        $okName2 = ((Norm $hit.name) -eq $nm)
        $okCount2 = ((Norm $hit.count) -eq $ct)
        $okLevel2 = (-not $lv) -or ((Norm $hit.level) -eq $lv)
        if ($hit.corrected) { $correctedCount++ }
    }

    $fields = if ($row.item_level) { 3 } else { 2 }
    $got = ([int]$okName2 + [int]$okCount2 + $(if ($lv) { [int]$okLevel2 } else { 0 }))
    $fieldTotal += $fields; $fieldOk += $got
    $itemTotal++
    if ($got -eq $fields) { $itemOk++ }
    $panelStats[$row.image].total++
    if ($got -eq $fields) { $panelStats[$row.image].ok++ }

    $parsedOut.Add([pscustomobject]@{
            image = $row.image; expLevel = $row.item_level; expCount = $row.item_count; expName = $row.item_name
            gotLevel = $(if ($hit) { $hit.level } else { '' })
            gotCount = $(if ($hit) { $hit.count } else { '' })
            gotName = $(if ($hit) { $hit.name } else { '' })
            nameOk = $okName2; countOk = $okCount2; levelOk = $okLevel2
        })
}

$parsedOut | Export-Csv -Path $outPath -NoTypeInformation -Encoding UTF8

Write-Host ''
Write-Host '================ 后处理结果 ================' -ForegroundColor Cyan
$parsedOut | Format-Table -AutoSize

Write-Host ''
Write-Host '================ 面板汇总 ================' -ForegroundColor Cyan
$panelStats.GetEnumerator() | Sort-Object Name | ForEach-Object {
    Write-Host ("  {0,-38} {1}/{2}" -f (Split-Path $_.Key -Leaf), $_.Value.ok, $_.Value.total)
}

$panelFull = ($panelStats.Values | Where-Object { $_.ok -eq $_.total }).Count
Write-Host ''
Write-Host '================ 后处理后的准确率 ================' -ForegroundColor Green
Write-Host ("  字段级 : {0}/{1} = {2:N1}%" -f $fieldOk, $fieldTotal, (100.0 * $fieldOk / $fieldTotal))
Write-Host ("  物品级 : {0}/{1} = {2:N1}%" -f $itemOk, $itemTotal, (100.0 * $itemOk / $itemTotal))
Write-Host ("  面板级 : {0}/{1} = {2:N1}%" -f $panelFull, $panelStats.Count, (100.0 * $panelFull / $panelStats.Count))
# 精确率：解析出来的物品里，有多少是真标注里存在的（防止「凭空造物品」被漏算）
$parsedTotal = 0; $parsedMatched = 0
foreach ($k in $panelStats.Keys) {
    foreach ($it in $panelStats[$k].parsed) {
        $parsedTotal++
        if ($it.PSObject.Properties.Name -contains 'used' -and $it.used) { $parsedMatched++ }
    }
}
Write-Host ("  解析物品总数: {0}   匹配上标注: {1}   多余(误报): {2}" -f $parsedTotal, $parsedMatched, ($parsedTotal - $parsedMatched))
if ($parsedTotal -gt 0) {
    Write-Host ("  精确率 : {0:N1}%" -f (100.0 * $parsedMatched / $parsedTotal))
}
Write-Host ("  词表纠错命中: {0} 次" -f $correctedCount)
Write-Host ''
Write-Host "  对比：后处理前 字段 66/79=83.5%  物品 19/27=70.4%  面板 4/8=50%" -ForegroundColor Yellow
Write-Host ("  明细: " + $outPath) -ForegroundColor Green
