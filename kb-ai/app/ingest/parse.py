"""文档解析：把 pdf / docx / md / txt 变成一串「带定位信息的段落」。

【为什么解析结果不是"一整篇字符串"，而是 blocks】
因为切片之后要能回答两个问题：「这段原文在哪一页」和「它在哪个标题下面」。
后者就是 §4.1 要求写进元数据的 `heading_path`（形如 `第三章 考勤 > 3.2 年假`），
而这一节的内容在 §3.5 的引用溯源里要用（前端点引用要能跳到原文位置）。

如果解析时把整篇拍平成字符串，位置信息就丢了 —— 事后拿切片文本回原文里 `find`
是不可靠的（同一句话可能在文档里出现多次，切片的开头又可能被 overlap 截断）。
所以：**解析阶段保留结构，切片阶段只在这些边界之间切**。

【fileUrl 支持三种形态】
  - `http(s)://…`：§4.1 说的预签名地址（生产形态），用 httpx 下载到临时文件再解析；
  - `file://…`：本机绝对路径（联调/验收脚本用，绕开对象存储 —— 本机还没有 MinIO）；
  - 其它：当作本地相对/绝对路径。
三种都收下是有意的：本机没有对象存储（README 的已知环境限制），
而"解析能力"这件事必须能独立验证，不该卡在"先把 MinIO 装起来"上。
"""

from __future__ import annotations

import logging
import tempfile
from dataclasses import dataclass, field
from pathlib import Path
from urllib.parse import unquote, urlparse

import httpx

from ..errors import not_found, unprocessable

logger = logging.getLogger(__name__)

#: 下载时的上限（字节）。与 config.max_document_chars 是两个不同维度：
#: 那个管"解析出来的正文有多长"，这个管"文件本身有多大"。
MAX_DOWNLOAD_BYTES = 200 * 1024 * 1024


@dataclass
class Block:
    """一个带定位信息的段落。切片的最小单位。"""

    text: str
    page_no: int | None = None
    heading_path: str | None = None


@dataclass
class ParsedDocument:
    blocks: list[Block] = field(default_factory=list)
    #: 是否走了 OCR。本机没有 OCR 依赖（不装 tesseract），永远是 False ——
    #: 但要如实报告，别假装"扫描件也解析成功了"。
    ocr: bool = False

    @property
    def char_count(self) -> int:
        return sum(len(block.text) for block in self.blocks)

    @property
    def text(self) -> str:
        return "\n".join(block.text for block in self.blocks)

    @property
    def page_count(self) -> int:
        pages = {block.page_no for block in self.blocks if block.page_no is not None}
        return len(pages)


def parse(file_url: str, file_type: str, max_chars: int) -> ParsedDocument:
    """按类型分派。文件取不到 → 404；取到了但解析不出正文 → 422。"""
    file_type = (file_type or "").strip().lower()
    temp_path: Path | None = None
    try:
        path, temp_path = _materialize(file_url)
        if file_type == "pdf":
            document = _parse_pdf(path)
        elif file_type == "docx":
            document = _parse_docx(path)
        elif file_type in ("md", "markdown", "txt", "text"):
            document = _parse_text(path)
        else:
            raise unprocessable(f"不支持的文件类型：{file_type!r}，支持 pdf / docx / md / txt")

        if document.char_count == 0:
            # 空正文不是"解析成功但没内容"，它更可能是加密 PDF、纯图片扫描件、
            # 或者 fileType 写错了（把 docx 当 pdf 传，pymupdf 会"成功"打开却读不出字）。
            # 报 422 而不是硬着头皮回调 READY —— 后者会让文档在界面上"就绪"却永远搜不到，
            # 而那种状态没人会去查（看起来一切正常）。
            raise unprocessable(
                f"没有解析出任何正文（{file_type}）—— 可能是扫描件/加密文档，或 fileType 与实际格式不符"
            )
        if document.char_count > max_chars:
            raise unprocessable(
                f"解析出的正文过长（{document.char_count} 字符，上限 {max_chars}）—— 请拆分后再上传"
            )
        return document
    finally:
        if temp_path is not None:
            temp_path.unlink(missing_ok=True)


# ---------------------------------------------------------------- 取文件

def _materialize(file_url: str) -> tuple[Path, Path | None]:
    """把 fileUrl 变成磁盘上的一个路径。返回 (路径, 需要删除的临时文件或 None)。"""
    if file_url.startswith(("http://", "https://")):
        # §4.1 的预签名地址形态（生产）。下载到临时文件，由调用方负责删。
        return _download(file_url)
    if file_url.startswith("file://"):
        # 联调形态。Windows 上 `file:///F:/a/b.txt` 被 urlparse 解析成 `/F:/a/b.txt`，
        # 前导斜杠必须去掉 —— 否则 Path 会把它当成"当前盘根目录下名为 F: 的目录"，
        # 报"文件不存在"，而那个路径看着又很像对的。
        uri_path = unquote(urlparse(file_url).path)
        if uri_path[:1] == "/" and uri_path[2:3] == ":":
            uri_path = uri_path[1:]
        candidate = Path(uri_path)
        if not candidate.exists():
            raise not_found(f"文件不存在：{candidate}")
        return candidate, None
    path = Path(file_url)
    if not path.exists():
        raise not_found(f"文件不存在：{path}")
    return path, None


def _download(url: str) -> tuple[Path, Path]:
    suffix = Path(urlparse(url).path).suffix or ".bin"
    handle = tempfile.NamedTemporaryFile(delete=False, suffix=suffix)
    handle.close()
    temp_path = Path(handle.name)
    try:
        with httpx.Client(timeout=httpx.Timeout(60.0, connect=10.0), follow_redirects=True) as client:
            with client.stream("GET", url) as response:
                if response.status_code == 404:
                    raise not_found(f"文件地址返回 404：{url}")
                if response.status_code >= 400:
                    raise unprocessable(f"下载文件失败：HTTP {response.status_code}")
                written = 0
                with temp_path.open("wb") as sink:
                    for chunk in response.iter_bytes(65536):
                        written += len(chunk)
                        if written > MAX_DOWNLOAD_BYTES:
                            raise unprocessable(f"文件超过 {MAX_DOWNLOAD_BYTES // 1024 // 1024}MB 上限")
                        sink.write(chunk)
    except (not_found, unprocessable):
        temp_path.unlink(missing_ok=True)
        raise
    except httpx.HTTPError as exc:
        temp_path.unlink(missing_ok=True)
        raise not_found(f"取文件失败（{type(exc).__name__}）：{url}") from exc
    return temp_path, temp_path


# ---------------------------------------------------------------- 各格式

def _parse_pdf(path: Path) -> ParsedDocument:
    try:
        import pymupdf  # noqa: PLC0415  （延迟 import：不用 pdf 的场景没必要加载它）
    except ImportError:  # pragma: no cover - 兼容旧包名
        import fitz as pymupdf  # type: ignore

    document = ParsedDocument()
    try:
        with pymupdf.open(path) as pdf:
            for page_index, page in enumerate(pdf, start=1):
                text = page.get_text("text") or ""
                for paragraph in _split_paragraphs(text):
                    # 页码用 1 起（对齐 §4.2 响应里的 pageNo 与用户看到的页码）
                    document.blocks.append(Block(text=paragraph, page_no=page_index))
    except Exception as exc:  # 加密/损坏的 pdf 会在 open 或 get_text 时抛
        raise unprocessable(f"PDF 解析失败：{exc}") from exc
    return document


def _parse_docx(path: Path) -> ParsedDocument:
    try:
        import docx  # noqa: PLC0415
    except ImportError:  # pragma: no cover
        raise unprocessable("服务端未安装 python-docx，无法解析 docx")

    document = ParsedDocument()
    try:
        document_file = docx.Document(str(path))
    except Exception as exc:
        raise unprocessable(f"docx 解析失败：{exc}") from exc

    # 标题层级：docx 的段落自带 style.name（Heading 1 / Heading 2 …），
    # 用它拼 heading_path 比事后猜字号可靠。非标题段落沿用当前路径。
    stack: list[str] = []
    for paragraph in document_file.paragraphs:
        text = (paragraph.text or "").strip()
        if not text:
            continue
        level = _heading_level(paragraph.style.name if paragraph.style else "")
        if level is not None:
            # 新标题出现：砍掉比它深的层级，再压入（形如 第三章 > 3.2 xxx）
            del stack[level - 1 :]
            stack.append(text)
            continue
        heading_path = " > ".join(stack) if stack else None
        document.blocks.append(Block(text=text, page_no=None, heading_path=heading_path))

    # 表格里的文字 docx.paragraphs 拿不到，单独补一遍（它们往往是关键信息）
    for table in document_file.tables:
        for row in table.rows:
            cells = [cell.text.strip() for cell in row.cells if cell and cell.text and cell.text.strip()]
            if cells:
                document.blocks.append(
                    Block(text=" | ".join(cells), page_no=None, heading_path=" > ".join(stack) if stack else None)
                )
    return document


def _parse_text(path: Path) -> ParsedDocument:
    """md / txt。md 顺带解析 `#` 标题拼 heading_path（它是纯文本，没有内置样式）。"""
    document = ParsedDocument()
    try:
        raw = path.read_text(encoding="utf-8")
    except UnicodeDecodeError:
        # 中文 GBK 文本很常见（Windows 记事本另存）。静默替换成 utf-8 再读，
        # 宁可个别字变成 ?，也好过整篇解析失败。
        raw = path.read_text(encoding="utf-8", errors="replace")
    except OSError as exc:
        raise unprocessable(f"读取文本文件失败：{exc}") from exc

    stack: list[str] = []
    for line in raw.splitlines():
        stripped = line.strip()
        if not stripped:
            continue
        level = _markdown_heading_level(stripped)
        if level is not None:
            del stack[level - 1 :]
            stack.append(stripped.lstrip("#").strip())
            continue
        document.blocks.append(Block(text=stripped, heading_path=" > ".join(stack) if stack else None))
    return document


# ---------------------------------------------------------------- 小工具

def _heading_level(style_name: str) -> int | None:
    """`Heading 1` / `标题 1` → 1。认不出返回 None（当正文处理）。"""
    name = (style_name or "").strip().lower()
    for prefix in ("heading ", "标题 ", "heading"):
        if name.startswith(prefix):
            tail = name[len(prefix) :].strip()
            if tail.isdigit():
                return max(1, min(int(tail), 6))
    return None


def _markdown_heading_level(line: str) -> int | None:
    if not line.startswith("#"):
        return None
    hashes = len(line) - len(line.lstrip("#"))
    if hashes == 0 or hashes > 6 or not line[hashes:].startswith((" ", "\t")):
        return None
    return hashes


def _split_paragraphs(text: str) -> list[str]:
    """把一页的文本按空行/换行切成段落，去掉纯空白行。

    pdf 取出来的文本里，同一段常被硬换行切成多行；这里只在空行处切，
    并保留单换行为分词友好的空格 —— 切得太碎会让 BM25 的"邻近"信息丢失。
    """
    paragraphs: list[str] = []
    buffer: list[str] = []
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped:
            if buffer:
                paragraphs.append(" ".join(buffer))
                buffer = []
            continue
        buffer.append(stripped)
    if buffer:
        paragraphs.append(" ".join(buffer))
    return paragraphs
