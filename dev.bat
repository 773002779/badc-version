@echo off
rem ---------------------------------------------------------------------
rem  Local dev environment controller (start / stop / restart / status).
rem
rem  All Chinese UI and the actual logic live in scripts\devctl.ps1:
rem  cmd.exe misparses non-ASCII .bat files (goto lands mid-character and
rem  eats the start of later lines), so this file stays ASCII-only.
rem
rem  Usage:
rem    dev.bat                      interactive menu
rem    dev.bat start [-Rebuild] [-Open] [-NoWeb]
rem    dev.bat stop [-Port 8080] [-WebPort 5173]
rem    dev.bat restart [-Rebuild] [-Open] [-NoWeb]
rem    dev.bat status
rem ---------------------------------------------------------------------
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\devctl.ps1" %*
exit /b %ERRORLEVEL%
