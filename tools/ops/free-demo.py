"""This machine's isolated demo operations. Never reuse the business database."""
import base64
import ctypes
import json
import importlib.util
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import sys
import time

import httpx
import pymysql
import yaml

ROOT = Path(os.environ.get("KB_DEMO_ROOT", Path(__file__).resolve().parents[2])).resolve()
RUN = ROOT / ".data" / "free-demo"
STATE = RUN / "state.json"
NGINX = RUN / "bin/nginx/nginx.exe"
AI_PYTHON = Path(r"C:\Users\ASUS\.workbuddy\binaries\python\envs\default\Scripts\python.exe")
JAVA = Path(os.environ.get("KB_DEMO_JAVA") or
            (str(Path(os.environ["JAVA_HOME"]) / "bin/java.exe") if os.environ.get("JAVA_HOME") else None) or
            shutil.which("java") or "java").resolve()
OLLAMA = Path(r"D:\install\Ollama\ollama.exe")
FRONTEND = RUN / "web"
PORTS = {"java": 18081, "ai": 18082, "web": 18083}

def read_state():
    state = json.loads(STATE.read_text(encoding="utf-8"))
    if state.get("root") != str(ROOT) or state.get("ports") != PORTS:
        raise RuntimeError("Unexpected demo state")
    if not state.get("database", "").startswith("kb_demo_") or not state["database"][8:].isalnum():
        raise RuntimeError("Refusing non-demo database")
    return state

def save_state(state):
    temporary = STATE.with_suffix(".tmp")
    temporary.write_text(json.dumps(state, indent=2), encoding="utf-8")
    os.replace(temporary, STATE)

def listening(port):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=0.5):
            return True
    except OSError:
        return False

def base_environment():
    allowed = {"SYSTEMROOT", "SYSTEMDRIVE", "WINDIR", "TEMP", "TMP", "PATH", "PATHEXT",
               "USERPROFILE", "HOMEDRIVE", "HOMEPATH", "USERNAME", "USERDOMAIN", "APPDATA",
               "LOCALAPPDATA", "PROGRAMDATA", "PROGRAMFILES", "PROGRAMFILES(X86)",
               "JAVA_HOME", "OLLAMA_MODELS", "KB_AI_PYTHON", "KB_DEMO_JAVA"}
    return {key: value for key, value in os.environ.items() if key.upper() in allowed}

def prepare(database_config_path=None):
    if STATE.exists():
        configure(read_state())
        print("Existing isolated demo state retained")
        return
    if any(listening(port) for port in PORTS.values()):
        raise RuntimeError("A demo port is already occupied")
    RUN.mkdir(parents=True, exist_ok=False)
    principal = os.environ.get("USERDOMAIN", "") + "\\" + os.environ["USERNAME"]
    acl = subprocess.run(["icacls", str(RUN), "/inheritance:r", "/grant:r", principal + ":(OI)(CI)F", "SYSTEM:(OI)(CI)F"], capture_output=True)
    if acl.returncode:
        raise RuntimeError("Unable to restrict demo directory permissions")
    suffix = secrets.token_hex(4)
    state = {
        "root": str(ROOT), "ports": PORTS, "database": "kb_demo_" + suffix,
        "db_user": "kbdemo_" + suffix, "db_password": secrets.token_hex(24),
        "jwt_secret": secrets.token_hex(32), "internal_token": secrets.token_hex(32),
        "crypto_key": base64.b64encode(secrets.token_bytes(32)).decode(),
        "admin_password": secrets.token_urlsafe(24), "demo_username": "demo",
        "demo_password": secrets.token_urlsafe(12), "processes": {},
    }
    # Read the local connection only to create a new empty database/account; no business rows are read.
    connection_file = Path(database_config_path) if database_config_path else ROOT / "kb-java/src/main/resources/application-local.yml"
    local = yaml.safe_load(connection_file.read_text(encoding="utf-8-sig"))
    source = local["spring"]["datasource"]
    connection = pymysql.connect(host="127.0.0.1", port=3306, user=str(source["username"]), password=str(source["password"]), autocommit=True)
    try:
        with connection.cursor() as cursor:
            cursor.execute("CREATE DATABASE `" + state["database"] + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci")
            cursor.execute("CREATE USER %s@'localhost' IDENTIFIED BY %s", (state["db_user"], state["db_password"]))
            cursor.execute("SELECT @@partial_revokes")
            grant_schema = state["database"] if cursor.fetchone()[0] else state["database"].replace("_", "\\_")
            cursor.execute("GRANT ALL PRIVILEGES ON `" + grant_schema + "`.* TO %s@'localhost'", (state["db_user"],))
    finally:
        connection.close()
    save_state(state)
    configure(state)
    print("Created a separate demo database, restricted database account and private runtime directory")

def configure(state):
    for name in ("storage", "uploads", "ai", "logs", "config", "nginx/logs", "nginx/temp"):
        (RUN / name).mkdir(parents=True, exist_ok=True)
    config = yaml.safe_load((ROOT / "deploy/application-prod.yml").read_text(encoding="utf-8"))
    config["server"].update({"port": PORTS["java"], "address": "127.0.0.1"})
    config["spring"]["datasource"].update({
        "url": f"jdbc:mysql://127.0.0.1:3306/{state['database']}?characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true",
        "username": state["db_user"],
    })
    config["kb"]["ai"]["base-url"] = f"http://127.0.0.1:{PORTS['ai']}"
    config["kb"]["storage"]["root"] = (RUN / "storage").as_posix()
    config["kb"]["storage"]["staging-root"] = (RUN / "uploads").as_posix()
    (RUN / "config/application-demo.yml").write_text(yaml.safe_dump(config, allow_unicode=True, sort_keys=False), encoding="utf-8")
    write_nginx()

def write_nginx():
    # Public demo permits reading sample documents and normal chat; configuration and uploads stay local.
    proxy = f"""proxy_pass http://127.0.0.1:{PORTS['java']};
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Trace-Id $http_x_trace_id;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For "";
        proxy_set_header Forwarded "";
        proxy_connect_timeout 5s;
        proxy_read_timeout 300s;
        proxy_buffering off;
        proxy_cache off;
        proxy_set_header Connection \"\";"""
    config = f"""worker_processes 1;
pid logs/nginx.pid;
error_log logs/error.log warn;
events {{ worker_connections 128; }}
http {{
    include {NGINX.parent.as_posix()}/conf/mime.types;
    default_type application/octet-stream;
    access_log off;
    client_max_body_size 5m;
    # cpolar is a shared ingress, not a verified visitor IP source.
    limit_req_zone $server_name zone=login_ingress:1m rate=1r/s;
    limit_conn_zone $server_name zone=login_inflight:1m;
    limit_req_status 429;
    limit_conn_status 429;
    server {{
        listen 127.0.0.1:{PORTS['web']};
        server_name _;
        root {FRONTEND.as_posix()};
        index index.html;
        location = /index.html {{ add_header Cache-Control \"no-store\"; }}
        location /assets/ {{ try_files $uri =404; }}
        location / {{ try_files $uri $uri/ /index.html; }}
        location = /internal {{ return 404; }}
        location ^~ /internal/ {{ return 404; }}
        location = /actuator {{ return 404; }}
        location ^~ /actuator/ {{ return 404; }}
        location ^~ /api/user/ai-config {{ return 403; }}
        location = /api/auth/password {{ return 403; }}
        location ^~ /api/users {{ return 403; }}
        location = /api/auth/login {{
            limit_except POST {{ deny all; }}
            limit_req zone=login_ingress burst=5 nodelay;
            limit_conn login_inflight 5;
            {proxy}
        }}
        location = /api/auth/logout {{ limit_except POST {{ deny all; }} {proxy} }}
        location = /api/ai/chat {{ limit_except POST {{ deny all; }} {proxy} gzip off; add_header X-Accel-Buffering no; }}
        location = /api/chat/sessions {{ limit_except GET POST {{ deny all; }} {proxy} }}
        location ^~ /api/chat/sessions/ {{ limit_except GET DELETE {{ deny all; }} {proxy} }}
        location /api/ {{ limit_except GET {{ deny all; }} {proxy} }}
    }}
}}
"""
    (RUN / "nginx/nginx.conf").write_text(config, encoding="utf-8")

def birth_from_handle(handle):
    kernel = ctypes.windll.kernel32
    creation, exit_time, kernel_time, user_time = [ctypes.c_ulonglong() for _ in range(4)]
    kernel.GetProcessTimes.argtypes = [ctypes.c_void_p] + [ctypes.c_void_p] * 4
    if not kernel.GetProcessTimes(handle, ctypes.byref(creation), ctypes.byref(exit_time), ctypes.byref(kernel_time), ctypes.byref(user_time)):
        return None
    return creation.value

def process_birth(pid):
    kernel = ctypes.windll.kernel32
    kernel.OpenProcess.restype = ctypes.c_void_p
    kernel.CloseHandle.argtypes = [ctypes.c_void_p]
    kernel.WaitForSingleObject.argtypes = [ctypes.c_void_p, ctypes.c_uint]
    handle = kernel.OpenProcess(0x1000 | 0x100000, False, int(pid))
    if not handle:
        return None
    try:
        if kernel.WaitForSingleObject(handle, 0) != 258:
            return None
        return birth_from_handle(handle)
    finally:
        kernel.CloseHandle(handle)

def launch(name, argv, cwd, env):
    state = read_state()
    record = state["processes"].get(name)
    if record and record.get("birth") and process_birth(record["pid"]) == record["birth"]:
        print(name + " already running")
        return
    if name in PORTS and listening(PORTS[name]):
        raise RuntimeError("Refusing to replace an unrelated process on the demo port")
    with (RUN / f"logs/{name}.log").open("ab") as out, (RUN / f"logs/{name}.err.log").open("ab") as err:
        # The terminal is in a kill-on-close Job. Keep the authorized demo alive after it closes.
        process = subprocess.Popen(argv, cwd=cwd, env=env, stdin=subprocess.DEVNULL, stdout=out, stderr=err, creationflags=subprocess.CREATE_NO_WINDOW | subprocess.CREATE_BREAKAWAY_FROM_JOB)
    state["processes"][name] = {"pid": process.pid, "birth": process_birth(process.pid)}
    save_state(state)
    print(name + " launched")

def wait_health(url, seconds=90):
    with httpx.Client(trust_env=False, timeout=3) as client:
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            try:
                response = client.get(url)
                if response.status_code == 200:
                    return
            except httpx.HTTPError:
                pass
            time.sleep(1)
    raise RuntimeError("Demo health timeout; inspect its private logs")

def start():
    state = read_state()
    env = base_environment()
    env.update({"PYTHONIOENCODING": "utf-8", "PYTHONDONTWRITEBYTECODE": "1"})
    if not listening(11434):
        model_env = env | {"OLLAMA_HOST": "127.0.0.1:11434", "OLLAMA_NUM_PARALLEL": "1", "OLLAMA_MAX_LOADED_MODELS": "2"}
        launch("ollama", [str(OLLAMA), "serve"], str(RUN), model_env)
    wait_health("http://127.0.0.1:11434/api/tags", 30)
    ai_env = env | {
        "KB_AI_DATA_DIR": str(RUN / "ai"), "KB_AI_JAVA_BASE_URL": "http://127.0.0.1:18081",
        "KB_AI_INTERNAL_TOKEN": state["internal_token"],
        "KB_AI_EMBEDDING_PROVIDER": "openai", "KB_AI_EMBEDDING_MODEL": "qwen3-embedding:4b",
        "KB_AI_EMBEDDING_BASE_URL": "http://127.0.0.1:11434/v1", "KB_AI_EMBEDDING_API_KEY": "",
        "KB_AI_LLM_PROVIDER": "openai", "KB_AI_LLM_MODEL": "qwen2.5:3b",
        "KB_AI_LLM_BASE_URL": "http://127.0.0.1:11434/v1", "KB_AI_LLM_API_KEY": "",
    }
    launch("ai", [str(AI_PYTHON), "-m", "uvicorn", "app.main:app", "--host", "127.0.0.1", "--port", "18082", "--workers", "1"], str(ROOT / "kb-ai"), ai_env)
    wait_health("http://127.0.0.1:18082/health", 45)
    java_env = env | {"SPRING_PROFILES_ACTIVE": "demo", "SPRING_CONFIG_ADDITIONAL_LOCATION": (RUN / "config").as_uri() + "/", "MYSQL_PASSWORD": state["db_password"], "KB_JWT_SECRET": state["jwt_secret"], "KB_INTERNAL_TOKEN": state["internal_token"], "KB_AI_CRYPTO_KEY": state["crypto_key"]}
    launch("java", [str(JAVA), "-Xms128m", "-Xmx768m", "-jar", str(ROOT / "kb-java/target/kb-java-0.0.1-SNAPSHOT.jar"), "--server.port=18081", "--server.address=127.0.0.1"], str(RUN), java_env)
    wait_health("http://127.0.0.1:18081/actuator/health", 90)
    test = subprocess.run([str(NGINX), "-t", "-p", (RUN / "nginx").as_posix() + "/", "-c", "nginx.conf"], capture_output=True)
    if test.returncode:
        raise RuntimeError("Demo nginx syntax validation failed")
    if not (FRONTEND / "index.html").is_file():
        raise RuntimeError("Build the demo frontend before exposing the web port")
    # Provisioning must finish before the public-facing gateway is launched.
    print("Private Java/AI/model services ready; run provision before serve")

def api(client, method, path, data=None, token=None):
    response = client.request(method, "http://127.0.0.1:18081" + path, json=data, headers={"Authorization": "Bearer " + token} if token else {})
    response.raise_for_status()
    body = response.json()
    if body.get("code") != 0:
        raise RuntimeError("Demo API rejected " + method + " " + path + " with code " + str(body.get("code")))
    return body.get("data")

def ensure_documents(client, admin):
    state = read_state()
    page = api(client, "GET", "/api/kb?pageNum=1&pageSize=100", token=admin)
    kb = next((item for item in page["list"] if item.get("code") == "demo-policy"), None)
    if kb is None:
        kb = api(client, "POST", "/api/kb", {"name": "公司制度库（演示）", "code": "demo-policy", "visibility": "PRIVATE", "chunkSize": 400, "chunkOverlap": 60}, admin)
    kb_id = str(kb["id"])
    spec = importlib.util.spec_from_file_location("sample_docs", ROOT / "demo/import_demo.py")
    sample = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(sample)
    page = api(client, "GET", f"/api/doc?kbId={kb_id}&pageNum=1&pageSize=100", token=admin)
    existing = {item["title"]: item for item in page["list"]}
    for document in sample.DOCS:
        item = existing.get(document["title"])
        if item is None:
            path = ROOT / "demo/docs" / document["file"]
            with path.open("rb") as content:
                response = client.post("http://127.0.0.1:18081/api/doc/upload", headers={"Authorization": "Bearer " + admin}, data={"kbId": kb_id, "title": document["title"], "tags": document["tags"]}, files={"file": (path.name, content, "text/markdown")})
            response.raise_for_status()
            body = response.json()
            if body.get("code") != 0:
                raise RuntimeError("Sample document upload rejected")
            doc_id = str(body["data"]["docId"])
        else:
            doc_id = str(item["id"])
        deadline = time.monotonic() + 180
        while time.monotonic() < deadline:
            status = api(client, "GET", f"/api/doc/{doc_id}/status", token=admin)["status"]
            if status == "READY":
                break
            if status == "FAILED":
                raise RuntimeError("Sample document failed; inspect demo logs before retrying")
            time.sleep(1)
        else:
            raise RuntimeError("Sample document readiness timeout")
    return kb_id

def ensure_read_grant(client, admin, kb_id, user_id):
    def has_read_grant():
        page = api(client, "GET", f"/api/kb/{kb_id}/authorize?subjectType=USER&pageNum=1&pageSize=100", token=admin)
        existing = next((item for item in page["list"] if str(item["subjectId"]) == str(user_id)), None)
        if existing and existing["permLevel"] != "READ":
            raise RuntimeError("Unexpected demo permission; refusing to broaden access")
        return existing is not None
    if has_read_grant():
        return
    try:
        granted = api(client, "POST", f"/api/kb/{kb_id}/authorize", {"grants": [{"subjectType": "USER", "subjectId": user_id, "permLevel": "READ"}], "replace": False}, admin)
        if granted.get("failedItems"):
            raise RuntimeError("Sample library grant failed")
    except (httpx.HTTPError, RuntimeError):
        # The server may have committed the grant before its response was lost.
        if not has_read_grant():
            raise

def provision():
    state = read_state()
    if state.get("provisioned"):
        print("Existing provisioned demo retained")
        return
    with httpx.Client(trust_env=False, timeout=30) as client:
        try:
            admin = api(client, "POST", "/api/auth/login", {"username": "admin", "password": state["admin_password"]})["token"]
        except (httpx.HTTPStatusError, RuntimeError):
            initial = api(client, "POST", "/api/auth/login", {"username": "admin", "password": "admin123456"})["token"]
            api(client, "PUT", "/api/auth/password", {"oldPassword": "admin123456", "newPassword": state["admin_password"]}, initial)
            admin = api(client, "POST", "/api/auth/login", {"username": "admin", "password": state["admin_password"]})["token"]
        for user_id in (2, 3):
            api(client, "DELETE", f"/api/users/{user_id}", token=admin)
        if not state.get("demo_user_id"):
            user = api(client, "POST", "/api/users", {"username": state["demo_username"], "nickname": "演示访客", "password": state["demo_password"], "deptId": "1000", "roles": ["USER"]}, admin)
            state["demo_user_id"] = str(user["id"])
            save_state(state)
    with httpx.Client(trust_env=False, timeout=30) as client:
        state["kb_id"] = ensure_documents(client, admin)
        ensure_read_grant(client, admin, state["kb_id"], state["demo_user_id"])
        state["provisioned"] = True
        save_state(state)
    write_access(state)
    print("Sample documents imported, default passwords secured and READ-only demo account ready")

def write_access(state):
    public_url = state.get("public_url", "http://127.0.0.1:18083")
    access = ("企业知识库免费演示\n访问地址：" + public_url + "\n账号：" + state["demo_username"] +
              "\n密码：" + state["demo_password"] +
              "\n\n可体验：示例知识库问答、引用、文档预览和下载。\n可以问：公司年假有几天？怎么算的？\n" +
              "此账号仅访问模拟资料，共用账号会共用会话历史。\n演示电脑需保持开机联网，免费域名可能变化。\n")
    (RUN / "demo-access.txt").write_text(access, encoding="utf-8")
    (RUN / "public-url.txt").write_text(public_url + "\n", encoding="utf-8")

def serve():
    state = read_state()
    if not state.get("provisioned"):
        raise RuntimeError("Public-facing gateway requires successful provisioning")
    write_nginx()
    launch("web", [str(NGINX), "-p", (RUN / "nginx").as_posix() + "/", "-c", "nginx.conf", "-g", "daemon off; master_process off;"], str(RUN / "nginx"), base_environment())
    wait_health("http://127.0.0.1:18083/api/health", 10)
    print("Demo web gateway ready on http://127.0.0.1:18083")

def stop(names=("web", "java", "ai")):
    state = read_state()
    kernel = ctypes.windll.kernel32
    kernel.OpenProcess.restype = ctypes.c_void_p
    kernel.TerminateProcess.argtypes = [ctypes.c_void_p, ctypes.c_uint]
    kernel.CloseHandle.argtypes = [ctypes.c_void_p]
    kernel.WaitForSingleObject.argtypes = [ctypes.c_void_p, ctypes.c_uint]
    for name in names:
        record = state["processes"].get(name)
        if record and record.get("birth"):
            handle = kernel.OpenProcess(0x1000 | 0x100000 | 1, False, record["pid"])
            if not handle:
                continue
            try:
                if birth_from_handle(handle) != record["birth"]:
                    continue
                if kernel.WaitForSingleObject(handle, 0) == 0:
                    continue
                if not kernel.TerminateProcess(handle, 0):
                    raise RuntimeError("Unable to stop the owned demo process")
                if kernel.WaitForSingleObject(handle, 10000) != 0:
                    raise RuntimeError("Demo process did not exit")
                print(name + " stopped")
            finally:
                kernel.CloseHandle(handle)
    if "ollama" in names:
        print("Recorded demo model process stopped; MySQL, data and existing tunnels untouched")
    else:
        print("Demo data retained; shared MySQL/Ollama and existing tunnels untouched")

def status():
    state = read_state()
    print(json.dumps({"demo_ports": {name: listening(port) for name, port in PORTS.items()}, "provisioned": bool(state.get("provisioned")), "process_identity": {name: bool(rec.get("birth")) and process_birth(rec["pid"]) == rec["birth"] for name, rec in state["processes"].items()}}, ensure_ascii=False))

def resume():
    start()
    serve()
    write_access(read_state())

if __name__ == "__main__":
    actions = {"prepare": prepare, "start": start, "provision": provision, "serve": serve, "resume": resume, "stop": stop, "status": status}
    if len(sys.argv) != 2 or sys.argv[1] not in actions:
        raise SystemExit("Use prepare, start, provision, serve, status or stop")
    try:
        actions[sys.argv[1]]()
    except Exception as exc:
        # Exception strings may include credentials. Keep them in memory and report only the type.
        print("Demo operation failed: " + type(exc).__name__ + (" - " + str(exc) if isinstance(exc, RuntimeError) else ""), file=sys.stderr)
        raise SystemExit(1)
