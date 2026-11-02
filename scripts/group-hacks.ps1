<#
.SYNOPSIS
  把连续采集的帧归组成 hack 记录（去重 → 合并重复帧 → 按「带门名的面板」切分 hack → 识别失败）。

.DESCRIPTION
  ### 规则（所有者确认，优先于任何时间窗启发式，见 ADR-012）
  - **看到标题是传送门名的面板（BASE）= 新一次 hack 开始**
  - **BONUS 面板挂到它前面最近的 BASE，不看时间间隔**
  - 时间只用于「同一面板多帧去重」：同类型 + 门名相似 + 相邻帧 <= ClusterGapSec

  ### hack 失败
  失败时没有掉落面板，只有一句提示（实测：「能量塔过热故障」）。这类帧会被记成
  failed=true 的尝试记录，不会被当作「没有 hack」。

  ### 噪声防护
  - 物品名含数字/井号的一律丢弃（实测噪声如 6#9ZSR）
  - 门名含 L<数字> / x<数字> 的视为 OCR 噪声，不能当 hack 边界
  - 没有物品的 BASE 不算一次 hack 的开始

.PARAMETER InDir
  一个或多个目录（逗号分隔），每个目录可含多段录制

.PARAMETER OutFile
  合并输出 JSON

.PARAMETER ClusterGapSec
  同一面板多帧之间允许的最大间隔（默认 3 秒）

.PARAMETER SessionGapSec
  同一目录内两段录制之间的判定空档（默认 20 秒）

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\group-hacks.ps1 -InDir captures\m0\ocr-eval\D3
#>
[CmdletBinding()]
param(
    [string[]]$InDir = @('captures\m0\ocr-eval\D3'),
    [string]$OutFile = 'captures\m0\ocr-eval\D3\hacks.json',
    [double]$ClusterGapSec = 3.0,
    [double]$SessionGapSec = 20.0
)

$ErrorActionPreference = 'Continue'
$root = Split-Path -Parent $PSScriptRoot
function Full([string]$p) { if ([System.IO.Path]::IsPathRooted($p)) { $p } else { Join-Path $root $p } }
$outPath = Full $OutFile

# hack 失败的提示文案（实测：能量塔过热故障；参考工程词表另有过热/不在范围/超负荷等）
$FailRe = '过热|不在行动范围|超负荷|running hot|not in range|overload|cooldown|故障'

function ParseTs([string]$name) {
    if ($name -match 'frame_(\d{8})_(\d{6})_(\d{3})') {
        $s = $Matches[1] + $Matches[2] + $Matches[3]
        try { return [datetime]::ParseExact($s, 'yyyyMMddHHmmssfff', $null) } catch { return $null }
    }
    return $null
}

function NormText([string]$s) {
    if (-not $s) { return '' }
    $x = $s -replace '[\s\|\*」]', ''
    $x = $x -replace '：', ':'
    return $x.ToLowerInvariant()
}

function Levenshtein([string]$a, [string]$b) {
    $n = $a.Length; $m = $b.Length
    if ($n -eq 0) { return $m }
    if ($m -eq 0) { return $n }
    $prev = New-Object int[] ($m + 1); $cur = New-Object int[] ($m + 1)
    for ($j = 0; $j -le $m; $j++) { $prev[$j] = $j }
    for ($i = 1; $i -le $n; $i++) {
        $cur[0] = $i
        for ($j = 1; $j -le $m; $j++) {
            $cost = if ($a[$i - 1] -eq $b[$j - 1]) { 0 } else { 1 }
            $cur[$j] = [math]::Min([math]::Min($cur[$j - 1] + 1, $prev[$j] + 1), $prev[$j - 1] + $cost)
        }
        $tmp = $prev; $prev = $cur; $cur = $tmp
    }
    return $prev[$m]
}

# 门名是否同一个门：容忍 OCR 的繁简/个别字差异（薔薇长廊 vs 蔷薇长廊 距离=1）
function Test-SameHeader([string]$a, [string]$b) {
    $na = NormText $a; $nb = NormText $b
    if (-not $na -or -not $nb) { return $true }
    if ($na -eq $nb) { return $true }
    # 门名被截断的情况（实测「冬季花架」→「冬季」）也视为同一个门
    if ($na.StartsWith($nb) -or $nb.StartsWith($na)) { return $true }
    $d = Levenshtein $na $nb
    $len = [math]::Max($na.Length, $nb.Length)
    $thr = [math]::Max(1, [int][math]::Floor($len / 4))
    return ($d -le $thr)
}

# 物品集合：用于判断「两帧是不是同一个面板」
function ItemKeySet($items) {
    $s = New-Object System.Collections.Generic.HashSet[string]
    foreach ($it in $items) { [void]$s.Add("$($it.level)|$($it.count)|$($it.name)") }
    return $s
}
function SetOverlap($a, $b) {
    if ($a.Count -eq 0 -or $b.Count -eq 0) { return 0 }
    $inter = 0
    foreach ($x in $a) { if ($b.Contains($x)) { $inter++ } }
    $union = $a.Count + $b.Count - $inter
    if ($union -le 0) { return 0 }
    return $inter / $union
}
# 簇内合并：并集 + 前缀折叠（XMP 是 XMP 能量炮 的前缀 → 丢短的）
function MergeItems($framesList) {
    $seen = @{}
    foreach ($fr in $framesList) {
        foreach ($it in $fr.items) {
            $key = "{0}|{1}|{2}" -f $it.level, $it.count, $it.name
            if ($seen.ContainsKey($key)) { $seen[$key].freq++ }
            else { $seen[$key] = [pscustomobject]@{ level = $it.level; count = $it.count; name = $it.name; freq = 1 } }
        }
    }
    $all = @($seen.Values)
    $keep = New-Object System.Collections.Generic.List[object]
    foreach ($a in $all) {
        $dropped = $false
        foreach ($b in $all) {
            if ([object]::ReferenceEquals($a, $b)) { continue }
            if ($a.level -eq $b.level -and $a.count -eq $b.count -and $b.name.StartsWith($a.name) -and $b.name.Length -gt $a.name.Length) {
                $dropped = $true; break
            }
        }
        if (-not $dropped) { $keep.Add($a) }
    }
    # 断行修复：OCR 有时把「L2 x2 XMP 能量炮」拆成两段——
    #   有等级的 `L2x2 XMP`（名称被截断）+ 无等级的 `x2 XMP 能量炮`。
    # 并集后会出现「一件物品算两条」的假条目，这里把它们合回一条。
    $repaired = New-Object System.Collections.Generic.List[object]
    $consumed = New-Object System.Collections.Generic.HashSet[string]
    foreach ($a in $keep) {
        $aKey = "{0}|{1}|{2}" -f $a.level, $a.count, $a.name
        if ($consumed.Contains($aKey)) { continue }
        if ($a.level) {
            $tail = $keep | Where-Object {
                -not $_.level -and $_.count -eq $a.count -and
                $_.name.StartsWith($a.name) -and $_.name.Length -gt $a.name.Length
            } | Select-Object -First 1
            if ($tail) {
                $repaired.Add([pscustomobject]@{ level = $a.level; count = $a.count; name = $tail.name })
                [void]$consumed.Add($aKey)
                [void]$consumed.Add("{0}|{1}|{2}" -f $tail.level, $tail.count, $tail.name)
                continue
            }
        }
        $repaired.Add($a)
        [void]$consumed.Add($aKey)
    }

    # 去重：无等级条目若与某个有等级条目「数量+名称」完全相同，说明是断行/并集产物，丢弃
    $finalList = New-Object System.Collections.Generic.List[object]
    foreach ($it in $repaired) {
        if (-not $it.level) {
            $dup = $repaired | Where-Object { $_.level -and $_.count -eq $it.count -and $_.name -eq $it.name }
            if ($dup) { continue }
        }
        $finalList.Add($it)
    }
    return @($finalList | Sort-Object @{ Expression = { $_.level } }, @{ Expression = { $_.count } }, @{ Expression = { $_.name } } |
            ForEach-Object { [pscustomobject]@{ level = $_.level; count = $_.count; name = $_.name } })
}

# 加载目录里的帧：含物品的帧 + hack 失败的帧
function Load-Frames([string]$dirPath) {
    $frames = New-Object System.Collections.Generic.List[object]
    foreach ($f in (Get-ChildItem $dirPath -Filter '*.items.json' -File)) {
        $ts = ParseTs $f.Name
        if (-not $ts) { continue }
        try { $j = Get-Content $f.FullName -Raw -Encoding UTF8 | ConvertFrom-Json } catch { $j = $null }

        $txtPath = Join-Path $dirPath (($f.Name -replace '\.items\.json$', '') + '.ocr.txt')
        $raw = if (Test-Path $txtPath) { (Get-Content $txtPath -Raw -Encoding UTF8) } else { '' }
        $failMatch = [regex]::Match($raw, $FailRe)
        $reasonLine = ''
        if ($failMatch.Success) {
            foreach ($ln in ($raw -split "?
")) {
                if ($ln -match $FailRe) { $reasonLine = ($ln -replace '^\[roi\d+\]\s*', '').Trim(); break }
            }
            if (-not $reasonLine) { $reasonLine = $failMatch.Value }
        }
        $reasonLine = ""
        if ($failMatch.Success) {
            foreach ($ln in ($raw -split "`r?`n")) {
                if ($ln -match $FailRe) { $reasonLine = ($ln -replace "^\[roi\d+\]\s*", "").Trim(); break }
            }
            if (-not $reasonLine) { $reasonLine = $failMatch.Value }
        }

        # 垃圾物品过滤（真实物品名不含数字/井号）
        $items = @()
        if ($j -and $j.items) {
            $items = @($j.items | Where-Object { $_.name -and ($_.name -notmatch '[0-9#@]') })
        }
        $itemCount = $items.Count
        $isFailed = $failMatch.Success
        if ($itemCount -le 0 -and -not $isFailed) { continue }

        # 门名健全性
        $header = if ($j -and $j.header) { ($j.header -replace '^\|', '').Trim() } else { '' }
        if ($header -match '(?i)L\s*\d' -or $header -match '(?i)x\s*\d') { $header = '' }

        $type = if ($isFailed -and $itemCount -le 0) { 'FAILED' } elseif ($j) { $j.panelType } else { 'UNKNOWN' }
        if ($type -eq 'BASE' -and ((-not $header) -or ($itemCount -le 0))) { $type = 'UNKNOWN' }
        if (-not $type) { $type = 'UNKNOWN' }

        $frames.Add([pscustomobject]@{
                file   = $f.Name; ts = $ts; type = $type; header = $header
                items  = $items; reason = if ($isFailed) { $reasonLine } else { '' }
                mode   = if ($j -and $j.hackMode) { $j.hackMode } else { 'UNKNOWN' }
            })
    }
    return $frames
}

function Split-Sessions($framesIn, [double]$gapSec) {
    $sessions = New-Object System.Collections.Generic.List[object]
    $cur = $null
    foreach ($fr in ($framesIn | Sort-Object ts)) {
        if (-not $cur -or (($fr.ts - $cur.lastTs).TotalSeconds -gt $gapSec)) {
            $cur = [pscustomobject]@{ firstTs = $fr.ts; lastTs = $fr.ts; frames = (New-Object System.Collections.Generic.List[object]) }
            $sessions.Add($cur)
        }
        $cur.frames.Add($fr)
        $cur.lastTs = $fr.ts
    }
    return $sessions
}

function Group-Frames($framesIn, [double]$gapSec) {
    if ($framesIn.Count -eq 0) { return @() }

    # 无人机判定做「整段会话聚合」：只要任一时间点出现无人机控制界面（召回/遥控机画面），
    # 整段录制都算无人机——因为该界面的留存时间远短于掉落面板。
    $sessionMode = if (@($framesIn | Where-Object { $_.mode -eq 'DRONE' }).Count -gt 0) { 'DRONE' } else { 'UNKNOWN' }

    # 聚簇：同类型 + 门名相似 + 间隔小
    $clusters = New-Object System.Collections.Generic.List[object]
    foreach ($fr in ($framesIn | Sort-Object ts)) {
        $last = if ($clusters.Count -gt 0) { $clusters[$clusters.Count - 1] } else { $null }
        $sameType = $last -and ($last.type -eq $fr.type)
        $sameName = $last -and (Test-SameHeader $last.header $fr.header)
        $closeEnough = $last -and (($fr.ts - $last.lastTs).TotalSeconds -le $gapSec)

        # 关键补充：同一个面板偶尔会有一帧把标题识别成乱码，于是被判成 BASE 而不是 BONUS，
        # 同一批物品就被记成「base + bonus 各一份」。用物品集合重合度把这类帧并回去。
        $overlap = 0.0
        if ($last -and $closeEnough) {
            $prevKeys = ItemKeySet (MergeItems $last.frames)
            $curKeys = ItemKeySet $fr.items
            $overlap = SetOverlap $prevKeys $curKeys
        }
        $samePanelByItems = $last -and $closeEnough -and ($overlap -ge 0.8)

        if (($sameType -and $sameName -and $closeEnough) -or $samePanelByItems) {
            if ($samePanelByItems -and -not ($sameType -and $sameName)) {
                # 跨类型合并：显式的「奖励物品:」标签优先
                if ($fr.type -eq 'BONUS') { $last.type = 'BONUS'; $last.header = $fr.header }
            }
            $last.frames.Add($fr); $last.lastTs = $fr.ts
        } else {
            $c = [pscustomobject]@{
                type = $fr.type; header = $fr.header; firstTs = $fr.ts; lastTs = $fr.ts; mode = $fr.mode
                frames = (New-Object System.Collections.Generic.List[object])
                reason = $fr.reason
            }
            $c.frames.Add($fr)
            $clusters.Add($c)
        }
    }

    $events = New-Object System.Collections.Generic.List[object]
    foreach ($c in $clusters) {
        $events.Add([pscustomobject]@{
                type = $c.type; header = $c.header; ts = $c.firstTs
                frameCount = $c.frames.Count; items = MergeItems $c.frames; reason = $c.reason; mode = $c.mode
            })
    }

    # 切分 hack
    $hacks = New-Object System.Collections.Generic.List[object]
    $pending = $null
    foreach ($ev in $events) {
        if ($ev.type -eq 'BOUNTY') { continue }

        if ($ev.type -eq 'FAILED') {
            if ($pending) { $hacks.Add($pending); $pending = $null }
            $hacks.Add([pscustomobject]@{
                    portal = '(hack 失败)'; startedAt = $ev.ts.ToString('yyyy-MM-dd HH:mm:ss')
                    baseItems = @(); bonusItems = @(); failed = $true; reason = $ev.reason
                })
            continue
        }

        if ($ev.type -eq 'UNKNOWN') {
            # 门名是 OCR 噪声的帧：多半是同一面板里识别坏的那几帧。
            # 若并入原始掉落，会与随后的 BONUS 面板重复，所以直接丢弃（同一面板总有识别正常的帧）。
            continue
        }

        if ($ev.type -eq 'BASE') {
            if ($pending) { $hacks.Add($pending) }
            $pending = [pscustomobject]@{
                portal = $ev.header; startedAt = $ev.ts.ToString('yyyy-MM-dd HH:mm:ss'); mode = $sessionMode
                baseItems = $ev.items; bonusItems = @(); failed = $false; reason = ''
            }
        } elseif ($ev.type -eq 'BONUS') {
            if ($pending) {
                $pending.bonusItems = $ev.items
                $hacks.Add($pending); $pending = $null
            } else {
                $hacks.Add([pscustomobject]@{
                        portal = '(录制从中间开始，未捕获原始面板)'
                        startedAt = $ev.ts.ToString('yyyy-MM-dd HH:mm:ss')
                        baseItems = @(); bonusItems = $ev.items; failed = $false; reason = ''
                    })
            }
        }
    }
    if ($pending) { $hacks.Add($pending) }
    return $hacks
}

# ---------------- 主流程 ----------------
$dirs = @($InDir | ForEach-Object { $_ -split ',' } | Where-Object { $_.Trim() } | ForEach-Object { Full $_.Trim() })
$all = New-Object System.Collections.Generic.List[object]
$sessionNo = 0

foreach ($d in $dirs) {
    if (-not (Test-Path $d)) { Write-Host "跳过不存在的目录: $d" -ForegroundColor Yellow; continue }
    $frames = Load-Frames $d
    if ($frames.Count -eq 0) { Write-Host "目录里没有可用帧: $d" -ForegroundColor Yellow; continue }
    $sessions = Split-Sessions $frames $SessionGapSec
    foreach ($s in $sessions) {
        $sessionNo++
        $hs = @(Group-Frames $s.frames $ClusterGapSec)
        Write-Host ''
        $hdr = "=== 第 $sessionNo 段录制: " + (Split-Path $d -Leaf) + "  起 " + $s.firstTs.ToString('HH:mm:ss')
        $hdr = $hdr + "  帧" + $s.frames.Count + "  (" + $hs.Count + " 条记录) ==="
        Write-Host $hdr -ForegroundColor Cyan
        foreach ($h in $hs) {
            if ($h.failed) {
                Write-Host ("  [失败] {0}   时间: {1}" -f $h.reason, $h.startedAt) -ForegroundColor Red
            } else {
                Write-Host ("  门: {0}   时间: {1}" -f $h.portal, $h.startedAt)
                Write-Host ("    原始掉落 ({0}): {1}" -f $h.baseItems.Count, (($h.baseItems | ForEach-Object { "$($_.level)$($_.count) $($_.name)" }) -join ' | '))
                Write-Host ("    画符奖励 ({0}): {1}" -f $h.bonusItems.Count, (($h.bonusItems | ForEach-Object { "$($_.level)$($_.count) $($_.name)" }) -join ' | '))
            }
            $all.Add($h)
        }
    }
}

$records = @($all | ForEach-Object {
    [pscustomobject]@{
        portal = $_.portal
        startedAt = $_.startedAt
        failed = [bool]$_.failed
        hackMode = if ($_.mode) { $_.mode } else { 'UNKNOWN' }
        reason = $_.reason
        baseCount = $_.baseItems.Count
        bonusCount = $_.bonusItems.Count
        baseItems = @($_.baseItems)
        bonusItems = @($_.bonusItems)
    }
})
$records | ConvertTo-Json -Depth 6 | Set-Content -Path $outPath -Encoding UTF8

$okCount = ($records | Where-Object { -not $_.failed } | Measure-Object).Count
$failCount = ($records | Where-Object { $_.failed } | Measure-Object).Count
$baseSum = ($records | Measure-Object -Property baseCount -Sum).Sum
$bonusSum = ($records | Measure-Object -Property bonusCount -Sum).Sum

Write-Host ''
Write-Host ("尝试 {0} 次：成功 {1}、失败 {2}（来自 {3} 段录制）" -f $records.Count, $okCount, $failCount, $sessionNo) -ForegroundColor Green
Write-Host ("物品：原始掉落 {0} 件、画符奖励 {1} 件" -f $baseSum, $bonusSum) -ForegroundColor Green
Write-Host ("输出: " + $outPath) -ForegroundColor Green
