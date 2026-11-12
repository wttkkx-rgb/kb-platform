"""kb-ai 的 FastAPI 应用装配。

启动方式（见 README）：

    <venv>/Scripts/python.exe -m uvicorn app.main:app --host 127.0.0.1 --port 8000

【为什么启动时要 `get_settings()` 一次】
`Settings.validate()` 会检查 `KB_AI_INTERNAL_TOKEN` 之类"缺了就会静默出错"的配置。
放在模块加载时调用，效果是**配置不对就起不来**，而不是等第一个回调撞 401 才暴露 ——
与 Java 侧 `AiProperties` / `InternalTokenFilter` 的 fail-fast 同一个思路。
"""

from __future__ import annotations

import logging
import sys
from contextlib import asynccontextmanager

from fastapi import APIRouter, Depends, FastAPI, Request

from . import __version__, errors, tracing
from .api import chat as chat_api
from .api import ingest as ingest_api
from .api import purge as purge_api
from .api import retrieve as retrieve_api
from .api import segment as segment_api
from .auth import require_internal_token
from .config import Settings, get_settings
from .embedding import build_provider
from .ingest import jobs, worker
from .llm.capability import system_provider as llm_system_provider
from .store import bm25, db


class _TraceIdFilter(logging.Filter):
    """把当前 traceId 塞进每条日志记录，等价于 Java 侧日志模式里的 `%X{traceId}`。

    用 Filter 而不是 LoggerAdapter：后者要给每个模块的 logger 各包一层，
    而 Filter 挂在 root handler 上，所有 logger（含第三方库）一次生效。
    """

    def filter(self, record: logging.LogRecord) -> bool:
        record.trace_id = tracing.current() or "-"
        return True


def _configure_logging() -> None:
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(
        logging.Formatter(
            fmt="%(asctime)s %(levelname)-5s [%(trace_id)s] %(name)s - %(message)s",
            datefmt="%Y-%m-%d %H:%M:%S",
        )
    )
    handler.addFilter(_TraceIdFilter())

    root = logging.getLogger()
    root.handlers.clear()
    root.addHandler(handler)
    root.setLevel(logging.INFO)

    # 第三方库的噪声：jieba 加载词典时很吵、httpx 每个请求一行 —— 降到 WARNING，
    # 出问题时把它们单独调回 DEBUG 即可（都在这一处，不用满仓库找）。
    for noisy in ("jieba", "httpx", "httpcore"):
        logging.getLogger(noisy).setLevel(logging.WARNING)


def _install_trace_middleware(app: FastAPI, settings: Settings) -> None:
    @app.middleware("http")
    async def trace_middleware(request: Request, call_next):
        # 沿用上游（Java）传来的 X-Trace-Id，不合规就自己生成一个 ——
        # 判定规则与 Java 的 TraceId.sanitize 逐字一致，见 app/tracing.py。
        trace_id = tracing.resolve(request.headers.get(settings.trace_id_header))
        token = tracing.bind(trace_id)
        try:
            response = await call_next(request)
        finally:
            # 必须复位：uvicorn 的工作协程是复用的，不清理会让下一个请求
            # 继承上一个请求的 traceId（日志串成一团，比没有还糟）。
            # 注意 background task 在本行之后才执行 —— 所以后台任务要**显式**
            # 接收 trace_id 并自己 bind（见 app/ingest/service.py）。
            tracing.unbind(token)
        response.headers[settings.trace_id_header] = trace_id
        return response


def create_app() -> FastAPI:
    _configure_logging()
    settings = get_settings()  # 配置不对在这里就抛，进程起不来
    db.init_schema(settings.db_path)
    jobs.init_schema(settings.db_path)

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        runner = worker.IngestWorker(get_settings())
        app.state.ingest_worker = runner
        runner.start()
        try:
            yield
        finally:
            runner.stop()

    logger = logging.getLogger(__name__)
    logger.info(
        "kb-ai %s 启动：dataDir=%s javaBaseUrl=%s embeddingProvider=%s internalToken=已配置(%d 字节)",
        __version__, settings.data_dir, settings.java_base_url,
        settings.embedding_provider, len(settings.internal_token),
    )
    store_summary = db.summary(settings.db_path)
    logger.info(
        "切片库就绪：%s（切片 %d / 文档 %d / 知识库 %d）",
        settings.db_path, store_summary["chunks"], store_summary["docs"], store_summary["kbs"],
    )
    if not build_provider(settings).configured:
        logger.warning(
            "embedding provider = none：vector / hybrid 检索会返回 503，只有 bm25 可用。"
            "这是 2026-10-16 的阶段性选择，不是故障。"
        )
    # 启动时用"空凭据"探一次，只为把结论打进启动日志 —— 真判断在每次请求里
    # （凭据可以来自请求头，启动时看不到）。分成两条 WARN 而不是一条，
    # 是因为它们的处置方式不同：embedding 影响检索模式，LLM 影响"要不要生成"。
    if not llm_system_provider(settings).configured:
        logger.warning(
            "系统级 llm 配置 = none：只有请求头带齐 X-Ai-Base-Url + X-Ai-Model 时才会真调模型"
            "（Java 代传平台聊天模型配置）；两者都没有时 /ai/chat 的生成路径返回 503，"
            "**拒答路径照常可用**。"
        )

    app = FastAPI(
        title="kb-ai",
        version=__version__,
        lifespan=lifespan,
        description="企业智能知识库Agent平台的 AI 计算服务：文档解析切片、检索、生成（RAG）。",
    )
    errors.install(app)
    _install_trace_middleware(app, settings)
    # Authenticate every business route before reading data, queuing tasks or using models.
    ai_router = APIRouter(prefix="/ai", dependencies=[Depends(require_internal_token)])
    ai_router.include_router(ingest_api.router, tags=["ai"])
    ai_router.include_router(retrieve_api.router, tags=["ai"])
    ai_router.include_router(chat_api.router, tags=["ai"])
    ai_router.include_router(segment_api.router, tags=["ai"])
    ai_router.include_router(purge_api.router, tags=["ops"])
    app.include_router(ai_router)

    @app.get("/health", tags=["ops"])
    def health() -> dict:
        """健康检查 + 一眼能看懂的现状。

        **刻意把"能力状态"暴露出来**（embedding 有没有配置、库里有几条切片）：
        排查"为什么检索不到东西"时，这两个数比任何日志都快 ——
        库里 0 条切片和"有切片但过滤掉了"是完全不同的两个问题。
        """
        summary = db.summary(settings.db_path)
        provider = build_provider(settings)
        # ★ 必须走 `system_provider`（它内部用 system_credential 装配），不能传空凭据 ——
        #   传空的会让这里永远报 configured=false（2026-10-17 真机踩到：
        #   /health 说没模型，而同一台机器上问答答得好好的，验收脚本按错的支路跑了四条）。
        llm = llm_system_provider(settings)
        return {
            "status": "UP",
            "version": __version__,
            "embedding": {"provider": provider.name, "configured": provider.configured},
            # 与 embedding 同一条理由：排查"为什么问答答不出来"时，
            # "模型没配"和"没召回"是两个完全不同的问题，而这个字段一眼就能分开。
            "llm": {"provider": llm.name, "configured": llm.configured},
            "store": summary,
            "bm25TokenCache": bm25.cache_size(),
            "ingestJobs": jobs.summary(settings.db_path),
        }

    return app


app = create_app()
