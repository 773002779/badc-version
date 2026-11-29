#requires -Version 5.1
<#
.SYNOPSIS
    停止由 scripts\start.ps1 / scripts\dev.ps1 启动的后端与前端进程。

.DESCRIPTION
    后端：优先按 .run\app.pid 停，再退回按端口兜底。
    前端：先关掉 dev.ps1 另开的 web-dev.ps1 控制台窗口，再清端口上的 Vite 进程；
          只杀端口会让那个窗口变成一个已断连的交互式控制台。

.PARAMETER Port
    后端端口，默认 8080。

.PARAMETER WebPort
    前端端口，默认 5173。
#>
param(
    [int]$Port = 8080,
    [int]$WebPort = 5173
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$pidFile = Join-Path $root '.run\app.pid'

$stopped = $false

if (Test-Path -LiteralPath $pidFile) {
    $id = (Get-Content -LiteralPath $pidFile -Raw).Trim()
    $usedPidFile = $false
    if ($id) {
        $proc = Get-Process -Id $id -ErrorAction SilentlyContinue
        if ($proc) {
            # 只认本端口的实例：start.ps1 无论哪个端口都写同一个 app.pid，PID 被
            # 复用时按 pid 盲杀会误伤无关进程。
            $cmdLine = (Get-CimInstance Win32_Process -Filter "ProcessId=$id" -ErrorAction SilentlyContinue).CommandLine
            if ($cmdLine -match "--server\.port=$Port(\s|$)") {
                Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
                Write-Host "已停止后端进程 PID $id（端口 $Port）" -ForegroundColor Green
                $stopped = $true
                $usedPidFile = $true
            }
        } else {
            # 进程已退出，清掉过期文件。
            $usedPidFile = $true
        }
    }
    if ($usedPidFile) { Remove-Item -LiteralPath $pidFile -Force -ErrorAction SilentlyContinue }
}

# 端口兜底无条件执行：`java` 可能解析到 Oracle javapath 的启动器，pid 文件里记的是
# 启动器 PID，真正的 JVM 是它的子进程；只按 pid 停会留下仍在监听的子进程。
$listener = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue |
    Select-Object -First 1
if ($listener) {
    Stop-Process -Id $listener.OwningProcess -Force -ErrorAction SilentlyContinue
    Write-Host "已停止占用端口 $Port 的进程 PID $($listener.OwningProcess)" -ForegroundColor Green
    $stopped = $true
}

# ---------------------------------------------------------------- 前端（Vite）
$webStopped = $false

# dev.ps1 用 Start-Process 另开一个 PowerShell 窗口跑 web-dev.ps1；这里按命令行
# 精确匹配那个窗口（排除自身），避免留下 Ctrl+C 才能关掉的空窗口。只关本端口的
# 窗口：手动启动且没带 -Port 的窗口按 5173 兜底。
$webWindowPattern = 'web-dev\.ps1'
$webPortPattern = '-Port\s+' + $WebPort + '(\s|$)'
Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" -ErrorAction SilentlyContinue |
    Where-Object {
        $_.ProcessId -ne $PID -and
        $_.CommandLine -match $webWindowPattern -and
        ($_.CommandLine -match $webPortPattern -or
            ($WebPort -eq 5173 -and $_.CommandLine -notmatch '-Port\s+\d+'))
    } |
    ForEach-Object {
        Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue
        Write-Host "已关闭前端窗口 PID $($_.ProcessId)" -ForegroundColor Green
        $webStopped = $true
    }

$webListener = Get-NetTCPConnection -LocalPort $WebPort -State Listen -ErrorAction SilentlyContinue |
    Select-Object -First 1
if ($webListener) {
    Stop-Process -Id $webListener.OwningProcess -Force -ErrorAction SilentlyContinue
    Write-Host "已停止占用端口 $WebPort 的前端进程 PID $($webListener.OwningProcess)" -ForegroundColor Green
    $webStopped = $true
}

if (-not $stopped) { Write-Host "后端端口 $Port 上没有在运行的服务。" -ForegroundColor Yellow }
if (-not $webStopped) { Write-Host "前端端口 $WebPort 上没有在运行的服务。" -ForegroundColor Yellow }