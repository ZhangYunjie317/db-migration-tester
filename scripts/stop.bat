@echo off
setlocal enabledelayedexpansion
chcp 65001 >nul
cd /d "%~dp0"

set "PID_FILE=%~dp0app.pid"
set "STOPPED=0"

if exist "%PID_FILE%" (
    set /p APP_PID=<"%PID_FILE%"
    if defined APP_PID (
        echo 正在停止 DB Migration Tester ^(PID: !APP_PID!^) ...
        taskkill /PID !APP_PID! >nul 2>&1
        powershell -NoProfile -ExecutionPolicy Bypass -Command ^
          "$pidVal = [int]$env:APP_PID; " ^
          "for ($i = 0; $i -lt 16; $i++) { if (-not (Get-Process -Id $pidVal -ErrorAction SilentlyContinue)) { exit 0 }; Start-Sleep -Milliseconds 250 }; " ^
          "Stop-Process -Id $pidVal -Force -ErrorAction SilentlyContinue"
        set "STOPPED=1"
    )
    del /f /q "%PID_FILE%" >nul 2>&1
)

powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$procs = Get-CimInstance Win32_Process -Filter \"Name='java.exe' OR Name='javaw.exe'\" -ErrorAction SilentlyContinue | Where-Object { $_.CommandLine -like '*db-migration-tester.jar*' }; " ^
  "if ($procs) { " ^
  "  foreach ($p in $procs) { " ^
  "    Write-Host ('正在停止残留进程 PID: ' + $p.ProcessId); " ^
  "    Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue " ^
  "  } " ^
  "  exit 10 " ^
  "} else { exit 0 }"
if "%ERRORLEVEL%"=="10" set "STOPPED=1"

if "%STOPPED%"=="1" (
    echo [完成] DB Migration Tester 已关闭。
) else (
    echo [提示] 未发现正在运行的 DB Migration Tester 进程。
)

if not "%NO_PAUSE%"=="1" timeout /t 3 >nul
exit /b 0
