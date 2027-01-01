@echo off
setlocal enabledelayedexpansion
chcp 65001 >nul
cd /d "%~dp0"

if "%PORT%"=="" set "PORT=8080"
if "%DATA_DIR%"=="" set "DATA_DIR=%~dp0migration-data"
if "%JAVA_OPTS%"=="" set "JAVA_OPTS=-Xms256m -Xmx1024m"
set "APP_DIR=%~dp0"
if not "%JAR_FILE%"=="" goto :jar_resolved
if exist "%~dp0db-migration-tester-0.10.0.jar" (
    set "JAR_FILE=%~dp0db-migration-tester-0.10.0.jar"
    goto :jar_resolved
)
for /f "usebackq delims=" %%F in (`powershell -NoProfile -ExecutionPolicy Bypass -Command "$best = @(Get-ChildItem -LiteralPath $env:APP_DIR -Filter 'db-migration-tester-*.jar' -File -ErrorAction SilentlyContinue | ForEach-Object { $v = [long[]]@(0,0,0,0); $rel = 0; $ok = 0; if ($_.BaseName -match '^db-migration-tester-(\d+(?:\.\d+)*)(?:-(.+))?$') { $ok = 1; $parts = $Matches[1].Split('.'); for ($i = 0; $i -lt [Math]::Min($parts.Length, 4); $i++) { try { $v[$i] = [long]$parts[$i] } catch {} }; if (-not $Matches.ContainsKey(2)) { $rel = 1 } }; [PSCustomObject]@{ Path = $_.FullName; Ok = $ok; V0 = $v[0]; V1 = $v[1]; V2 = $v[2]; V3 = $v[3]; Rel = $rel; Name = $_.Name } } | Sort-Object -Descending -Property Ok, V0, V1, V2, V3, Rel, Name | Select-Object -First 1); if ($best.Count -gt 0) { Write-Output $best[0].Path }"`) do (
    if not defined JAR_FILE set "JAR_FILE=%%F"
)
if "%JAR_FILE%"=="" (
    if exist "%~dp0db-migration-tester.jar" (
        set "JAR_FILE=%~dp0db-migration-tester.jar"
    ) else (
        set "JAR_FILE=%~dp0db-migration-tester-0.10.0.jar"
    )
)
:jar_resolved
set "PID_FILE=%~dp0app.pid"
set "OUT_LOG=%~dp0app.log"
set "ERR_LOG=%~dp0app-error.log"

if not exist "%JAR_FILE%" (
    echo [错误] 未找到可执行 JAR 文件: "%JAR_FILE%"
    if not "%NO_PAUSE%"=="1" pause
    exit /b 1
)

if defined JAVA_HOME (
    if exist "%JAVA_HOME%\bin\java.exe" (
        set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
    )
)
if not defined JAVA_EXE set "JAVA_EXE=java"

where "%JAVA_EXE%" >nul 2>&1
if errorlevel 1 (
    if not exist "%JAVA_EXE%" (
        echo [错误] 未检测到 Java 运行环境，请确认已安装 JDK 1.8 并配置 PATH 或 JAVA_HOME。
        if not "%NO_PAUSE%"=="1" pause
        exit /b 1
    )
)

if not exist "%PID_FILE%" goto :after_pid_check
set "OLD_PID="
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$raw = (Get-Content -LiteralPath $env:PID_FILE -ErrorAction SilentlyContinue | Select-Object -First 1); " ^
  "if ($raw -and ($raw.Trim() -match '^\d+$')) { " ^
  "  $pidVal = [int]$raw.Trim(); " ^
  "  $proc = Get-CimInstance Win32_Process -Filter ('ProcessId=' + $pidVal) -ErrorAction SilentlyContinue; " ^
  "  if ($proc -and ($proc.Name -match '^javaw?\.exe$') -and ($proc.CommandLine -match 'db-migration-tester(?:-[^\s\x22''/\\]+)?\.jar')) { exit 10 } " ^
  "}; exit 0"
if "%ERRORLEVEL%"=="10" (
    set /p OLD_PID=<"%PID_FILE%"
    echo [提示] DB Migration Tester 已在运行中 ^(PID: !OLD_PID!^)。
    echo 访问地址: http://127.0.0.1:%PORT%
    if not "%NO_OPEN_BROWSER%"=="1" start "" "http://127.0.0.1:%PORT%"
    if not "%NO_PAUSE%"=="1" timeout /t 3 >nul
    exit /b 0
)
del /f /q "%PID_FILE%" >nul 2>&1
:after_pid_check

echo 正在启动 DB Migration Tester ^(端口: %PORT%^) ...
echo 数据目录: %DATA_DIR%
echo 日志文件: %OUT_LOG%

powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$q = [char]34; " ^
  "function QuoteArg([string]$s) { if ($s -match '[\s\x22]') { return $q + ($s -replace '(\\+)(?=\x22|$)', '$1$1' -replace '\x22', ('\' + $q)) + $q }; return $s }; " ^
  "$java = $env:JAVA_EXE; $opts = @($env:JAVA_OPTS -split '\s+' | Where-Object { $_ }); " ^
  "$rawArgs = @($opts + @('-jar', $env:JAR_FILE, ('--port=' + $env:PORT), ('--data=' + $env:DATA_DIR))); " ^
  "$argsList = @($rawArgs | ForEach-Object { QuoteArg $_ }); " ^
  "$p = Start-Process -FilePath $java -ArgumentList $argsList -WorkingDirectory $env:APP_DIR -WindowStyle Hidden -RedirectStandardOutput $env:OUT_LOG -RedirectStandardError $env:ERR_LOG -PassThru; " ^
  "Set-Content -Path $env:PID_FILE -Value $p.Id -Encoding ASCII"

if errorlevel 1 (
    echo [错误] 启动 Java 进程失败，请检查日志: "%ERR_LOG%"
    if not "%NO_PAUSE%"=="1" pause
    exit /b 1
)

set /p NEW_PID=<"%PID_FILE%"
echo 进程已启动 ^(PID: %NEW_PID%^)，正在等待服务就绪...

powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$pidVal = [int]$env:NEW_PID; $url = 'http://127.0.0.1:' + $env:PORT + '/'; " ^
  "for ($i = 0; $i -lt 60; $i++) { " ^
  "  if (-not (Get-Process -Id $pidVal -ErrorAction SilentlyContinue)) { exit 2 } " ^
  "  try { $r = Invoke-WebRequest -UseBasicParsing -Uri $url -TimeoutSec 2; if ($r.StatusCode -eq 200) { exit 0 } } catch {} " ^
  "  Start-Sleep -Milliseconds 500 " ^
  "}; exit 1"
set "WAIT_RC=%ERRORLEVEL%"

if "%WAIT_RC%"=="0" (
    echo.
    echo ============================================================
    echo   DB Migration Tester 启动成功！
    echo   本机访问: http://127.0.0.1:%PORT%
    echo   内网访问: http://^<本机内网IP^>:%PORT%
    echo   进程 PID: %NEW_PID%
    echo   如需停止请双击 stop.bat
    echo ============================================================
    if not "%NO_OPEN_BROWSER%"=="1" start "" "http://127.0.0.1:%PORT%"
    if not "%NO_PAUSE%"=="1" timeout /t 3 >nul
    exit /b 0
)

if "%WAIT_RC%"=="2" (
    echo [错误] 服务进程意外退出，最近日志如下:
    if exist "%OUT_LOG%" powershell -NoProfile -Command "Get-Content -LiteralPath $env:OUT_LOG -Tail 20"
    if exist "%ERR_LOG%" powershell -NoProfile -Command "Get-Content -LiteralPath $env:ERR_LOG -Tail 20"
    del /f /q "%PID_FILE%" >nul 2>&1
    if not "%NO_PAUSE%"=="1" pause
    exit /b 1
)

echo [提示] 服务仍在初始化中 ^(PID: %NEW_PID%^)，请稍后访问 http://127.0.0.1:%PORT% 或查看 "%OUT_LOG%"。
if not "%NO_PAUSE%"=="1" timeout /t 4 >nul
exit /b 0
