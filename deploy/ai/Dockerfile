# syntax=docker/dockerfile:1
FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1
WORKDIR /app

COPY kb-ai/requirements.txt ./requirements.txt
RUN pip install --no-cache-dir -r requirements.txt \
    && groupadd --gid 10001 kb \
    && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin kb \
    && mkdir -p /var/lib/kb/storage /var/lib/kb/ai \
    && chown 10001:10001 /var/lib/kb/ai

COPY kb-ai/app ./app
USER 10001:10001
EXPOSE 8000
# 单进程保留现有 SQLite / 进程内缓存语义，原文件卷由 Compose 以只读方式挂载。
CMD ["python", "-m", "uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000", "--workers", "1"]
