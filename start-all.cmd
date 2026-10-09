@echo off
setlocal EnableDelayedExpansion

REM ============================================================
REM  kb-platform one-click start
REM
REM  Usage:
REM      start-all.cmd           backend 8081 + nginx 80      ->  http://localhost/
REM      start-all.cmd dev       backend 8081 + Vite 5173     ->  http://localhost:5173/
REM
REM  Two modes:
REM      default  nginx mode - serves kb-web\dist. Use this to see / demo the product.
REM      dev      mode       - Vite dev server, hot reload. Use this while coding.
REM  Both modes start exactly one frontend.
REM
REM  PURE ASCII ON PURPOSE. Do not add non-ASCII text, and do not add "chcp".
REM  A .cmd that combines "chcp 65001" with non-ASCII text makes cmd.exe lose
REM  its read offset inside the file and execute mid-line garbage. Also avoid
REM  parentheses and "!" inside echo lines that sit inside if/else blocks:
REM  a stray ")" closes the block early, and "!" is eaten by delayed expansion.
REM  Measured both failure modes on this machine. Chinese docs: README.md,
REM  nginx\README.md, kb-web\README.md.
REM ============================================================

cd /d "%~dp0"

set "MODE=%~1"
if /i "%MODE%"=="dev" (set "MODE=dev") else (set "MODE=nginx")

echo ============================================================
echo   kb-platform start      mode: %MODE%
echo ============================================================
echo.

REM ---------- 0. frontend deps ----------
if exist "%~dp0kb-web\node_modules" (
    echo [0/3] frontend deps: found, skip.
) else (
    echo [0/3] frontend deps: missing, installing ...
    echo       this machine needs --ignore-scripts, see README
    pushd "%~dp0kb-web"
    call npm install --ignore-scripts --no-fund --no-audit
    popd
    if not exist "%~dp0kb-web\node_modules" goto dep_failed
)
echo.

REM ---------- 1. backend ----------
echo [1/3] starting backend kb-java on port 8081 ...
start "kb-java :8081" /d "%~dp0kb-java" cmd /k run-dev.cmd
echo       new window opened. first run compiles, allow 20-40 seconds.
echo.

REM ---------- 2. frontend ----------
if /i "%MODE%"=="dev" (
    echo [2/3] starting Vite dev server on port 5173 ...
    start "kb-web :5173" /d "%~dp0kb-web" cmd /k npm run dev
    echo       new window opened.
) else (
    echo [2/3] checking frontend build ...
    if exist "%~dp0kb-web\dist\index.html" (
        echo       kb-web\dist is ready, skip build.
        echo       after changing frontend code, run:  kb-web\npm run build
    ) else (
        echo       kb-web\dist missing, building now, about 15 seconds ...
        pushd "%~dp0kb-web"
        call npm run build
        popd
        if not exist "%~dp0kb-web\dist\index.html" goto build_failed
        echo       build done.
    )
)
echo.

REM ---------- 3. nginx ----------
if /i "%MODE%"=="dev" (
    echo [3/3] dev mode: nginx not started, use port 5173 instead.
) else (
    echo [3/3] starting nginx on port 80 ...
    pushd "%~dp0nginx"
    call nginx.cmd start
    popd
)
echo.

echo ============================================================
if /i "%MODE%"=="dev" (
    echo   open  http://localhost:5173/
) else (
    echo   open  http://localhost/
)
echo ============================================================
echo.
echo   The page loads before the backend is ready; the overview page
echo   will say the backend is not reachable. Wait 20-40s, then hit
echo   the reload button on that page.
echo.
echo   Stop:
echo       nginx       -^>  nginx\nginx.cmd stop
echo       backend     -^>  Ctrl+C in its window, or just close it
echo       vite        -^>  Ctrl+C in its window
echo.
goto end

:dep_failed
echo.
echo [x] npm install failed. See the error above.
echo     Known issue on this machine: the plain install hangs in the
echo     esbuild postinstall with EBUSY, hence --ignore-scripts.
echo     Retry manually:  cd kb-web   then   npm install --ignore-scripts
goto end

:build_failed
echo.
echo [x] vite build failed. See the output above.
echo     Retry manually:  cd kb-web   then   npm run build
goto end

:end
echo Press any key to close this window ...
pause >nul
endlocal
