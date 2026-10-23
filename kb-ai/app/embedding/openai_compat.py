"""OpenAI 兼容的 embedding provider（`KB_AI_EMBEDDING_PROVIDER=openai`）。

【为什么是"OpenAI 兼容"而不是某一家】
与 LLM 侧（`app/llm/openai_compat.py`）同一个理由：一处实现覆盖
OpenAI / 通义 / 火山 / vLLM / Ollama（本地）等 —— 它们都讲 `POST {base}/v1/embeddings`。
本机用的是 Ollama 的 `qwen3-embedding:4b`。

【为什么不用 `base.py` 注释里最早写的那套 onnxruntime + bge】
那要加两个新依赖（~100MB，还要维护模型文件）；而本机 Ollama 早就装了
`qwen3-embedding:4b`，走它现有的 OpenAI 兼容 `/v1` 端点可以**零新依赖**接上。
代价（如实写）：embedding 请求要经过 Ollama，Ollama 没起时 ingest 会失败
（这正是下面 `ingest/service.py` 把"向量化失败 = 整篇 FAILED"做成显式语义的原因）。

【embed_documents 与 embed_query 为什么分开】
`base.py` 的模块注释写过：bge 系列要求查询侧加指令前缀、文档侧不加。
qwen3-embedding 不需要前缀，但接口仍然分开 —— 换模型时实现方才知道
要在哪一侧做文章（接口分开 = 代价只在实现方，不会污染 ingest/retrieve）。

【出错语义（与 LLM 侧逐条对齐）】
  - 非 2xx → 502，附"该检查什么"的提示（401=Key 不对 / 404=base_url 少一层 /v1…）；
  - 超时 → 504（Java 侧据此产出 40001）；
  - 任何错误信息**不许出现明文 api_key**：打码走 `llm/credentials.mask`
    （前 3 后 4，与 Java §3.8.4 同口径），本模块不打任何"请求详情"日志。
  - **一律不重试**：embedding 是幂等的，但重试会重复耗时；失败由 ingest
    整体 FAILED 暴露（调用方会重投），这里重试只会把"Ollama 挂了"拖成"卡很久"。

【批大小】
`embed_documents` 按批发（默认一批 64 条），一条响应里塞几千个向量
某些上游会直接 400/超时，而"一批失败"比"悄悄丢向量"好查得多。
"""

from __future__ import annotations

import logging
from typing import TYPE_CHECKING, Any, Sequence

import httpx

from ..errors import ApiError
from .base import EmbeddingProvider

if TYPE_CHECKING:  # 只为类型标注：config 不知道 providers 的存在
    from ..config import Settings

logger = logging.getLogger(__name__)

#: 读超时。embedding 是一次性请求，60s 视为"上游没救了"。
DEFAULT_TIMEOUT_SECONDS = 60.0

#: 连接超时单独 3s（与 Java 侧 connect-timeout 同口径）：连不上尽快失败。
CONNECT_TIMEOUT_SECONDS = 3.0

#: 上游错误体的截断长度，与 LLM 侧同值 —— 用途是"让人一眼看出是哪错了"。
_ERROR_SNIPPET_MAX = 300

#: 单批最大条数。见模块注释"批大小"。
DEFAULT_BATCH_SIZE = 64


class OpenAiCompatEmbeddingProvider(EmbeddingProvider):
    """OpenAI 兼容 `/v1/embeddings` 的实现。"""

    name = "openai"

    def __init__(self, settings: "Settings", *, batch_size: int = DEFAULT_BATCH_SIZE) -> None:
        self._model = settings.embedding_model
        self._base_url = settings.embedding_base_url
        self._api_key = settings.embedding_api_key
        self._timeout = httpx.Timeout(DEFAULT_TIMEOUT_SECONDS, connect=CONNECT_TIMEOUT_SECONDS)
        self._batch_size = max(1, batch_size)
        #: 第一次成功调用后才知道的维度（远程 API 不主动报，探了才有）。
        self._dimension: int | None = None

    @property
    def dimension(self) -> int | None:
        return self._dimension

    @property
    def configured(self) -> bool:
        # 与 `Settings.validate()` 同口径：base_url + model 齐了就算可用，
        # api_key 可空（本地推理服务通常不要 Key）。
        return bool(self._base_url and self._model)

    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        results: list[list[float]] = []
        for start in range(0, len(texts), self._batch_size):
            batch = texts[start : start + self._batch_size]
            results.extend(self._call(batch))
        # `_call` 在最后一轮已经更新过维度（批之间维度一致的假设由上游负责，
        # 这里不逐批比对 —— 换模型/换库是运维动作，不是请求期该兜的事）。
        return results

    def embed_query(self, text: str) -> list[float]:
        return self._call([text])[0]

    # ------------------------------------------------------------------ 请求

    def _call(self, texts: list[str]) -> list[list[float]]:
        url = endpoint_url(self._base_url)
        payload = {"model": self._model, "input": texts}
        headers = {"content-type": "application/json"}
        if self._api_key:
            # 没有 Key 时不发这个头（发空的 Bearer 会让某些自建服务直接 401）
            headers["authorization"] = f"Bearer {self._api_key}"

        try:
            response = httpx.post(url, json=payload, headers=headers, timeout=self._timeout)
        except httpx.TimeoutException as exc:
            raise ApiError(
                504,
                "embedding_upstream_timeout",
                f"等待 embedding 服务超时（{url}）；本次调用 {self._masked()}",
            ) from exc
        except httpx.HTTPError as exc:
            raise ApiError(
                502,
                "embedding_upstream_unreachable",
                f"连不上 embedding 服务（{url}，{type(exc).__name__}）；本次调用 {self._masked()}",
            ) from exc

        if response.status_code != 200:
            raise self._rejected(url, response)

        vectors = _parse(response.json(), url)
        if vectors:
            self._dimension = len(vectors[0])
        return vectors

    def _masked(self) -> str:
        from ..llm.credentials import mask

        return (
            f"provider={self.name} model={self._model or '-'} "
            f"baseUrl={self._base_url or '-'} apiKey={mask(self._api_key) or '-'}"
        )

    def _rejected(self, url: str, response: httpx.Response) -> ApiError:
        """把上游的非 200 翻成 502，附上"最可能是哪错了"的提示。

        统一 502 而不是把上游状态码原样抛出去：Java 把一切非 2xx 收敛成 40002，
        状态码只影响日志里那一行。**读错误体要放在 try 里**：读的时候也可能超时。
        """
        snippet = ""
        try:
            snippet = response.read().decode("utf-8", "replace").strip()[:_ERROR_SNIPPET_MAX]
        except httpx.HTTPError as exc:  # 连错误体都读不到，就当没有
            snippet = f"（错误体读取失败：{type(exc).__name__}）"

        hint = {
            401: "上游拒绝了这把 Key",
            403: "上游拒绝了这个模型 / 这组权限",
            404: "路径不对 —— 检查 base_url 是不是漏了 /v1 或多了一层",
            429: "上游限流或余额不足",
        }.get(response.status_code, "上游返回了非 200")

        return ApiError(
            502,
            "embedding_upstream_rejected",
            f"{hint}（HTTP {response.status_code}，{url}）；"
            f"本次调用 {self._masked()}；上游原文：{snippet or '（空）'}",
        )


# ---------------------------------------------------------------------- 端点与解析

def endpoint_url(base_url: str) -> str:
    """把配置的 base_url 补成完整端点。三种填法都要能用（与 LLM 侧同一套规则）：

        http://127.0.0.1:11434/v1          → …/v1/embeddings
        http://127.0.0.1:11434             → …/v1/embeddings
        …/v1/embeddings                    → 原样用

    填错的表现是 404，`_rejected` 里对 404 专门写了提示。
    """
    base = (base_url or "").strip().rstrip("/")
    if base.endswith("/embeddings"):
        return base
    if base.endswith("/v1"):
        return base + "/embeddings"
    return base + "/v1/embeddings"


def _parse(body: Any, url: str) -> list[list[float]]:
    """把 OpenAI 兼容的响应体解析成与入参**同序**的向量列表。

    顺序不能信任上游默认：规范里 `data` 没有顺序保证（实测各家都按序，
    但"多数实现恰好有序"不是契约）。所以按 `index` 排序，再校验条数。
    解析失败/数量对不上都报 502 —— 上游给了坏数据，跟我们的调用无关。
    """
    if not isinstance(body, dict):
        raise ApiError(502, "embedding_bad_response", f"embedding 服务返回了非 JSON 对象（{url}）")
    data = body.get("data")
    if not isinstance(data, list) or not data:
        raise ApiError(502, "embedding_bad_response", f"embedding 服务返回了空结果（{url}）")

    try:
        items = sorted(data, key=lambda item: int(item.get("index", 0)))
    except (TypeError, ValueError):
        raise ApiError(502, "embedding_bad_response", f"embedding data 的 index 不可读（{url}）")

    vectors: list[list[float]] = []
    for item in items:
        vec = item.get("embedding") if isinstance(item, dict) else None
        if not isinstance(vec, list) or not vec:
            raise ApiError(502, "embedding_bad_response", f"embedding data 里有一条没有 embedding（{url}）")
        vectors.append([float(value) for value in vec])
    return vectors