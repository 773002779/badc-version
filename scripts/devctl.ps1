#requires -Version 5.1
<#
.SYNOPSIS
    本地联调环境控制：启动 / 停止 / 重启 / 状态。

.DESCRIPTION
    由项目根目录的 dev.bat 调用；不带 -Action 时进入交互菜单。
    启动复用 scripts\dev.ps1（后端 + 前端），停止复用 scripts\stop.ps1。
    中文台词放在这里而不是 .bat 里：cmd.exe 解析非 ASCII 批处理会错位。

.PARAMETER Action
    start | stop | restart | status | help；省略时进入交互菜单。

.PARAMETER Port
    后端端口，默认 8080（与 dev.ps1 / start.ps1 一致）。

.PARAMETER WebPort
    前端端口，默认 5173（与 dev.ps1 / stop.ps1 一致）。

.PARAMETER Rebuild
    start / restart 时强制重新打包后端。

.PARAMETER Open
    start / restart 就绪后用默认浏览器打开前端。

.PARAMETER NoWeb
    start / restart 只起后端，不启动前端。

.EXAMPLE
    dev.bat
    dev.bat start -Rebuild -Open
    dev.bat stop
    dev.bat restart
    dev.bat status
#>
param(
    [Parameter(Position = 0)]
    [string]$Action,
    [int]$Port = 8080,
    [int]$WebPort = 5173,
    [switch]$Rebuild,
    [switch]$Open,
    [switch]$NoWeb
)

$ErrorActionPreference = 'Continue'
$devScript = Join-Path $PSScriptRoot 'dev.ps1'
$stopScript = Join-Path $PSScriptRoot 'stop.ps1'

function Say($msg, $color = 'Gray') { Write-Host $msg -ForegroundColor $color }

function Get-LastExitCode {
    if ($null -eq $LASTEXITCODE) { return 0 }
    return [int]$LASTEXITCODE
}

function Invoke-Start {
    $a = @{ Port = $Port; WebPort = $WebPort }
    if ($Rebuild) { $a.Rebuild = $true }
    if ($Open) { $a.Open = $true }
    if ($NoWeb) { $a.NoWeb = $true }
    $null = & $devScript @a
    return (Get-LastExitCode)
}

function Invoke-Stop {
    $null = & $stopScript -Port $Port -WebPort $WebPort
    return (Get-LastExitCode)
}

function Show-Status {
    foreach ($svc in @(
            @{ Name = '后端'; Port = $Port },
            @{ Name = '前端'; Port = $WebPort })) {
        $listener = Get-NetTCPConnection -LocalPort $svc.Port -State Listen -ErrorAction SilentlyContinue |
            Select-Object -First 1
        if ($listener) {
            Say ("  {0} 端口 {1} : 运行中（PID {2}）" -f $svc.Name, $svc.Port, $listener.OwningProcess) 'Green'
        } else {
            Say ("  {0} 端口 {1} : 未运行" -f $svc.Name, $svc.Port) 'Yellow'
        }
    }
}

function Show-Usage {
    Say ''
    Say '用法: dev.bat [start|stop|restart|status|help] [-Port 8080] [-WebPort 5173]'
    Say ''
    Say '  start    启动后端和前端；可追加 -Rebuild / -Open / -NoWeb'
    Say '  stop     停止前端窗口与后端进程'
    Say '  restart  先停后起（同一组端口参数用于两步）'
    Say '  status   查看两个端口是否在监听'
    Say '  help     显示本说明'
    Say '  无参数   打开交互菜单'
    Say ''
}

function Show-Menu {
    try { [Console]::Clear() } catch { }
    Say ''
    Say '  =========================================='
    Say '    发版流水线 本地联调环境'
    Say '  =========================================='
    Say ("    [1] 启动（后端 {0} + 前端 {1}）" -f $Port, $WebPort)
    Say '    [2] 停止'
    Say '    [3] 重启'
    Say '    [4] 运行状态'
    Say '    [0] 退出'
    Say ''
}

function Wait-Return {
    Say ''
    [void](Read-Host '按回车返回菜单（Ctrl+C 退出）')
}

function Invoke-MenuAction([string]$Key) {
    switch ($Key) {
        '1' {
            Say ''
            Say '== 启动本地环境 ==' 'Cyan'
            if ((Invoke-Start) -ne 0) { Say '  启动失败，详见 logs\app.log' 'Red' }
        }
        '2' {
            Say ''
            Say '== 停止本地环境 ==' 'Cyan'
            $null = Invoke-Stop
        }
        '3' {
            Say ''
            Say '== 重启本地环境 ==' 'Cyan'
            $null = Invoke-Stop
            if ((Invoke-Start) -ne 0) { Say '  启动失败，详见 logs\app.log' 'Red' }
        }
        '4' {
            Say ''
            Say '== 运行状态 ==' 'Cyan'
            Show-Status
        }
    }
}

if (-not $Action) {
    while ($true) {
        Show-Menu
        $choice = Read-Host '  请选择'
        if ($null -eq $choice) { return }
        switch ($choice.Trim()) {
            '0' { return }
            { $_ -in '1', '2', '3', '4' } { Invoke-MenuAction $choice.Trim(); Wait-Return }
            default { Say '  无效输入，请重新选择。' 'Red'; Start-Sleep -Milliseconds 800 }
        }
    }
}

$Action = "$Action".Trim().ToLowerInvariant()
switch ($Action) {
    'start' { $code = Invoke-Start }
    'stop' { $code = Invoke-Stop }
    'restart' { $null = Invoke-Stop; $code = Invoke-Start }
    'status' { Show-Status; $code = 0 }
    'help' { Show-Usage; $code = 0 }
    default { Show-Usage; $code = 2 }
}
exit $code
