<#
.SYNOPSIS
  M0 探针一键脚本：环境自检 / 构建 / 安装 / 启动 / 采集 / 拉回证据。

.DESCRIPTION
  交接包里的 M0 需要「Android 16 真机 + MediaProjection 探针」。工具链与本脚本就位后，
  插上手机只需依次执行：
      .\scripts\m0.ps1 check          # 确认设备是 API 36、adb 通
      .\scripts\m0.ps1 build          # 出 APK
      .\scripts\m0.ps1 install        # 装到手机并预授权
      .\scripts\m0.ps1 launch         # 打开探针界面
      .\scripts\m0.ps1 collect        # 把帧/报告拉回 captures\m0
  报告 JSON 也会打印到 stdout，方便直接贴进 docs/m0-验证报告.md。

.NOTES
  本机默认执行策略禁止直接运行 .ps1，请用：
      powershell -NoProfile -ExecutionPolicy Bypass -File scripts\m0.ps1 check
  本文件必须保存为 UTF-8 with BOM，否则 Windows PowerShell 5.1 会把中文读成乱码并解析失败。

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\m0.ps1 check
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true, Position = 0)]
    [ValidateSet('check', 'build', 'install', 'launch', 'stop', 'collect', 'logs', 'report')]
    [string]$Action,

    # 多设备时指定序列号；留空则用唯一在线设备
    [string]$DeviceId = '',

    # 采集产物落盘目录（相对仓库根）
    [string]$OutDir = 'captures\m0'
)

$ErrorActionPreference = 'Stop'

# ---------------------------------------------------------------- 环境常量
$RepoRoot   = Split-Path -Parent $PSScriptRoot

# 本机工具链路径不写死在仓库里：优先环境变量，其次 scripts/local-env.ps1（模板见 local-env.example.ps1）
$localEnv   = Join-Path $PSScriptRoot 'local-env.ps1'
if (Test-Path $localEnv) { . $localEnv }
$JdkHome    = if ($env:JAVA_HOME)    { $env:JAVA_HOME }    elseif ($LocalJdkHome)    { $LocalJdkHome }    else { '<未配置 JDK 17>' }
$AndroidSdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($LocalAndroidSdk) { $LocalAndroidSdk } else { '<未配置 Android SDK>' }
$GradleBin  = if ($LocalGradleBin)  { $LocalGradleBin }  else { '<未配置 gradle.bat>' }
$ApkPath    = Join-Path $RepoRoot 'dist\m0-probe-debug.apk'
$Package    = 'io.loottracker.ingress'
$Activity   = "$Package/.ProbeActivity"
$RemoteProbeDir = "/sdcard/Android/data/$Package/files/probe"

$env:JAVA_HOME     = $JdkHome
$env:ANDROID_HOME  = $AndroidSdk
$env:ANDROID_SDK_ROOT = $AndroidSdk

function Resolve-Adb {
    $candidates = @(
        (Join-Path $AndroidSdk 'platform-tools\adb.exe'),
        $LocalAdb,
        'adb'
    )
    foreach ($c in $candidates) {
        if ($c -eq 'adb') {
            $cmd = Get-Command adb -ErrorAction SilentlyContinue
            if ($cmd) { return $cmd.Source }
        } elseif ($c -and (Test-Path $c)) { return $c }
    }
    throw ' 找不到 adb：请先执行 sdkmanager --install platform-tools'
}

$Adb = Resolve-Adb

function Invoke-Adb {
    param([Parameter(ValueFromRemainingArguments = $true)][string[]]$AdbArgs)
    # adb 会把警告写 stderr；脚本全局是 ErrorActionPreference=Stop，
    # 不局部降级的话 PS 5.1 会把 stderr 当成终止错误，导致后续命令被跳过。
    $ErrorActionPreference = 'Continue'
    $prefix = @()
    if ($DeviceId) { $prefix = @('-s', $DeviceId) }
    $out = & $Adb @prefix @AdbArgs 2>&1
    return ($out | ForEach-Object { "$_" })
}

function Assert-Device {
    $list = Invoke-Adb devices
    $lines = @($list | Where-Object { $_ -match '^\S+\s+device$' })
    if ($lines.Count -eq 0) {
        Write-Host '✗ 没有在线设备。请用数据线连上 Android 16 真机，开启「开发者选项 → USB 调试」，并在手机上点「允许」。' -ForegroundColor Red
        Write-Host '  当前 adb devices 输出：'
        $list | ForEach-Object { Write-Host "    $_" }
        throw 'NO_DEVICE'
    }
    if ($lines.Count -gt 1 -and -not $DeviceId) {
        Write-Host '! 检测到多台设备，请用 -DeviceId <serial> 指定：' -ForegroundColor Yellow
        $lines | ForEach-Object { Write-Host "    $_" }
        throw 'AMBIGUOUS_DEVICE'
    }
    return $lines[0]
}

# ---------------------------------------------------------------- check
function Invoke-Check {
    Write-Host '=== 工具链 ===' -ForegroundColor Cyan
    if (Test-Path (Join-Path $JdkHome 'bin\javac.exe')) {
        $v = (& (Join-Path $JdkHome 'bin\javac.exe') -version 2>&1) -join ' '
        Write-Host "  JDK      : $JdkHome ($v)"
    } else { Write-Host "  JDK      : 缺失 ($JdkHome)" -ForegroundColor Red }

    if (Test-Path (Join-Path $AndroidSdk 'platforms\android-36')) {
        Write-Host "  SDK      : $AndroidSdk (platform-36 ✓)"
    } else { Write-Host "  SDK      : platform-36 缺失" -ForegroundColor Red }

    if (Test-Path $GradleBin) { Write-Host "  Gradle   : $GradleBin" } else { Write-Host '  Gradle   : 缺失' -ForegroundColor Red }
    Write-Host "  adb      : $Adb"

    Write-Host ''
    Write-Host '=== 设备 ===' -ForegroundColor Cyan
    try { $null = Assert-Device } catch { return }

    $sdk  = (Invoke-Adb shell getprop ro.build.version.sdk) -join ''
    $rel  = (Invoke-Adb shell getprop ro.build.version.release) -join ''
    $mdl  = (Invoke-Adb shell getprop ro.product.model) -join ''
    $mf   = (Invoke-Adb shell getprop ro.product.manufacturer) -join ''
    $abi  = (Invoke-Adb shell getprop ro.product.cpu.abi) -join ''
    $sec  = (Invoke-Adb shell 'dumpsys window | grep -i secure' ) -join ''

    Write-Host "  $($mf.Trim()) $($mdl.Trim())  |  Android $($rel.Trim()) (API $($sdk.Trim()))  |  $($abi.Trim())"
    if ($sdk.Trim() -eq '36') {
        Write-Host '  ✓ API 36，符合 M0 基线（Android 16）' -ForegroundColor Green
    } else {
        Write-Host "  ! API $($sdk.Trim()) 不是 36：M0 结论只对基线机型成立" -ForegroundColor Yellow
    }

    $wmLines = (Invoke-Adb shell wm size) -join ' '
    $wmDen   = (Invoke-Adb shell wm density) -join ' '
    Write-Host "  $($wmLines.Trim()) / $($wmDen.Trim())"
    Write-Host '=== 下一步：.\scripts\m0.ps1 build ===' -ForegroundColor Cyan
}

# ---------------------------------------------------------------- build
function Invoke-Build {
    if (-not (Test-Path $GradleBin)) { throw "缺少 Gradle：$GradleBin" }
    Push-Location $RepoRoot
    try {
        & $GradleBin --no-daemon assembleDebug 2>&1 | Tee-Object -Variable log | Select-Object -Last 40
        if ($LASTEXITCODE -ne 0) { throw "构建失败（exit $LASTEXITCODE）" }
    } finally { Pop-Location }
    if (Test-Path $ApkPath) {
        $mb = [math]::Round((Get-Item $ApkPath).Length / 1MB, 2)
        Write-Host "✓ APK: $ApkPath ($mb MB)" -ForegroundColor Green
    } else {
        Write-Host "! 构建成功但没找到 $ApkPath" -ForegroundColor Yellow
    }
}

# ---------------------------------------------------------------- install
function Invoke-Install {
    try { $null = Assert-Device } catch { return }
    if (-not (Test-Path $ApkPath)) { throw "没有 APK，先跑 .\scripts\m0.ps1 build" }
    $r = Invoke-Adb install -r -g $ApkPath
    $r | ForEach-Object { Write-Host "  $_" }
    if (($r -join ' ') -notmatch 'Success') { throw '安装失败' }
    # 悬浮窗属特殊权限，adb 可直接放行，省一次手动操作
    $null = Invoke-Adb shell appops set $Package SYSTEM_ALERT_WINDOW allow
    Write-Host '✓ 已安装，并已通过 appops 放行 SYSTEM_ALERT_WINDOW' -ForegroundColor Green
}

# ---------------------------------------------------------------- launch / stop
function Invoke-Launch {
    try { $null = Assert-Device } catch { return }
    $null = Invoke-Adb shell am start -n $Activity
    Write-Host '✓ 已启动探针界面。操作顺序：' -ForegroundColor Green
    Write-Host '  1) 点「授权并开始抓屏」，系统弹窗选「整个屏幕」→ 立即开始'
    Write-Host '  2) 切到 Ingress，看 HUD 是否盖在游戏上、游戏能否正常点'
    Write-Host '  3) 回探针界面点「连拍 10 帧」'
    Write-Host '  4) 执行 .\scripts\m0.ps1 collect 拉回证据'
}

function Invoke-Stop {
    try { $null = Assert-Device } catch { return }
    $null = Invoke-Adb shell am force-stop $Package
    Write-Host '✓ 已停止探针进程' -ForegroundColor Green
}

# ---------------------------------------------------------------- collect
function Invoke-Collect {
    try { $null = Assert-Device } catch { return }
    $dest = Join-Path $RepoRoot $OutDir
    New-Item -ItemType Directory -Force -Path $dest | Out-Null

    $exists = (Invoke-Adb shell "ls $RemoteProbeDir") -join ' '
    if ($exists -match 'No such file') {
        Write-Host "! 设备上没有 $RemoteProbeDir：还没抓过帧？" -ForegroundColor Yellow
    } else {
        $null = Invoke-Adb pull "$RemoteProbeDir/." $dest
        Write-Host "✓ 已拉回：$dest" -ForegroundColor Green
        Get-ChildItem -Recurse -File $dest | Group-Object Extension |
            ForEach-Object { Write-Host ("  {0,-6} {1} 个" -f $_.Name, $_.Count) }
    }

    $report = Join-Path $dest 'probe-report.json'
    if (Test-Path $report) {
        Write-Host ''
        Write-Host '=== 设备自报的探针报告 ===' -ForegroundColor Cyan
        Get-Content $report -Raw
        Write-Host ''
        Write-Host '↑ 把这段贴进 docs/m0-验证报告.md 的「实测证据」一节。' -ForegroundColor Cyan
    }
}

# ---------------------------------------------------------------- logs
function Invoke-Logs {
    try { $null = Assert-Device } catch { return }
    Write-Host '抓取 M0_PROBE / 崩溃日志（Ctrl+C 结束）...' -ForegroundColor Cyan
    Invoke-Adb logcat -v time -s M0_PROBE:V AndroidRuntime:E ActivityManager:W
}

# ---------------------------------------------------------------- report
function Invoke-Report {
    try { $null = Assert-Device } catch { return }
    $null = Invoke-Adb shell am startservice -n "$Package/.CaptureService" -a "$Package.action.WRITE_REPORT"
    Start-Sleep -Seconds 1
    Invoke-Collect
}

switch ($Action) {
    'check'   { Invoke-Check }
    'build'   { Invoke-Build }
    'install' { Invoke-Install }
    'launch'  { Invoke-Launch }
    'stop'    { Invoke-Stop }
    'collect' { Invoke-Collect }
    'logs'    { Invoke-Logs }
    'report'  { Invoke-Report }
}
