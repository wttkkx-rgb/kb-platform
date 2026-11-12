"""pytest 公共夹具。

【为什么环境变量要在**模块导入时**设，而不是放进 fixture】
`app.main` 在被 import 的那一刻就执行 `create_app()`（uvicorn 需要 `app.main:app`
这个现成对象），而 `create_app` 会读环境变量并校验。所以必须在 `import app.main`
之前把环境准备好 —— conftest.py 的模块级代码正好在所有测试收集之前运行。

【数据目录用临时目录】
绝不能让它落到工程里的 `kb-ai/data/kb.sqlite3` —— 那是真机联调用的库，
测试往里写数据会把手工验到的那份状态搅掉（而且下次真机跑脚本时会看到莫名的切片）。
"""

from __future__ import annotations

import os
import tempfile

_TEMP_DATA_DIR = tempfile.mkdtemp(prefix="kbai-tests-")

# 【必须去掉代理】本机（WorkBuddy 会话）注入了 HTTP_PROXY=http://127.0.0.1:10774，
# 而 httpx 默认 `trust_env=True`：不关掉的话，测试里打给本地桩服务的 127.0.0.1 请求
# 会先被送去那个代理 —— 表现是 502 或"连不上"，而失败原因和被测代码毫无关系。
# 清掉而不是设 NO_PROXY，是因为不同库对 NO_PROXY 通配符的支持不一致。
for _proxy_var in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
    os.environ.pop(_proxy_var, None)

os.environ["KB_AI_INTERNAL_TOKEN"] = "test-internal-token-0123456789"  # ≥16 字节
os.environ["KB_AI_DATA_DIR"] = _TEMP_DATA_DIR
os.environ["KB_AI_JAVA_BASE_URL"] = "http://127.0.0.1:8081"
os.environ["KB_AI_EMBEDDING_PROVIDER"] = "none"

import pytest  # noqa: E402  （必须在上面那几行之后，见模块注释）


@pytest.fixture(scope="session")
def client():
    from fastapi.testclient import TestClient

    from app.main import app
    from app.config import INTERNAL_TOKEN_HEADER, get_settings

    with TestClient(app, headers={INTERNAL_TOKEN_HEADER: get_settings().internal_token}) as test_client:
        yield test_client


@pytest.fixture(autouse=True)
def clean_store():
    """每个用例都从"空切片库"开始。

    共享一个测试库时，"我以为现在是空的"这种假设必须自己保证 ——
    否则会出现"全量跑红、单跑绿"那种最难查的一类失败。
    """
    from app.config import get_settings
    from app.store import bm25, db
    from app.ingest import jobs

    settings = get_settings()
    db.init_schema(settings.db_path)
    jobs.init_schema(settings.db_path)
    with db.connect(settings.db_path) as conn:
        conn.execute("DELETE FROM chunk")
        conn.execute("DELETE FROM document_index")
        conn.execute("DELETE FROM ingest_job")
    bm25.clear()
    yield
    with db.connect(settings.db_path) as conn:
        conn.execute("DELETE FROM ingest_job")


@pytest.fixture
def db_path():
    from app.config import get_settings

    return get_settings().db_path


def insert_chunk(
    db_path,
    segment_id: str,
    *,
    doc_id: str | None = None,
    kb_id: str = "5001",
    dept_id: str = "1001",
    content: str = "年假相关的内容",
    index_version: int = 1,
    chunk_index: int = 0,
    heading_path: str | None = None,
    page_no: int | None = None,
    vector: list[float] | None = None,
) -> None:
    """直接落一条切片。测试里构造前置状态用（不走 ingest 全流程，省时间且更可控）。

    `doc_id` 默认由 `segment_id` 派生，**刻意不默认成固定值**：
    `replace_document` 会清掉同一个 doc 的其它切片，若默认固定，
    同一用例里插两条就会互相覆盖 —— 那种失败看起来像"过滤多删了一条"，
    实际是夹具自己把数据删了，查起来非常绕。

    `vector` 给的是**向量**（list[float]），内部打包成 BLOB 再落库；
    不传则 `vector` 列为 NULL（模拟 embedding 未配置时期建的切片）。
    """
    from app.store import db, vector as vector_store

    doc_id = doc_id or f"doc-{segment_id}"
    row = {
        "segment_id": segment_id,
        "kb_id": kb_id,
        "doc_title": f"文档 {doc_id}",
        "heading_path": heading_path,
        "page_no": page_no,
        "dept_id": dept_id,
        "acl_dept_ids": [],
        "ocr": 0,
        "chunk_index": chunk_index,
        "content": content,
    }
    if vector is not None:
        row["vector"] = vector_store.pack(vector)
    db.replace_document(
        db_path,
        doc_id,
        index_version,
        [row],
    )


@pytest.fixture
def llm_stub():
    """一个**真 HTTP** 的 OpenAI 兼容流式桩（见 `tests/llm_stub.py`）。

    每个用例一个新桩（端口随机、状态干净）：它的行为是可变状态（状态码 / 字节流 / 延迟），
    共享一个实例就会出现"上一个用例留下的 401"这种跨用例污染 —— 本项目在静态计数器上踩过。
    """
    from tests.llm_stub import OpenAiStub

    stub = OpenAiStub().start()
    try:
        yield stub
    finally:
        stub.stop()
