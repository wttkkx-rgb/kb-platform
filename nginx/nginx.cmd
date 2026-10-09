@echo off
chcp 65001 >nul
setlocal EnableDelayedExpansion

REM ============================================================
REM  kb-platform ｜ nginx 控制脚本
REM
REM  用法：
REM      nginx.cmd            启动（双击本文件等于这个）
REM      nginx.cmd start      启动
REM      nginx.cmd stop       停止
REM      nginx.cmd restart    重启
REM      nginx.cmd reload     重载配置（改完 conf/ 下的 .conf 后用）
REM      nginx.cmd test       只检查配置语法，不启动
REM      nginx.cmd status     看有没有在跑
REM
REM  ★ nginx 的 prefix 被强制指到本目录（%~dp0），原因：
REM      1) logs/ 和 temp/ 会写在本目录，不污染 nginx 安装目录
REM      2) conf/nginx.conf、conf/conf.d/*.conf、mime.types 这些相对路径才对得上
REM      3) kb.conf 里的 `root ../kb-web/dist` 也是相对 prefix 解析的
REM    所以命令行里的 -p 不能省；这就是本脚本存在的理由。
REM ============================================================

set "ACTION=%~1"
if "%ACTION%"=="" set "ACTION=start"

REM ---- 本目录，转成正斜杠并去掉结尾的斜杠（nginx 在 Windows 上认正斜杠） ----
set "PREFIX=%~dp0"
set "PREFIX=%PREFIX:\=/%"
if "%PREFIX:~-1%"=="/" set "PREFIX=%PREFIX:~0,-1%"

REM ---- 找 nginx.exe ----
set "NGINX_EXE="

REM ① 想写死路径就取消下面这行的注释并改成自己的
REM set "NGINX_EXE=D:\develop\nginx\nginx.exe"

REM ② 否则按顺序自动找
if not defined NGINX_EXE if defined NGINX_HOME if exist "%NGINX_HOME%\nginx.exe" set "NGINX_EXE=%NGINX_HOME%\nginx.exe"
REM    本机实测位置（2026-10-09）：nginx 1.30.4，解压时多套了一层同名目录
if not defined NGINX_EXE if exist "D:\develop\nginx-1.30.4\nginx-1.30.4\nginx.exe" set "NGINX_EXE=D:\develop\nginx-1.30.4\nginx-1.30.4\nginx.exe"
if not defined NGINX_EXE if exist "D:\develop\nginx\nginx.exe"            set "NGINX_EXE=D:\develop\nginx\nginx.exe"
if not defined NGINX_EXE if exist "C:\nginx\nginx.exe"                    set "NGINX_EXE=C:\nginx\nginx.exe"
if not defined NGINX_EXE if exist "D:\nginx\nginx.exe"                    set "NGINX_EXE=D:\nginx\nginx.exe"
if not defined NGINX_EXE if exist "%~dp0nginx.exe"                        set "NGINX_EXE=%~dp0nginx.exe"

REM 兜底：D:\develop 下任何 nginx* 目录（含多套一层的情况）。
REM 只借用它的可执行文件 —— prefix 和 conf 都由本脚本显式指定，
REM 所以哪怕借用了别的项目那份 nginx，也绝不会读它的配置。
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

echo [x] 不认识这个参数: %ACTION%
goto usage


REM ============================================================
REM  动作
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
echo [*] 先检查配置语法 ...
"%NGINX_EXE%" -p "%PREFIX%" -t
if errorlevel 1 goto conf_failed
"%NGINX_EXE%" -p "%PREFIX%" -s reload
if errorlevel 1 (
    echo [x] 重载失败。如果 nginx 本来没在跑，用:  nginx.cmd start
) else (
    echo [ok] 配置已重载，不用重启进程。
)
goto end

:do_test
echo [*] 检查配置语法 ...
"%NGINX_EXE%" -p "%PREFIX%" -t
if errorlevel 1 goto conf_failed
echo [ok] 语法没问题。
goto end

:do_status
call :is_running
if errorlevel 1 (
    echo [i] nginx 没在跑。
) else (
    echo [ok] nginx 在跑。
    echo      静态目录: %~dp0..\kb-web\dist
    echo      访问地址: http://localhost/
)
goto end


REM ============================================================
REM  内部子过程
REM ============================================================

:start_core
echo nginx :  %NGINX_EXE%
echo prefix:  %PREFIX%
echo.

"%NGINX_EXE%" -p "%PREFIX%" -t
if errorlevel 1 goto conf_failed

if not exist "%~dp0..\kb-web\dist\index.html" (
    echo [!] 找不到 kb-web\dist\index.html —— 前端还没构建。
    echo     先执行下面两步，再回来启动：
    echo         cd /d "%~dp0..\kb-web"
    echo         npm install
    echo         npm run build
    echo     现在照样能启动，但打开页面会是 404。
    echo.
)

echo [*] 启动 nginx ...
start "kb-nginx" /min "%NGINX_EXE%" -p "%PREFIX%"
call :sleep1

call :is_running
if errorlevel 1 (
    echo [x] nginx 没起来。看错误日志: %~dp0logs\error.log
) else (
    echo [ok] nginx 已启动。
    echo      页面    : http://localhost/
    echo      静态目录: %~dp0..\kb-web\dist
    echo      反代    : /api/  转给  http://127.0.0.1:8081
    echo.
    echo      提醒: 后端没启动时页面照样打得开，但 /api 会返回 502。
    echo            后端启动:  kb-java\run-dev.cmd
    echo      提醒: /actuator/ 只放行本机，外部访问是 403，这是故意的。
)
exit /b 0

:stop_core
call :is_running
if errorlevel 1 (
    echo [i] nginx 本来就没在跑。
    exit /b 0
)
echo [*] 停止 nginx ...
"%NGINX_EXE%" -p "%PREFIX%" -s stop
call :sleep1
call :is_running
if errorlevel 1 (
    echo [ok] 已停止。
) else (
    echo [x] 还在跑。可以强制结束: taskkill /im nginx.exe /f
)
exit /b 0

:is_running
tasklist /fi "imagename eq nginx.exe" 2>nul | findstr /i "nginx.exe" >nul
exit /b %errorlevel%

:sleep1
ping -n 2 127.0.0.1 >nul 2>&1
exit /b 0


REM ============================================================
REM  出口
REM ============================================================

:conf_failed
echo.
echo [x] 配置检查没过，nginx 没有启动。看上面报的那一行。
echo     最常见的原因: 改过 kb.conf 里的 root 路径，或者漏了分号。
goto end

:no_nginx
echo [x] 没找到 nginx.exe。
echo     已查过: %%NGINX_HOME%%、D:\develop\nginx-1.30.4\nginx-1.30.4、D:\develop\nginx*、
echo             C:\nginx、D:\nginx、本目录，以及 PATH。
echo.
echo     装法二选一:
echo       A. 免安装版（推荐）: 下载 nginx-*-windows.zip，解压到 D:\develop\nginx
echo          下载页  http://nginx.org/en/download.html
echo       B. 解压到别处也行，然后把本文件上面那行 NGINX_EXE 写死成你的路径
echo.
echo     注意: 不要解压进本目录 —— 发行版自带 conf\nginx.conf，会和本目录的 conf\ 撞车。
goto end

:usage
echo 用法: nginx.cmd [start ^| stop ^| restart ^| reload ^| test ^| status]
goto end

:end
endlocal
exit /b 0
