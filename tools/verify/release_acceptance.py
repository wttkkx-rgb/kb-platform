"""Windows 本机交付验收，从当前 Git 提交构建隔离 MySQL、Java、AI 与网页环境。"""
from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import sqlite3
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from zipfile import ZipFile

import httpx
import pymysql
import yaml

ROOT = Path(__file__).resolve().parents[2]
OLLAMA = "http://127.0.0.1:11434"
JAVA_URL = "http://127.0.0.1:18081"
AI_URL = "http://127.0.0.1:18082"
WEB_URL = "http://127.0.0.1:18083"
PROXY_PORT = 18084


class FaultProxy:
    """本地故障注入代理，向量请求仍由实际 Ollama 模型处理。"""
    def __init__(self):
        self.lock = threading.Lock()
        self.gate = None
        self.lost_responses = 0
        proxy = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def do_GET(self):
                self.forward()

            def do_POST(self):
                self.forward()

            def forward(self):
                body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
                target = OLLAMA if self.path.startswith("/v1/") else AI_URL
                gate = None
                if self.path.startswith("/v1/embeddings"):
                    with proxy.lock:
                        if proxy.gate and proxy.gate["marker"].encode() in body:
                            gate, proxy.gate = proxy.gate, None
                    if gate:
                        gate["entered"].set()
                        if not gate["release"].wait(90) or gate["reject"]:
                            try:
                                self.send_error(503)
                            except OSError:
                                self.close_connection = True
                            return
                headers = {name: value for name, value in self.headers.items()
                           if name.lower() not in ("host", "connection", "content-length", "transfer-encoding")}
                try:
                    with httpx.Client(trust_env=False, timeout=180) as client:
                        with client.stream(self.command, target + self.path, content=body or None, headers=headers) as response:
                            lose_response = False
                            if self.path == "/ai/ingest":
                                with proxy.lock:
                                    if proxy.lost_responses:
                                        proxy.lost_responses -= 1
                                        lose_response = True
                            if lose_response:
                                response.read()
                                self.close_connection = True
                                self.connection.shutdown(socket.SHUT_RDWR)
                                return
                            self.send_response(response.status_code)
                            self.send_header("Content-Type", response.headers.get("content-type", "application/json"))
                            self.send_header("Connection", "close")
                            self.end_headers()
                            self.close_connection = True
                            for chunk in response.iter_raw():
                                self.wfile.write(chunk)
                                self.wfile.flush()
                except (httpx.HTTPError, OSError):
                    self.close_connection = True

        self.server = ThreadingHTTPServer(("127.0.0.1", PROXY_PORT), Handler)
        self.server.daemon_threads = True
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    def start(self):
        self.thread.start()

    def pause(self, marker):
        gate = {"marker": marker, "entered": threading.Event(), "release": threading.Event(), "reject": False}
        with self.lock:
            self.gate = gate
        return gate

    def close(self):
        with self.lock:
            if self.gate:
                self.gate["release"].set()
        self.server.shutdown()
        self.server.server_close()


class Acceptance:
    def __init__(self, args):
        self.args = args
        self.directory = ROOT / ".data" / ("release-acceptance-" + secrets.token_hex(4))
        self.directory.mkdir(parents=True)
        self.source = self.directory / "source"
        self.source.mkdir()
        self.children = {}
        self.faults = None
        self.client = httpx.Client(trust_env=False, timeout=180)
        self.report = {"startedAt": time.strftime("%Y-%m-%d %H:%M:%S"), "checks": [], "chatRequests": 0}
        self.admin = None
        self.employee = None
        self.created_documents = []

    def check(self, name, condition, details=None):
        self.report["checks"].append({"name": name, "passed": bool(condition), "details": details})
        (self.directory / "report.json").write_text(json.dumps(self.report, ensure_ascii=False, indent=2), encoding="utf-8")
        print(("PASS " if condition else "FAIL ") + name, flush=True)
        if not condition:
            raise RuntimeError(name)

    def build(self):
        self.report["commit"] = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT).decode().strip()
        snapshot = self.directory / "source.zip"
        subprocess.run(["git", "archive", "--format=zip", "--output=" + str(snapshot), "HEAD"], cwd=ROOT, check=True)
        with ZipFile(snapshot) as archive:
            for name in archive.namelist():
                if not (self.source / name).resolve().is_relative_to(self.source.resolve()):
                    raise RuntimeError("源码归档路径无效")
            archive.extractall(self.source)
        dependencies = ROOT / "kb-web/node_modules"
        destination = self.source / "kb-web/node_modules"
        if dependencies.is_dir():
            quoted_dest = str(destination).replace("'", "''")
            quoted_source = str(dependencies).replace("'", "''")
            subprocess.run(["powershell.exe", "-NoProfile", "-Command",
                            f"New-Item -ItemType Junction -Path '{quoted_dest}' -Target '{quoted_source}' | Out-Null"], check=True)
        else:
            self.command("dependencies", ["cmd.exe", "/d", "/c", "npm.cmd", "ci", "--ignore-scripts"], self.source / "kb-web")
        self.command("java-build", ["cmd.exe", "/d", "/c", "mvn.cmd", "-B", "-ntp", "-DskipTests", "package"], self.source / "kb-java")
        self.jar = self.source / "kb-java/target/kb-java-0.0.1-SNAPSHOT.jar"
        with ZipFile(self.jar) as archive:
            self.check("交付 JAR 使用外部私有配置", "BOOT-INF/classes/application-local.yml" not in archive.namelist())

    def command(self, name, argv, cwd, environment=None):
        with (self.directory / (name + ".log")).open("wb") as output:
            completed = subprocess.run(argv, cwd=cwd, env=environment, stdout=output, stderr=subprocess.STDOUT)
        if completed.returncode:
            raise RuntimeError(name + " 执行失败，请检查本次验收日志")

    def prepare(self):
        spec = importlib.util.spec_from_file_location("release_runtime", ROOT / "tools/ops/free-demo.py")
        self.runtime = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.runtime)
        runtime = self.runtime
        runtime.ROOT = self.source
        runtime.RUN = self.directory / "runtime"
        runtime.STATE = runtime.RUN / "state.json"
        runtime.FRONTEND = runtime.RUN / "web"
        runtime.write_nginx = self.write_nginx
        runtime.prepare(self.args.database_config)
        self.state = runtime.read_state()
        config_file = runtime.RUN / "config/application-demo.yml"
        config = yaml.safe_load(config_file.read_text(encoding="utf-8"))
        config["kb"]["ai"]["base-url"] = "http://127.0.0.1:" + str(PROXY_PORT)
        config["kb"]["ingest"]["recovery"].update({"interval-ms": 1000, "initial-delay-ms": 1000})
        config_file.write_text(yaml.safe_dump(config, allow_unicode=True, sort_keys=False), encoding="utf-8")
        self.command("frontend-build", ["cmd.exe", "/d", "/c", "npm.cmd", "run", "build", "--", "--outDir", str(runtime.FRONTEND)],
                     self.source / "kb-web", os.environ | {"VITE_REQUIRE_AUTH": "true", "VITE_DEMO_MODE": "false"})
        self.faults = FaultProxy()
        self.faults.start()

    def write_nginx(self):
        runtime = self.runtime
        directory = runtime.RUN / "nginx"
        directory.mkdir(parents=True, exist_ok=True)
        (directory / "logs").mkdir(exist_ok=True)
        text = f'''worker_processes 1;
error_log logs/error.log;
pid logs/nginx.pid;
events {{ worker_connections 256; }}
http {{
    include "{self.args.nginx.parent.as_posix()}/conf/mime.types";
    default_type application/octet-stream;
    access_log logs/access.log;
    server {{
        listen 127.0.0.1:18083;
        server_name localhost;
        root "{runtime.FRONTEND.as_posix()}";
        client_max_body_size 52m;
        location /internal {{ return 404; }}
        location /actuator {{ return 404; }}
        location /api/ {{
            proxy_pass http://127.0.0.1:18081;
            proxy_http_version 1.1;
            proxy_set_header Host $host;
            proxy_set_header X-Real-IP $remote_addr;
            proxy_buffering off;
            proxy_read_timeout 180s;
        }}
        location / {{ try_files $uri $uri/ /index.html; }}
    }}
}}
'''
        (directory / "nginx.conf").write_text(text, encoding="utf-8")

    def environment(self):
        return self.runtime.base_environment() | {"PYTHONUTF8": "1", "PYTHONIOENCODING": "utf-8", "PYTHONDONTWRITEBYTECODE": "1"}

    def launch(self, name, argv, cwd, environment):
        with (self.runtime.RUN / ("logs/" + name + ".log")).open("ab") as output:
            self.children[name] = subprocess.Popen(argv, cwd=cwd, env=environment,
                stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT,
                creationflags=subprocess.CREATE_NO_WINDOW)

    def start_java(self):
        state = self.state
        environment = self.environment() | {
            "SPRING_PROFILES_ACTIVE": "demo", "SPRING_CONFIG_ADDITIONAL_LOCATION": (self.runtime.RUN / "config").as_uri() + "/",
            "MYSQL_PASSWORD": state["db_password"], "KB_JWT_SECRET": state["jwt_secret"],
            "KB_INTERNAL_TOKEN": state["internal_token"], "KB_AI_CRYPTO_KEY": state["crypto_key"],
        }
        self.launch("java", [str(self.args.java), "-Xmx768m", "-Duser.timezone=Asia/Shanghai", "-jar", str(self.jar)], self.runtime.RUN, environment)
        self.wait_health(JAVA_URL + "/actuator/health", 120)

    def start_ai(self, direct=False):
        environment = self.environment() | {
            "KB_AI_DATA_DIR": str(self.runtime.RUN / "ai"), "KB_AI_JAVA_BASE_URL": JAVA_URL,
            "KB_AI_INTERNAL_TOKEN": self.state["internal_token"], "KB_AI_INGEST_LEASE_SECONDS": "60" if direct else "3",
            "KB_AI_EMBEDDING_PROVIDER": "openai", "KB_AI_EMBEDDING_MODEL": "qwen3-embedding:4b",
            "KB_AI_EMBEDDING_BASE_URL": OLLAMA + "/v1" if direct else "http://127.0.0.1:18084/v1",
            "KB_AI_EMBEDDING_API_KEY": "", "KB_AI_LLM_PROVIDER": "none",
        }
        self.launch("ai", [str(self.args.python), "-m", "uvicorn", "app.main:app", "--host", "127.0.0.1", "--port", "18082"], self.source / "kb-ai", environment)
        self.wait_health(AI_URL + "/health", 60)

    def start_web(self):
        directory = self.runtime.RUN / "nginx"
        self.launch("web", [str(self.args.nginx), "-p", directory.as_posix() + "/", "-c", "nginx.conf", "-g", "daemon off; master_process off;"], directory, self.environment())
        self.wait_health(WEB_URL + "/api/health", 20)

    def wait_health(self, url, timeout):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                if self.client.get(url, timeout=2).status_code == 200:
                    return
            except httpx.HTTPError:
                pass
            time.sleep(0.5)
        raise RuntimeError("服务启动超时，请检查本次验收日志")

    def stop(self, name):
        process = self.children.pop(name, None)
        if process and process.poll() is None:
            subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"], capture_output=True)
            process.wait(timeout=10)

    def api(self, method, path, token=None, **kwargs):
        response = self.client.request(method, WEB_URL + path,
            headers={"Authorization": "Bearer " + token} if token else {}, **kwargs)
        response.raise_for_status()
        result = response.json()
        if result.get("code") != 0:
            raise RuntimeError("业务验收失败 " + path + " code=" + str(result.get("code")))
        return result.get("data")

    def login(self, username, password):
        return self.api("POST", "/api/auth/login", json={"username": username, "password": password})["token"]

    def sql(self, query, parameters=()):
        with pymysql.connect(host="127.0.0.1", port=3306, user=self.state["db_user"],
                password=self.state["db_password"], database=self.state["database"],
                autocommit=True, cursorclass=pymysql.cursors.DictCursor) as connection:
            with connection.cursor() as cursor:
                cursor.execute(query, parameters)
                return cursor.fetchall()

    def job(self, doc_id):
        with sqlite3.connect(self.runtime.RUN / "ai/kb.sqlite3") as connection:
            connection.row_factory = sqlite3.Row
            row = connection.execute("SELECT task_id,state,attempts,callback_attempts FROM ingest_job WHERE doc_id=? ORDER BY index_version DESC LIMIT 1", (doc_id,)).fetchone()
            return dict(row) if row else None

    def ready(self, doc_id, timeout=150):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            status = self.api("GET", f"/api/doc/{doc_id}/status", self.admin)
            if status["status"] == "READY":
                return status
            if status["status"] == "FAILED":
                raise RuntimeError("文档处理失败，请检查验收日志")
            time.sleep(0.5)
        raise RuntimeError("文档处理超时")

    def upload(self, text):
        title = "验收任务-" + secrets.token_hex(4)
        data = self.api("POST", "/api/doc/upload", self.admin, data={"kbId": self.kb_id, "title": title},
            files={"file": (title + ".md", text.encode(), "text/markdown")})
        self.created_documents.append(str(data["docId"]))
        return str(data["docId"])

    def bootstrap(self):
        initial = self.login("admin", "admin123456")
        self.api("PUT", "/api/auth/password", initial, json={"oldPassword": "admin123456", "newPassword": self.state["admin_password"]})
        self.admin = self.login("admin", self.state["admin_password"])
        for name, password, department in [("employee", self.state["demo_password"], "1001"), ("outsider", secrets.token_urlsafe(20), "1002")]:
            data = self.api("POST", "/api/users", self.admin, json={"username": name, "password": password,
                "nickname": "验收员工", "deptId": department, "roles": ["USER"]})
            if name == "employee":
                self.employee_id = str(data["id"])
                self.employee = self.login(name, password)
            else:
                self.outsider = self.login(name, password)
        with httpx.Client(trust_env=False, timeout=180) as direct:
            self.kb_id = self.runtime.ensure_documents(direct, self.admin)
            self.runtime.ensure_read_grant(direct, self.admin, self.kb_id, self.employee_id)
        self.api("PUT", "/api/admin/ai-config", self.admin, json={"provider": "openai", "baseUrl": OLLAMA + "/v1", "chatModel": "qwen2.5:3b"})
        access = "本机验收环境\n" + WEB_URL + "\n管理员 admin\n密码 " + self.state["admin_password"] + "\n员工 employee\n密码 " + self.state["demo_password"] + "\n"
        (self.runtime.RUN / "access.txt").write_text(access, encoding="utf-8")

    def verify_basics(self):
        html = self.client.get(WEB_URL + "/").content
        expected = (self.runtime.FRONTEND / "index.html").read_bytes()
        self.check("网页使用当前构建产物", hashlib.sha256(html).digest() == hashlib.sha256(expected).digest())
        versions = self.sql("SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank")
        self.check("真实 MySQL 迁移 V1 至 V8", [row["version"] for row in versions] == [str(value) for value in range(1, 9)])
        page = self.api("GET", f"/api/doc?kbId={self.kb_id}&pageNum=1&pageSize=100", self.employee)
        self.check("员工可读取四份 READY 示例文档", len(page["list"]) == 4 and all(row["status"] == "READY" for row in page["list"]))
        with sqlite3.connect(self.runtime.RUN / "ai/kb.sqlite3") as connection:
            counts = connection.execute("SELECT COUNT(*),MIN(LENGTH(vector)),MAX(LENGTH(vector)) FROM chunk WHERE kb_id=?", (self.kb_id,)).fetchone()
        self.report["embedding"] = {"model": "qwen3-embedding:4b", "dimensions": counts[1] // 4, "chunks": counts[0]}
        self.check("实际嵌入模型生成 2560 维向量", counts[0] > 0 and counts[1] == counts[2] == 2560 * 4)
        for method, path in [("GET", "/api/admin/ai-config"), ("PUT", "/api/admin/ai-config"), ("POST", "/api/admin/ai-config/test")]:
            response = self.client.request(method, WEB_URL + path, json={}, headers={"Authorization": "Bearer " + self.employee})
            self.check("员工管理接口拒绝 " + method, response.status_code == 403 and response.json()["code"] == 10003)
        doc_id = str(page["list"][0]["id"])
        response = self.client.get(WEB_URL + f"/api/doc/{doc_id}/preview", headers={"Authorization": "Bearer " + self.outsider})
        self.check("跨账号原文访问被拒绝", response.status_code == 403)
        response = self.client.post(AI_URL + "/ai/retrieve", json={"question": "密码", "kbIds": [self.kb_id], "deptIds": ["1000"]})
        self.check("AI 接口拒绝匿名服务调用", response.status_code == 401)
        self.report["chatRequests"] += 1
        response = self.client.post(WEB_URL + "/api/ai/chat", json={"question": "办公账号的密码多久必须更换一次？请用一句话回答并附引用。",
            "kbIds": [self.kb_id], "topK": 1, "retrievalMode": "auto", "enableRerank": False, "temperature": 0},
            headers={"Authorization": "Bearer " + self.employee})
        events = []
        for block in response.text.replace("\r\n", "\n").split("\n\n"):
            name = next((line[6:].strip() for line in block.splitlines() if line.startswith("event:")), None)
            data = next((line[5:].strip() for line in block.splitlines() if line.startswith("data:")), None)
            if name and data:
                events.append((name, json.loads(data)))
        answer = "".join(data.get("text", "") for name, data in events if name == "delta")
        citations = next((data.get("citations", []) for name, data in events if name == "citation"), [])
        citation = citations[0] if citations else None
        self.report["answer"] = answer
        self.check("共享模型完成员工真实 SSE 问答", response.status_code == 200 and "90" in answer
                   and citation is not None and any(name == "done" for name, _ in events) and not any(name == "error" for name, _ in events))
        cited = self.api("GET", f"/api/doc/{citation['docId']}/segments/{citation['segmentId']}", self.employee)
        self.check("引用可以读取原文", "90" in cited["content"])
        preview = self.api("GET", f"/api/doc/{citation['docId']}/preview", self.employee)
        self.check("员工原文预览成功", bool(preview.get("content")))

    def verify_recovery(self):
        marker = "crash-marker-" + secrets.token_hex(4)
        gate = self.faults.pause(marker)
        doc_id = self.upload(marker + "\n\n这是一份任务恢复验收资料。")
        if not gate["entered"].wait(30):
            raise RuntimeError("未进入受控向量处理阶段")
        self.check("处理中任务已经持久化", self.job(doc_id)["state"] == "RUNNING")
        self.stop("ai")
        gate["reject"] = True
        gate["release"].set()
        self.start_ai()
        self.ready(doc_id)
        self.check("AI 进程中断后恢复任务", self.job(doc_id)["attempts"] == 2)

        marker = "callback-marker-" + secrets.token_hex(4)
        gate = self.faults.pause(marker)
        callback_doc = self.upload(marker + "\n\n这是一份回调恢复验收资料。")
        if not gate["entered"].wait(30):
            raise RuntimeError("回调故障注入未就绪")
        self.stop("java")
        gate["release"].set()
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            job = self.job(callback_doc)
            if job and job["state"] == "CALLBACK" and job["callback_attempts"]:
                break
            time.sleep(0.5)
        self.check("Java 离线时保存待回调结果", job["state"] == "CALLBACK" and job["callback_attempts"] > 0)
        self.start_java()
        self.ready(callback_doc)
        self.check("回调重发复用索引处理结果", self.job(callback_doc)["attempts"] == 1)

        with self.faults.lock:
            self.faults.lost_responses = 2
        response = self.api("POST", f"/api/doc/{doc_id}/reindex", self.admin)
        self.check("投递响应丢失时保留新版本", response["indexVersion"] == 2)
        self.ready(doc_id)
        self.check("重投后文档版本一致", self.sql("SELECT index_version FROM kb_doc WHERE id=%s", (doc_id,))[0]["index_version"] == 2)

        with self.faults.lock:
            self.faults.lost_responses = 2
        uncertain_doc = self.upload("upload-ack-marker-" + secrets.token_hex(4) + "\n\n上传确认丢失也应保留源文件。")
        self.ready(uncertain_doc)
        self.check("上传确认丢失后仍能就绪", self.sql("SELECT deleted FROM kb_doc WHERE id=%s", (uncertain_doc,))[0]["deleted"] == 0)

        self.sql("UPDATE kb_doc SET status='PENDING',index_version=2,chunk_count=0,updated_at='2000-01-01 00:00:00' WHERE id=%s", (uncertain_doc,))
        self.ready(uncertain_doc, timeout=30)
        self.check("旧版遗留在途文档被恢复轮询重投", self.job(uncertain_doc)["state"] in ("CALLBACK", "DONE"))

        config = self.api("GET", "/api/admin/ai-config", self.admin)
        self.check("Java 重启后共享模型配置保留", config["configured"] and config["chatModel"] == "qwen2.5:3b")
        for doc in self.created_documents:
            self.api("DELETE", f"/api/doc/{doc}", self.admin)
        self.stop("java")
        self.stop("ai")
        config_file = self.runtime.RUN / "config/application-demo.yml"
        normal_config = yaml.safe_load(config_file.read_text(encoding="utf-8"))
        normal_config["kb"]["ai"]["base-url"] = AI_URL
        normal_config["kb"]["ingest"]["recovery"].update({"interval-ms": 60000, "initial-delay-ms": 10000})
        config_file.write_text(yaml.safe_dump(normal_config, allow_unicode=True, sort_keys=False), encoding="utf-8")
        self.start_ai(direct=True)
        self.start_java()
        self.faults.close()
        self.faults = None
        self.check("恢复正常直连嵌入服务", self.client.get(AI_URL + "/health").json()["embedding"]["configured"])

    def run(self):
        try:
            self.build()
            self.prepare()
            self.start_ai()
            self.start_java()
            self.start_web()
            self.bootstrap()
            self.verify_basics()
            self.verify_recovery()
            self.report["completedAt"] = time.strftime("%Y-%m-%d %H:%M:%S")
            self.report["passed"] = True
            (self.directory / "report.json").write_text(json.dumps(self.report, ensure_ascii=False, indent=2), encoding="utf-8")
            print("验收通过，报告 " + str(self.directory / "report.json"), flush=True)
            print("网页 " + WEB_URL + "，本机账号文件 " + str(self.runtime.RUN / "access.txt"), flush=True)
            if self.args.serve:
                print("验收环境保持运行，按 Ctrl+C 停止。", flush=True)
                while True:
                    time.sleep(60)
        finally:
            for name in ("web", "java", "ai"):
                self.stop(name)
            if self.faults:
                self.faults.close()
            self.client.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--database-config", type=Path, default=ROOT / "kb-java/src/main/resources/application-local.yml")
    parser.add_argument("--python", type=Path, default=Path(os.environ.get("KB_AI_PYTHON", r"C:\Users\ASUS\.workbuddy\binaries\python\envs\default\Scripts\python.exe")))
    parser.add_argument("--java", type=Path, default=Path(os.environ.get("JAVA_HOME", r"C:\Program Files\Java\jdk-25.0.2")) / "bin/java.exe")
    parser.add_argument("--nginx", type=Path, required=True, help="本机 nginx.exe 的路径，旁边需有 conf/mime.types")
    parser.add_argument("--serve", action="store_true", help="验证成功后保持本机验收环境运行")
    args = parser.parse_args()
    Acceptance(args).run()


if __name__ == "__main__":
    main()
