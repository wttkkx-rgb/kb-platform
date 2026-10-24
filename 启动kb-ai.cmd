@echo off
REM ============================================================
REM  kb-ai (Python FastAPI) quick start - port 8000
REM  Double-click me. Keep the window open while using the app.
REM  If port 8000 is already in use, another instance is running
REM  - do not start a second one.
REM ============================================================
title kb-ai :8000  (keep this window open)
cd /d F:\AllBigProject\kb-platform\kb-ai

set KB_AI_INTERNAL_TOKEN=kb-platform-dev-only-internal-token-please-replace-0123456789
set KB_AI_EMBEDDING_PROVIDER=openai
set KB_AI_EMBEDDING_MODEL=qwen3-embedding:4b
set KB_AI_EMBEDDING_BASE_URL=http://127.0.0.1:11434/v1
set KB_AI_JAVA_BASE_URL=http://127.0.0.1:8081
set KB_AI_DATA_DIR=F:\AllBigProject\kb-platform\kb-ai\data

C:\Users\ASUS\.workbuddy\binaries\python\envs\default\Scripts\python.exe -m uvicorn app.main:app --host 127.0.0.1 --port 8000

echo.
echo [x] kb-ai stopped or failed to start (see messages above).
pause