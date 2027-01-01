@echo off
setlocal enabledelayedexpansion
chcp 65001 >nul
cd /d "%~dp0"

if "%PORT%"=="" set "PORT=8080"
set "PID_FILE=%~dp0app.pid"
set "STOPPED=0"

powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$port = [int]$env:PORT; $pidFile = $env:PID_FILE; $stoppedIds = @(); " ^
  "function Stop-ProcGracefully([int]$procId) { " ^
  "  Write-Host ('正在停止 DB Migration Tester (端口: ' + $port + ', PID: ' + $procId + ') ...'); " ^
  "  & taskkill /PID $procId *> $null; " ^
  "  for ($i = 0; $i -lt 16; $i++) { if (-not (Get-Process -Id $procId -ErrorAction SilentlyContinue)) { return }; Start-Sleep -Milliseconds 250 }; " ^
  "  Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue " ^
  "}; " ^
  "function Get-ProcPort([string]$cmdLine) { " ^
  "  if ($cmdLine -match '(?:^|\s|\x22|'')(?:--port=|--server\.port=|-Dserver\.port=)(\d+)(?=\s|$|\x22|'')') { return [int]$Matches[1] }; " ^
  "  return 8080 " ^
  "}; " ^
  "$allJarProcs = @(Get-CimInstance Win32_Process -Filter \"Name='java.exe' OR Name='javaw.exe'\" -ErrorAction SilentlyContinue | Where-Object { $_.CommandLine -match 'db-migration-tester(?:-[^\s\x22''/\\]+)?\.jar' }); " ^
  "$listenPids = @(); " ^
  "try { $listenPids = @(Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction Stop | Select-Object -ExpandProperty OwningProcess -Unique) } catch {}; " ^
  "if (-not $listenPids -or $listenPids.Count -eq 0) { " ^
  "  $netLines = netstat -ano -p tcp 2>$null; " ^
  "  foreach ($line in $netLines) { " ^
  "    if ($line -match ('^\s*TCP\s+\S+:' + $port + '\s+\S+\s+LISTENING\s+(\d+)\s*$')) { $listenPids += [int]$Matches[1] } " ^
  "  }; " ^
  "  $listenPids = @($listenPids | Select-Object -Unique) " ^
  "}; " ^
  "$targets = @($allJarProcs | Where-Object { $listenPids -contains [int]$_.ProcessId }); " ^
  "foreach ($p in $targets) { Stop-ProcGracefully ([int]$p.ProcessId); $stoppedIds += [int]$p.ProcessId }; " ^
  "if ($stoppedIds.Count -eq 0 -and (Test-Path -LiteralPath $pidFile)) { " ^
  "  $rawPid = (Get-Content -LiteralPath $pidFile -ErrorAction SilentlyContinue | Select-Object -First 1); " ^
  "  if ($rawPid -and ($rawPid.Trim() -match '^\d+$')) { " ^
  "    $filePid = [int]$rawPid.Trim(); " ^
  "    $match = $allJarProcs | Where-Object { [int]$_.ProcessId -eq $filePid } | Select-Object -First 1; " ^
  "    if ($match -and ((Get-ProcPort $match.CommandLine) -eq $port)) { " ^
  "      Stop-ProcGracefully $filePid; $stoppedIds += $filePid " ^
  "    } " ^
  "  } " ^
  "}; " ^
  "if ($stoppedIds.Count -eq 0) { " ^
  "  $cmdTargets = @($allJarProcs | Where-Object { (Get-ProcPort $_.CommandLine) -eq $port }); " ^
  "  foreach ($p in $cmdTargets) { Stop-ProcGracefully ([int]$p.ProcessId); $stoppedIds += [int]$p.ProcessId } " ^
  "}; " ^
  "if (Test-Path -LiteralPath $pidFile) { " ^
  "  $rawPid = (Get-Content -LiteralPath $pidFile -ErrorAction SilentlyContinue | Select-Object -First 1); " ^
  "  $cleanPid = -1; if ($rawPid -and ($rawPid.Trim() -match '^\d+$')) { $cleanPid = [int]$rawPid.Trim() }; " ^
  "  if ($cleanPid -lt 0 -or ($stoppedIds -contains $cleanPid) -or -not (Get-Process -Id $cleanPid -ErrorAction SilentlyContinue)) { Remove-Item -LiteralPath $pidFile -Force -ErrorAction SilentlyContinue } " ^
  "}; " ^
  "if ($stoppedIds.Count -gt 0) { exit 10 } else { exit 0 }"
if "%ERRORLEVEL%"=="10" set "STOPPED=1"

if "%STOPPED%"=="1" (
    echo [完成] DB Migration Tester ^(端口 %PORT%^) 已关闭。
) else (
    echo [提示] 未发现监听端口 %PORT% 的 DB Migration Tester 进程。
)

if not "%NO_PAUSE%"=="1" timeout /t 3 >nul
exit /b 0
