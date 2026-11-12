# -*- coding: utf-8 -*-
"""在线预览（§3.5.12）接口级验收：真实上传 docx / txt / 超大 txt / pdf，再逐个预览。

★ 这不是"另一个下载测试"：预览的四种形态（text / pdf / unsupported / 截断）
  只有真的传一份对应格式的文件才验得出来。docx 与 pdf 用标准库现场生成，
  不依赖 python-docx；超大 txt 专门验 20 万字符上限与 truncated 标记。

跑法（要后端 8081 在跑）：
    F:\\python\\python.exe tools/verify/preview_probe.py
    KB_API=http://127.0.0.1:8081 KB_ADMIN_USER=admin KB_ADMIN_PASS=... python preview_probe.py

输出写到 tools/verify/.out/preview_probe.out.txt（UTF-8）——
Windows 控制台默认 GBK，直接 print 中文会变成乱码。
"""
import io
import json
import os
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile

BASE = os.environ.get("KB_API", "http://127.0.0.1:8081").rstrip("/")
ADMIN_USER = os.environ.get("KB_ADMIN_USER", "admin")
ADMIN_PASS = os.environ.get("KB_ADMIN_PASS", "admin123456")
OUT_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".out", "preview_probe.out.txt")
OUT = []


def say(line=""):
    OUT.append(str(line))


def call(method, path, token=None, **kwargs):
    """跑一次 HTTP，返回 (状态码, 解析后的 JSON 或 None, urllib 响应对象)。

    不依赖第三方 `requests`：`json=` → JSON 体，`data=` → 表单编码，
    `data=` + `files=` 同给 → multipart。二进制响应解析不出 JSON 时 body 为 None。
    """
    headers = dict(kwargs.pop("headers", {}))
    timeout = kwargs.pop("timeout", 60)
    if token:
        headers["Authorization"] = "Bearer " + token

    data = kwargs.pop("data", None)
    json_obj = kwargs.pop("json", None)
    files = kwargs.pop("files", None)
    if kwargs:
        raise TypeError("call 收到不认识的关键字：%r" % set(kwargs))

    body = None
    if json_obj is not None:
        body = json.dumps(json_obj).encode("utf-8")
        headers["Content-Type"] = "application/json"
    elif files is not None:
        boundary = "----kbpreview" + uuid.uuid4().hex
        parts = []
        for field, value in (data or {}).items():
            parts.append(
                ('--%s\r\nContent-Disposition: form-data; name="%s"\r\n\r\n%s\r\n'
                 % (boundary, field, value)).encode("utf-8")
            )
        for field, (filename, fdata, ctype) in files.items():
            parts.append(
                ('--%s\r\nContent-Disposition: form-data; name="%s"; filename="%s"\r\n'
                 'Content-Type: %s\r\n\r\n' % (boundary, field, filename, ctype)).encode("utf-8")
            )
            parts.append(fdata if isinstance(fdata, bytes) else str(fdata).encode("utf-8"))
            parts.append(b"\r\n")
        parts.append(("--%s--\r\n" % boundary).encode("utf-8"))
        body = b"".join(parts)
        headers["Content-Type"] = "multipart/form-data; boundary=" + boundary
    elif data is not None:
        body = urllib.parse.urlencode(data).encode("utf-8")
        headers["Content-Type"] = "application/x-www-form-urlencoded"

    req = urllib.request.Request(BASE + path, data=body, headers=headers, method=method)
    try:
        resp = urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=timeout)
    except urllib.error.HTTPError as exc:
        resp = exc
    raw = resp.read()
    try:
        parsed = json.loads(raw.decode("utf-8")) if raw else None
    except (ValueError, UnicodeDecodeError):
        parsed = None
    return resp.status, parsed, resp


def login(user, password):
    status, body, _ = call("POST", "/api/auth/login", json={"username": user, "password": password})
    assert status == 200 and body["code"] == 0, (status, body)
    return body["data"]["token"]


def make_docx():
    """不依赖 python-docx：docx 就是 zip + word/document.xml。"""
    doc_xml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:body>
    <w:p><w:r><w:t>第一段：在线预览测试</w:t></w:r></w:p>
    <w:p><w:r><w:t>第二段：特殊字符 &amp; &lt; &gt; 与数字实体</w:t></w:r></w:p>
    <w:p><w:r><w:t>第三段：结尾</w:t></w:r></w:p>
  </w:body>
</w:document>
"""
    content_types = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>
"""
    rels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>
"""
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("[Content_Types].xml", content_types)
        z.writestr("_rels/.rels", rels)
        z.writestr("word/document.xml", doc_xml)
    return buf.getvalue()


def make_pdf():
    """最小可打开的 PDF：一页，Helvetica 打一行字。"""
    objects = []
    objects.append(b"<< /Type /Catalog /Pages 2 0 R >>")
    objects.append(b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>")
    objects.append(
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] "
        b"/Resources << /Font << /F1 5 0 R >> >> /Contents 4 0 R >>"
    )
    stream = b"BT /F1 18 Tf 60 760 Td (Preview test page) Tj ET"
    objects.append(b"<< /Length %d >>\nstream\n" % len(stream) + stream + b"\nendstream")
    objects.append(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")

    out = io.BytesIO()
    out.write(b"%PDF-1.4\n")
    offsets = [0]
    for i, obj in enumerate(objects, start=1):
        offsets.append(out.tell())
        out.write(b"%d 0 obj\n" % i + obj + b"\nendobj\n")
    xref = out.tell()
    out.write(b"xref\n0 %d\n" % (len(objects) + 1))
    out.write(b"0000000000 65535 f \n")
    for off in offsets[1:]:
        out.write(b"%010d 00000 n \n" % off)
    out.write(
        b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n"
        % (len(objects) + 1, xref)
    )
    return out.getvalue()


def upload(token, kb_id, name, data):
    status, body, _ = call(
        "POST",
        "/api/doc/upload",
        token,
        data={"kbId": str(kb_id)},
        files={"file": (name, data, "application/octet-stream")},
    )
    assert status == 200 and body and body["code"] == 0, (status, body)
    return body["data"]["docId"]


def wait_finished(token, doc_id, seconds=60):
    deadline = time.time() + seconds
    status = None
    while time.time() < deadline:
        code, body, _ = call("GET", "/api/doc/%s/status" % doc_id, token)
        if code == 200 and body and body["code"] == 0:
            status = body["data"]["status"]
            if body["data"].get("finished"):
                return status
        time.sleep(1)
    return status


def remove(token, doc_id):
    code, body, _ = call("DELETE", "/api/doc/%s" % doc_id, token)
    return code == 200 and body and body["code"] == 0


def main():
    admin = login(ADMIN_USER, ADMIN_PASS)

    # 1) 现有文档全部预览一遍（真实数据，多为 md）
    code, body, _ = call("GET", "/api/doc?pageNum=1&pageSize=100", admin)
    assert code == 200 and body["code"] == 0, (code, body)
    docs = body["data"]["list"]
    say("现有文档 %d 份：" % len(docs))
    kb_id = None
    for d in docs:
        code, pbody, _ = call("GET", "/api/doc/%s/preview" % d["id"], admin)
        assert code == 200 and pbody["code"] == 0, (d["id"], code, pbody)
        p = pbody["data"]
        if kb_id is None:
            kb_id = d["kbId"]
        head = (p.get("content") or "").replace("\n", " ")[:40]
        say("  - %s [%s] mode=%s chars=%s truncated=%s head=%s"
            % (d["fileName"], d["fileType"], p["mode"], len(p.get("content") or ""), p["truncated"], head))

    assert kb_id, "没有可用的知识库"

    produced = []
    try:
        # 2) docx：真上传 → 真预览，断言段落被保留
        docx = make_docx()
        did = upload(admin, kb_id, "preview-e2e.docx", docx)
        produced.append(did)
        code, pbody, _ = call("GET", "/api/doc/%s/preview" % did, admin)
        assert code == 200 and pbody["code"] == 0, (code, pbody)
        p = pbody["data"]
        say("\ndocx: mode=%s truncated=%s size=%s" % (p["mode"], p["truncated"], p["size"]))
        say("docx 正文：\n%s" % p["content"])
        assert p["mode"] == "text"
        assert "第一段：在线预览测试" in p["content"], p["content"]
        assert "第二段：特殊字符 & < > 与数字实体" in p["content"], p["content"]
        assert "\n" in p["content"], "段落没有换行"

        # 3) txt：中文 + CRLF
        txt = "第一行\r\n第二行：纯文本预览\r\n".encode("utf-8")
        tid = upload(admin, kb_id, "preview-e2e.txt", txt)
        produced.append(tid)
        code, pbody, _ = call("GET", "/api/doc/%s/preview" % tid, admin)
        p = pbody["data"]
        say("\ntxt: mode=%s chars=%s content=%r" % (p["mode"], len(p["content"]), p["content"]))
        assert p["mode"] == "text" and "纯文本预览" in p["content"]

        # 4) 超大 txt：断言 truncated + 20 万字符上限。
        #    内容刻意用纯换行（25 万个字符、没有可切片的文本）：预览截断与"文件多大"
        #    无关，但这样的文件 kb-ai 会很快判失败/就绪，不会让一个 300KB 的正文
        #    在 Ollama 上排队几分钟 —— 收尾删除要等终态，等不起。
        big = "\n" * 250000
        bid = upload(admin, kb_id, "preview-big.txt", big.encode("utf-8"))
        produced.append(bid)
        code, pbody, _ = call("GET", "/api/doc/%s/preview" % bid, admin)
        p = pbody["data"]
        say("\nbig txt: mode=%s chars=%s truncated=%s size=%s"
            % (p["mode"], len(p["content"]), p["truncated"], p["size"]))
        assert p["mode"] == "text" and p["truncated"] is True
        assert len(p["content"]) == 200000, len(p["content"])

        # 5) pdf：只回 mode=pdf（前端用下载字节渲染）
        pid = upload(admin, kb_id, "preview-e2e.pdf", make_pdf())
        produced.append(pid)
        code, pbody, _ = call("GET", "/api/doc/%s/preview" % pid, admin)
        p = pbody["data"]
        say("\npdf: mode=%s content=%r size=%s" % (p["mode"], p["content"], p["size"]))
        assert p["mode"] == "pdf" and p["content"] is None
        code, blob, _ = call("GET", "/api/doc/%s/download" % pid, admin)
        assert code == 200 and blob is None, "下载应返回字节流而不是 JSON"

        # 6) 边界：未登录 401、非法 id 10001、不存在 10004
        code, body, _ = call("GET", "/api/doc/%s/preview" % pid)
        say("\n匿名预览：HTTP %s body=%s" % (code, json.dumps(body, ensure_ascii=False)))
        assert code == 401
        code, body, _ = call("GET", "/api/doc/abc/preview", admin)
        say("非法 id：HTTP %s code=%s" % (code, body["code"]))
        assert body["code"] == 10001
        code, body, _ = call("GET", "/api/doc/9/preview", admin)
        say("不存在：HTTP %s code=%s" % (code, body["code"]))
        assert body["code"] == 10004

        say("\nALL PASS")
    finally:
        for did in produced:
            wait_finished(admin, did, 45)
            say("清理 docId=%s -> %s" % (did, remove(admin, did)))


if __name__ == "__main__":
    try:
        main()
    finally:
        os.makedirs(os.path.dirname(OUT_PATH), exist_ok=True)
        with open(OUT_PATH, "w", encoding="utf-8") as f:
            f.write("\n".join(OUT))
        print("written " + OUT_PATH)
