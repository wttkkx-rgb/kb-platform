"""kb-ai 的运行时配置。

刻意**不引 pydantic-settings**：配置项就这么几个，标准库的 `os.environ` 足够用，
少一个依赖就少一处版本冲突。代价是要自己写类型转换 —— 都在下面的 `_env_int` 里。

命名与 Java 侧对齐：Java 用 Spring 的宽松绑定（`KB__AI__BASE_URL`），
这里用 `KB_AI_*`。两边都从环境变量读，不读配置文件 —— **本服务不持有密钥文件**，
真部署时由 compose / 进程管理器注入。

【为什么 `internal_token` 缺失要直接启动失败】
`kb-ai` 回调 Java 的 `/internal/**` 时要带 `X-Internal-Token`。这个值错了或漏了，
Java 的 `InternalTokenFilter` 会拒绝（401 + 10002），后果是：**文档状态永远停在 PARSING**，
而且 kb-ai 这边只会看到一次回调失败 —— 如果实现成"回调失败就算了"，
那整条链路上没有任何一处会报错，用户看到的是"传了文档，一直没好"。
所以与 Java 侧 `kb.internal.token` 同口径：缺失即拒绝启动。
"""

from __future__ import annotations

import os
import math
from dataclasses import dataclass, field
from pathlib import Path

# 请求头 / 契约里反复出现的常量，集中一处，避免各文件各写一遍字符串
TRACE_ID_HEADER = "X-Trace-Id"
INTERNAL_TOKEN_HEADER = "X-Internal-Token"

# traceId 的白名单与长度上限，**与 Java 的 TraceIdFilter 完全一致**（见 docs §1.2）。
# 上游传进来的头不可信：只放行这几种字符、且不超过 64 —— 否则日志里会出现
# 换行（伪造日志行）、控制字符（污染终端）之类的东西。
TRACE_ID_ALLOWED = set("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-")
TRACE_ID_MAX_LEN = 64

# 默认的数据目录：kb-ai/data（与工程同级）。已由 .gitignore 排除。
_DEFAULT_DATA_DIR = Path(__file__).resolve().parent.parent / "data"


def _env_str(name: str, default: str = "") -> str:
    value = os.environ.get(name)
    return default if value is None else value.strip()


def _env_int(name: str, default: int) -> int:
    raw = _env_str(name)
    if not raw:
        return default
    try:
        return int(raw)
    except ValueError as exc:  # 配置写错就启动失败，不要静默用默认值
        raise RuntimeError(f"环境变量 {name} 必须是整数，当前 = {raw!r}") from exc


def _env_float(name: str, default: float) -> float:
    raw = _env_str(name)
    if not raw:
        return default
    try:
        return float(raw)
    except ValueError as exc:
        raise RuntimeError(f"环境变量 {name} 必须是数字，当前 = {raw!r}") from exc


@dataclass(frozen=True)
class Settings:
    """一次进程生命周期内不变的配置快照。"""

    # ---- 监听 ----
    host: str = "127.0.0.1"
    port: int = 8000

    # ---- 存储 ----
    data_dir: Path = _DEFAULT_DATA_DIR

    # ---- 回调 Java（§3.7 的 /internal/**）----
    # 待定项 ⑩：Java 的 `callbackUrl` 字段给的是相对路径（`/internal/ai/callback/ingest`），
    # 需要一个 base 才能发出去。本机两个服务都在 127.0.0.1 上，所以默认指向 8081。
    java_base_url: str = "http://127.0.0.1:8081"
    internal_token: str = ""
    callback_timeout_seconds: float = 10.0

    # ---- Embedding（见 app/embedding/）----
    # 取值 `none` 表示"系统未接向量检索"：vector / hybrid 模式会明确报 503，
    # **不会退化成某种假实现**。`openai` = OpenAI 兼容 `/v1/embeddings`
    # （本机 Ollama 的 qwen3-embedding:4b），在 app/embedding/openai_compat.py。
    embedding_provider: str = "none"
    embedding_model: str = ""
    embedding_base_url: str = ""
    embedding_api_key: str = ""

    # ---- LLM（本轮同样是插槽，见 app/llm/）----
    # 取值 `none` 表示"系统未接大模型"：`/ai/chat` 的生成路径会明确报 503，
    # **不会返回假答案**（假答案比假向量更糟 —— 它会直接骗到看演示的人）。
    #
    # 【为什么这里保留 base_url / api_key 两项，而 Java 的每用户配置已经有了】
    # 因为它们是**两条不同的路**（待定项 ⑬）：
    #   - 系统级（这里）：全站一把 Key，覆盖不到"每人用自己那把"的诉求；
    #   - 每用户（Java `user_ai_config`）：由 Java 在出站请求头里代传
    #     （`X-Ai-Api-Key` / `X-Ai-Base-Url` / `X-Ai-Model`），kb-ai 无状态、不连库。
    # 两条路都留着但**谁优先必须写死**，否则会出现"明明配了系统级 Key 却还是 40006"
    # 这种查半天的问题。规则见 `api/chat.py` 的 `_resolve_credential`：
    # **请求头优先，系统级兜底**（请求头代表"用户自己选的那把"，比全站默认更该生效）。
    llm_provider: str = "none"
    llm_model: str = ""
    llm_base_url: str = ""
    llm_api_key: str = ""
    # 连不上模型服务要尽快失败（connect 超时固定 3s），但**读超时**是"两个增量之间的最长间隔"，
    # 不是整段回答的总时长 —— 流式响应里它是逐次读的，所以 60s 只意味着
    # "上游 60 秒一个字都没吐"才算超时。可调是因为不同上游的首字延迟差很多
    # （本地小模型可能 30s 才吐第一个字）。
    llm_timeout_seconds: float = 60.0

    # ---- `reasoning_effort` 透传（2026-10-23 加）----
    # 只对会先输出一段思考过程的模型有意义（qwen3 / o 系列 / deepseek-r1 等）。
    #
    # 【它**不是**"关思考"的开关 —— 别照着我第一版注释理解】
    # 本机实测 qwen3:4b + Ollama `/v1`，六种写法里没有一种真的关掉思考：
    #   | 写法 | 结果 |
    #   |-|-|
    #   | 裸请求 / `think:false` / 消息里 `/no_think` / `chat_template_kwargs` | 思考 277 字走 `reasoning` 字段，`content` 为空 |
    #   | `reasoning_effort="none"` | `reasoning` 空了，但**思考文本被塞进 `content`** |
    # 最后一种最坏：正文变成"首先，用户的问题是…我需要检查…"这种思考腔，还能被当成答案发给用户。
    # 所以我最初"3.9s 关掉了思考"的判断是错的 —— 那 3.9s 只是 KV 缓存热了，六种写法实测都是 6.5s 左右。
    #
    # 真正的解是**换一个不思考的模型**（qwen2.5 / llama3.1 这类）。
    # 这个字段仍然留着：它是 OpenAI 的标准参数，对支持的部署（比如 o 系列的 `low`）是有效的；
    # 但**默认空 = 不发**，且注释里明确别指望它关 qwen3 的思考。
    llm_reasoning_effort: str = ""

    # ---- 切片默认值（Java 侧每篇文档可以覆盖）----
    default_chunk_size: int = 500
    default_chunk_overlap: int = 80
    # 单文档字符上限：解析出来的正文超过它直接拒收。
    # 不设的话，一个 500MB 的 pdf 能把进程撑爆，而"拒收"至少能回一条明确的原因。
    max_document_chars: int = 5_000_000

    # ---- BM25 ----
    # 只开放 k1 / b 两个打分参数（BM25 的经典旋钮，默认值 1.5 / 0.75 是原论文口径）。
    #
    # 【这里刻意没有 cache_size / min_token_len 之类的字段（原先有，已删）】
    # 它们曾经存在但**没有任何代码读**：分词缓存的条数上限写在 app/store/bm25.py
    # （`_TOKEN_CACHE_MAX`，那是内存安全边界而不是调参项），词项过滤规则也写在那里
    # （丢空白、丢纯标点）。留着它们的害处很具体 —— 配置项是一句承诺，
    # 写在这儿就代表"改它能改变行为"；而没人读的字段会让排查变成这样：
    # 设了 `KB_AI_BM25_CACHE_SIZE=64` 什么也没发生，回头翻代码才发现它从没被读出来过。
    bm25_k1: float = 1.5
    bm25_b: float = 0.75

    trace_id_header: str = TRACE_ID_HEADER
    internal_token_header: str = INTERNAL_TOKEN_HEADER
    ingest_lease_seconds: float = 60.0

    @property
    def db_path(self) -> Path:
        return self.data_dir / "kb.sqlite3"

    def validate(self) -> None:
        """启动前自检。宁可起不来，也不要带着一个错配置跑到用户点问答才炸。"""
        if not math.isfinite(self.ingest_lease_seconds) or self.ingest_lease_seconds < 1:
            raise RuntimeError("KB_AI_INGEST_LEASE_SECONDS 必须是至少 1 秒的有限数值")
        if not self.internal_token:
            raise RuntimeError(
                "缺少配置 KB_AI_INTERNAL_TOKEN —— kb-ai 回调 Java 的 /internal/** 必须带"
                " X-Internal-Token，且要与 Java 侧 kb.internal.token 完全一致。\n"
                "本机联调可直接用 dev 默认值：\n"
                "    export KB_AI_INTERNAL_TOKEN=kb-platform-dev-only-internal-token-please-replace-0123456789"
            )
        if len(self.internal_token) < 16:
            raise RuntimeError(
                f"KB_AI_INTERNAL_TOKEN 至少 16 字节（与 Java 侧 InternalTokenFilter 同口径），"
                f"当前长度 = {len(self.internal_token)}"
            )
        if not self.java_base_url.startswith(("http://", "https://")):
            raise RuntimeError(
                f"KB_AI_JAVA_BASE_URL 必须以 http:// 或 https:// 开头，当前 = {self.java_base_url!r}"
            )
        if self.default_chunk_size <= 0:
            raise RuntimeError(f"切片长度必须为正，当前 = {self.default_chunk_size}")
        if self.default_chunk_overlap < 0:
            raise RuntimeError(f"切片重叠不能为负，当前 = {self.default_chunk_overlap}")
        if self.default_chunk_overlap >= self.default_chunk_size:
            # 重叠 ≥ 长度会让切片永远推进不了（每片都从头开始），是个死循环式的配置错误
            raise RuntimeError(
                f"切片重叠（{self.default_chunk_overlap}）必须小于切片长度（{self.default_chunk_size}），"
                "否则切片推进不了"
            )
        if self.embedding_provider not in KNOWN_EMBEDDING_PROVIDERS:
            raise RuntimeError(
                f"未知的 KB_AI_EMBEDDING_PROVIDER = {self.embedding_provider!r}，"
                f"可选：{', '.join(sorted(KNOWN_EMBEDDING_PROVIDERS))}"
            )
        if self.embedding_provider != "none":
            # 与 LLM 侧同一口径：base_url + model 必填，api_key 可空 ——
            # 本地推理服务（Ollama / vLLM 的 OpenAI 兼容口）通常不要 Key。
            missing = [
                name
                for name, value in (
                    ("KB_AI_EMBEDDING_MODEL", self.embedding_model),
                    ("KB_AI_EMBEDDING_BASE_URL", self.embedding_base_url),
                )
                if not value
            ]
            if missing:
                raise RuntimeError(
                    f"KB_AI_EMBEDDING_PROVIDER={self.embedding_provider} 时，"
                    f"以下配置不能为空：{', '.join(missing)}"
                    "（KB_AI_EMBEDDING_API_KEY 可空 —— 本地推理服务通常不要 Key）"
                )
            if not self.embedding_base_url.startswith(("http://", "https://")):
                raise RuntimeError(
                    f"KB_AI_EMBEDDING_BASE_URL 必须以 http:// 或 https:// 开头，当前 = {self.embedding_base_url!r}"
                )
        if self.llm_provider not in KNOWN_LLM_PROVIDERS:
            raise RuntimeError(
                f"未知的 KB_AI_LLM_PROVIDER = {self.llm_provider!r}，"
                f"可选：{', '.join(sorted(KNOWN_LLM_PROVIDERS))}"
            )
        if self.llm_provider != "none":
            # 【这里**不**要求 api_key 必填 —— 与 `LlmCredential.configured` 对齐】
            # 原先三个都必填，但本地推理服务（vLLM / Ollama 的 OpenAI 兼容口）通常不要 Key，
            # 那会把一条完全合法的部署判成"配置不全"，而症状是"配了还是起不来"。
            # 真正该在启动时就拦住的是"地址和模型名没给" —— 那两样缺了必然调不通。
            missing_llm = [
                name
                for name, value in (
                    ("KB_AI_LLM_MODEL", self.llm_model),
                    ("KB_AI_LLM_BASE_URL", self.llm_base_url),
                )
                if not value
            ]
            if missing_llm:
                raise RuntimeError(
                    f"KB_AI_LLM_PROVIDER={self.llm_provider} 时，"
                    f"以下配置不能为空：{', '.join(missing_llm)}"
                    "（KB_AI_LLM_API_KEY 可空 —— 本地推理服务通常不要 Key）"
                )
            if not self.llm_base_url.startswith(("http://", "https://")):
                raise RuntimeError(
                    f"KB_AI_LLM_BASE_URL 必须以 http:// 或 https:// 开头，当前 = {self.llm_base_url!r}"
                )
            if self.llm_reasoning_effort not in KNOWN_REASONING_EFFORTS:
                raise RuntimeError(
                    f"未知的 KB_AI_LLM_REASONING_EFFORT = {self.llm_reasoning_effort!r}，"
                    f"可选：{', '.join(sorted(KNOWN_REASONING_EFFORTS - {''}))}"
                    "（留空 = 不发这个字段，保持上游默认）"
                )

    def callback_url(self, raw: str) -> str:
        """把 Java 传来的 `callbackUrl` 补成绝对地址。

        §4.1 的字段表里写的是相对路径（`/internal/ai/callback/ingest`），
        而 Java 侧现在压根还没有生成这个请求的调用方（上传接口未实现），
        所以两种形态都收下：
          - 已经是 `http(s)://…` → 原样用（生产上 Python 在容器里、Java 在另一个 host 时会这样用）；
          - 相对路径 → 用 `java_base_url` 拼。
        这条口径就是待定项 ⑩ 的答案，等 Java 侧的上传接口落地时以那边实际传的为准。
        """
        if raw.startswith(("http://", "https://")):
            return raw
        return self.java_base_url.rstrip("/") + "/" + raw.lstrip("/")


# 已知的 embedding provider 取值。`none` = 明确报错的插槽；`openai` = OpenAI 兼容实现
# （见 app/embedding/openai_compat.py，一处覆盖 OpenAI / 通义 / vLLM / Ollama 等）。
KNOWN_EMBEDDING_PROVIDERS: frozenset[str] = frozenset({"none", "openai"})

# 已知的 LLM provider 取值。`none` = 明确报错的插槽；`openai` = OpenAI 兼容的流式实现
# （一处实现覆盖 OpenAI / DeepSeek / 通义 / vLLM / Ollama 等，见 app/llm/openai_compat.py）。
KNOWN_LLM_PROVIDERS: frozenset[str] = frozenset({"none", "openai"})

#: `KB_AI_LLM_REASONING_EFFORT` 允许的取值。空串 = 不发这个字段。
#: 集合来自 OpenAI 的文档 + Ollama 的 OpenAI 兼容层。
#: **注意 `none` 在 Ollama + qwen3 上不是"关思考"**（见 `Settings.llm_reasoning_effort` 的实测表）。
#: 只做白名单校验而不是自由透传：写错一个值（比如 "off"）在上游会被 400 拒掉，
#: 而那个报错要到第一次问答才出现，症状是"配了参数反而答不了"。
KNOWN_REASONING_EFFORTS: frozenset[str] = frozenset(
    {"", "none", "minimal", "low", "medium", "high"}
)

_settings: Settings | None = None


def _build_from_env() -> Settings:
    return Settings(
        host=_env_str("KB_AI_HOST", "127.0.0.1"),
        port=_env_int("KB_AI_PORT", 8000),
        data_dir=Path(_env_str("KB_AI_DATA_DIR") or _DEFAULT_DATA_DIR),
        java_base_url=_env_str("KB_AI_JAVA_BASE_URL", "http://127.0.0.1:8081"),
        internal_token=_env_str("KB_AI_INTERNAL_TOKEN"),
        callback_timeout_seconds=_env_float("KB_AI_CALLBACK_TIMEOUT", 10.0),
        ingest_lease_seconds=_env_float("KB_AI_INGEST_LEASE_SECONDS", 60.0),
        embedding_provider=_env_str("KB_AI_EMBEDDING_PROVIDER", "none").lower(),
        embedding_model=_env_str("KB_AI_EMBEDDING_MODEL"),
        embedding_base_url=_env_str("KB_AI_EMBEDDING_BASE_URL"),
        embedding_api_key=_env_str("KB_AI_EMBEDDING_API_KEY"),
        llm_provider=_env_str("KB_AI_LLM_PROVIDER", "none").lower(),
        llm_model=_env_str("KB_AI_LLM_MODEL"),
        llm_base_url=_env_str("KB_AI_LLM_BASE_URL"),
        llm_api_key=_env_str("KB_AI_LLM_API_KEY"),
        llm_timeout_seconds=_env_float("KB_AI_LLM_TIMEOUT", 60.0),
        llm_reasoning_effort=_env_str("KB_AI_LLM_REASONING_EFFORT").strip().lower(),
        default_chunk_size=_env_int("KB_AI_CHUNK_SIZE", 500),
        default_chunk_overlap=_env_int("KB_AI_CHUNK_OVERLAP", 80),
        max_document_chars=_env_int("KB_AI_MAX_DOCUMENT_CHARS", 5_000_000),
        bm25_k1=_env_float("KB_AI_BM25_K1", 1.5),
        bm25_b=_env_float("KB_AI_BM25_B", 0.75),
    )


def get_settings() -> Settings:
    """进程级单例。第一次调用时读环境变量并校验（缺失即抛，让进程起不来）。"""
    global _settings
    if _settings is None:
        settings = _build_from_env()
        settings.validate()
        _settings = settings
    return _settings


def reset_settings_cache() -> None:
    """只给测试用：改了环境变量之后重新读一次。"""
    global _settings
    _settings = None
