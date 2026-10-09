@echo off
setlocal EnableDelayedExpansion

REM ============================================================
REM  kb-platform / nginx control
REM
REM  Usage:
REM      nginx.cmd              same as "start"  (double-click works)
REM      nginx.cmd start
REM      nginx.cmd stop
REM      nginx.cmd restart
REM      nginx.cmd reload       after editing conf\*.conf
REM      nginx.cmd test         syntax check only, does not start
REM      nginx.cmd status
REM
REM  WHY THIS FILE IS PURE ASCII  --  do not add non-ASCII text here.
REM  A .cmd that combines "chcp 65001" with non-ASCII text makes cmd.exe
REM  lose its read offset inside the file (the codepage changes while the
REM  file is still being read) and it starts executing mid-line garbage.
REM  Measured on this machine: hundreds of "is not recognized as an
REM  internal or external command" plus "Maximum setlocal recursion level
REM  reached", and the script never reached its own code.
REM  Chinese documentation lives in README.md next to this file.
REM
REM  -p (prefix) is mandatory and points at THIS folder:
REM      1) logs\ and temp\ are written here, not into the nginx install
REM      2) the default -c resolves to <prefix>\conf\nginx.conf, i.e. ours
REM      3) include / root relative paths are resolved against it
REM    kb.conf uses "root ../kb-web/dist", which only works with this -p.
REM ============================================================

set "ACTION=%~1"
if "%ACTION%"=="" set "ACTION=start"

set "PREFIX=%~dp0"
set "PREFIX=%PREFIX:\=/%"
if "%PREFIX:~-1%"=="/" set "PREFIX=%PREFIX:~0,-1%"

set "NGINX_EXE="

REM (1) Hardcode if you want to:
REM set "NGINX_EXE=D:\develop\nginx\nginx.exe"

REM (2) Otherwise auto-detect, in order.
if not defined NGINX_EXE if defined NGINX_HOME if exist "%NGINX_HOME%\nginx.exe" set "NGINX_EXE=%NGINX_HOME%\nginx.exe"
if not defined NGINX_EXE if exist "D:\develop\nginx-1.30.4\nginx-1.30.4\nginx.exe" set "NGINX_EXE=D:\develop\nginx-1.30.4\nginx-1.30.4\nginx.exe"
if not defined NGINX_EXE if exist "D:\develop\nginx\nginx.exe"            set "NGINX_EXE=D:\develop\nginx\nginx.exe"
if not defined NGINX_EXE if exist "C:\nginx\nginx.exe"                    set "NGINX_EXE=C:\nginx\nginx.exe"
if not defined NGINX_EXE if exist "D:\nginx\nginx.exe"                    set "NGINX_EXE=D:\nginx\nginx.exe"
if not defined NGINX_EXE if exist "%~dp0nginx.exe"                        set "NGINX_EXE=%~dp0nginx.exe"

REM fallback: any D:\develop\nginx* folder, including a doubled-up level.
REM Only the executable is borrowed; prefix and conf are pinned by this
REM script, so it can never pick up another project's configuration.
if not defined NGINX_EXE for /d %%d in ("D:\develop\nginx*") do (
    if not defined NGINX_EXE if exist "%%~fd\nginx.exe" set "NGINX_EXE=%%~fd\nginx.exe"
    if not defined NGINX_EXE for /d %%e in ("%%~fd\*") do if not defined NGINX_EXE if exist "%%~fe\nginx.exe" set "NGINX_EXE=%%~fe\nginx.exe"
)
if not defined NGINX_EXE for /f "delims=" %%i in ('where nginx.exe 2^>nul') do if not defined NGINX_EXE set "NGINX_EXE=%%i"

if not defined NGINX_EXE goto no_nginx

if /i "%ACTION%"=="start"   goto do_start
if /i "%ACTION%"=="stop"    goto do_stop
if /i "%ACTION%"=="restart" goto do_restart
if /i "%ACTION%"=="reload"  goto do_reload
if /i "%ACTION%"=="test"    goto do_test
if /i "%ACTION%"=="status"  goto do_status

echo [x] Unknown argument: %ACTION%
goto usage


REM ============================================================
REM  actions
REM ============================================================

:do_start
call :start_core
goto end

:do_stop
call :stop_core
goto end

:do_restart
call :stop_core
call :sleep1
call :start_core
goto end

:do_reload
echo [*] Checking config...
"%NGINX_EXE%" -p "%PREFIX%" -t
if errorlevel 1 goto conf_failed
"%NGINX_EXE%" -p "%PREFIX%" -s reload
if errorlevel 1 (
    echo [x] Reload failed. If nginx was not running, use:  nginx.cmd start
) else (
    echo [ok] Config reloaded. No restart needed.
)
goto end

:do_test
echo [*] Checking config...
"%NGINX_EXE%" -p "%PREFIX%" -t
if errorlevel 1 goto conf_failed
echo [ok] Syntax OK.
goto end

:do_status
call :is_running
if errorlevel 1 (
    echo [i] nginx is NOT running.
) else (
    echo [ok] nginx is running.
    echo      web root : %~dp0..\kb-web\dist
    echo      open     : http://localhost/
)
goto end


REM ============================================================
REM  subroutines
REM ============================================================

:start_core
echo nginx  : %NGINX_EXE%
echo prefix : %PREFIX%
echo.

"%NGINX_EXE%" -p "%PREFIX%" -t
if errorlevel 1 goto conf_failed

if not exist "%~dp0..\kb-web\dist\index.html" (
    echo [warn] kb-web\dist\index.html not found - frontend is not built yet.
    echo     Run these first:
    echo         cd /d "%~dp0..\kb-web"
    echo         npm install --ignore-scripts
    echo         npm run build
    echo     Starting anyway, but the page will be 404.
    echo.
)

echo [*] Starting nginx...
start "kb-nginx" /min "%NGINX_EXE%" -p "%PREFIX%"
call :sleep1

call :is_running
if errorlevel 1 (
    echo [x] nginx did not start. Check: %~dp0logs\error.log
) else (
    echo [ok] nginx started.
    echo      open     : http://localhost/
    echo      web root : %~dp0..\kb-web\dist
    echo      proxy    : /api/  to  http://127.0.0.1:8081
    echo.
    echo      Note: the page loads even if the backend is down,
    echo            but /api will return 502. Start backend: kb-java\run-dev.cmd
    echo      Note: /actuator/ is served to localhost only - 403 from outside.
)
exit /b 0

:stop_core
call :is_running
if errorlevel 1 (
    echo [i] nginx is NOT running.
    exit /b 0
)
echo [*] Stopping nginx...
"%NGINX_EXE%" -p "%PREFIX%" -s stop
call :sleep1
call :is_running
if errorlevel 1 (
    echo [ok] Stopped.
) else (
    echo [x] Still running. Force it: taskkill /im nginx.exe /f
)
exit /b 0

:is_running
tasklist /fi "imagename eq nginx.exe" 2>nul | findstr /i "nginx.exe" >nul
exit /b %errorlevel%

:sleep1
ping -n 2 127.0.0.1 >nul 2>&1
exit /b 0


REM ============================================================
REM  exits
REM ============================================================

:conf_failed
echo.
echo [x] Config check FAILED. nginx was not started. See the line above.
echo     Most common cause: edited the root path in kb.conf, or a missing semicolon.
goto end

:no_nginx
echo [x] nginx.exe not found.
echo     Searched: %%NGINX_HOME%%, D:\develop\nginx-1.30.4\nginx-1.30.4,
echo               D:\develop\nginx*, C:\nginx, D:\nginx, this folder, PATH.
echo.
echo     Option A: download nginx-*-windows.zip and unzip to D:\develop\nginx
echo               http://nginx.org/en/download.html
echo     Option B: unzip anywhere, then hardcode NGINX_EXE near the top of this file.
echo.
echo     Do NOT unzip into this folder: the distribution ships its own
echo     conf\nginx.conf and would clash with ours.
goto end

:usage
echo Usage: nginx.cmd [start ^| stop ^| restart ^| reload ^| test ^| status]
goto end

:end
endlocal
exit /b 0
