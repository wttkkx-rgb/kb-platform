"""kb-ai 的错误契约。

【为什么这里不是 Java 那种 `{code,message,data,traceId}` 统一返回体】
那个结构是 **Java 对自己前端**的约定（文档 §1.3）。kb-ai 的调用方是 Java 的 `AiClient`，
它只看两件事：

  1. HTTP 状态码 —— 非 2xx 就抛 `RestClientResponseException`，由 `AiFallbackHandler`
     统一收敛成 `40002`；
  2. 响应体能不能反序列化成契约 DTO（§4.1 / §4.2）。

所以：**成功响应是裸 JSON**（`{segments, costMs}` / `{accepted, taskId}`，只放契约字段），
**错误响应是非 2xx + 一个人能读懂的体**：

    {"error": "embedding_not_configured", "message": "…", "traceId": "…"}

Java 不解析这个体（它会把前 512 字符截进日志，见 `AiFallbackHandler.snippet`），
所以它的真正读者是**排查问题的人**：看到 503 就知道不是 Java 的锅，看到 message
就知道该去配哪一项。

【状态码怎么选 —— 它不改变用户看到什么，只改变日志里那一行】
Java 把所有非 2xx 一律收敛成 `40002`「知识库服务暂不可用」，所以状态码**不影响**
前端文案。既然这样就把语义写准，不要全都用 400：

  - 400 契约层面的参数错（缺 question、deptIds 为空、retrievalMode 认不出）
  - 401 缺少或错误的 `X-Internal-Token`（只有 `/ai/purge` 这类**改动数据**的接口要求它，
        见 app/api/purge.py 的「鉴权」一节）
  - 404 ingest 指定的文件地址取不到
  - 409 同一 docId + indexVersion 正在处理（幂等冲突）
  - 422 文件内容处理不了（格式不支持、解出的正文为空）
  - 502 上游（embedding 服务）出错
  - 503 本服务当前没能力做这件事（**向量检索未配置**，见 app/embedding/）
  - 500 兜底：未预期的异常，带堆栈进日志，响应体里只给一句人话
"""

from __future__ import annotations

from typing import Any

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BaseModel

from . import tracing


class ApiError(Exception):
    """带语义的失败。**抛它，别抛 HTTPException** —— 后者不带 error 码，日志里只能看到状态码。"""

    def __init__(self, status_code: int, error: str, message: str) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.error = error
        self.message = message


# ---- 具体的失败构造器（调用方读起来比 ApiError(400, ...) 清楚）----

def bad_request(message: str, error: str = "bad_request") -> ApiError:
    return ApiError(400, error, message)


def unauthorized(message: str, error: str = "unauthorized") -> ApiError:
    """401。目前只有 `/ai/purge` 用得上 —— 它是**唯一会改数据**的内部接口。

    为什么其余接口（ingest / retrieve / chat）不要求这个头：它们要么是 Java 主动
    发起的计算请求、要么本来就是"Java 把可见范围传下来"的调用，加一个共享密钥
    只是多一处能配错的地方。而 purge 的作用是**删数据**，删错没有撤销手段，
    所以它单独加闸门 —— 这也与 Java 侧 `InternalTokenFilter` 只罩 `/internal/**` 同一思路：
    闸门罩在"能造成后果"的入口上。
    """
    return ApiError(401, error, message)


def not_found(message: str, error: str = "file_not_found") -> ApiError:
    return ApiError(404, error, message)


def conflict(message: str, error: str = "duplicate_task") -> ApiError:
    return ApiError(409, error, message)


def unprocessable(message: str, error: str = "document_unreadable") -> ApiError:
    return ApiError(422, error, message)


def upstream_failed(message: str, error: str = "upstream_failed") -> ApiError:
    return ApiError(502, error, message)


def not_configured(message: str, error: str = "not_configured") -> ApiError:
    return ApiError(503, error, message)


class ErrorBody(BaseModel):
    """错误响应体。字段少是故意的：多一个字段就多一处两边理解不一致的机会。"""

    error: str
    message: str
    traceId: str | None = None


def _render(exc: ApiError, trace_id: str | None) -> JSONResponse:
    body: dict[str, Any] = {"error": exc.error, "message": exc.message, "traceId": trace_id}
    return JSONResponse(status_code=exc.status_code, content=body)


def install(app: FastAPI) -> None:
    """把三个异常处理器挂到应用上。"""

    @app.exception_handler(ApiError)
    async def _api_error(request: Request, exc: ApiError) -> JSONResponse:
        return _render(exc, tracing.current())

    @app.exception_handler(RequestValidationError)
    async def _validation_error(request: Request, exc: RequestValidationError) -> JSONResponse:
        # FastAPI 默认把校验错误渲染成一个很长的嵌套结构，那是给开发者调试用的。
        # 这里压缩成一句人话 —— 它的读者是"看 Java 日志的人"，不是调 API 的前端。
        # **同时保留 traceId**：排查时靠它在两侧日志里串起来。
        details = []
        for item in exc.errors():
            location = ".".join(str(part) for part in item.get("loc", ()) if part != "body")
            details.append(f"{location}: {item.get('msg', '')}")
        message = "请求体不符合契约：" + "；".join(details)
        return _render(ApiError(400, "invalid_request", message), tracing.current())

    @app.exception_handler(Exception)
    async def _unexpected(request: Request, exc: Exception) -> JSONResponse:
        # 未预期的异常：堆栈进日志（靠 traceId 找），响应体只给一句人话。
        # 不把异常类型/堆栈回给调用方 —— 那是给排查者看的，不是给调用方看的，
        # 而且 Java 侧会把响应体截进日志，堆栈会污染那边的日志。
        import logging

        logging.getLogger(__name__).exception("未预期的异常（traceId=%s）", tracing.current())
        return _render(ApiError(500, "internal_error", "服务内部错误，请稍后重试或联系管理员"), tracing.current())
