"""Optional offline nginx integration; random loopback ports and a temporary prefix.

Uses a stub, not Java/MySQL/cpolar. Set KB_TEST_NGINX to a local nginx binary.
No existing runtime files are written and no existing process is signalled.
"""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import tempfile
import threading
import time
import unittest
from unittest import mock

import httpx

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("demo_gateway_test", ROOT / "tools/ops/free-demo.py")
demo = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(demo)
NGINX = os.environ.get("KB_TEST_NGINX") or shutil.which("nginx")


def free_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


@unittest.skipUnless(NGINX, "Set KB_TEST_NGINX to run isolated nginx integration")
class LoginGatewayTests(unittest.TestCase):
    @contextmanager
    def gateway(self, variant):
        seen = []
        release = threading.Event()
        five_inflight = threading.Event()
        lock = threading.Lock()

        class Stub(BaseHTTPRequestHandler):
            def log_message(self, *_args):
                pass

            def do_GET(self):
                self.send_response(200)
                self.end_headers()

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", "0"))))
                with lock:
                    seen.append(dict(self.headers))
                    if len(seen) == 5:
                        five_inflight.set()
                if body.get("username") == "hold":
                    release.wait(8)
                payload = json.dumps({"headers": dict(self.headers)}).encode()
                self.send_response(200 if body.get("password") == "correct-test-only" else 401)
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

        stub = ThreadingHTTPServer(("127.0.0.1", 0), Stub)
        stub_thread = threading.Thread(target=stub.serve_forever, daemon=True)
        stub_thread.start()
        self.addCleanup(stub.server_close)
        self.addCleanup(stub.shutdown)
        try:
            with tempfile.TemporaryDirectory(prefix="kb-login-nginx-test-") as directory:
                run = Path(directory)
                (run / "logs").mkdir()
                (run / "temp").mkdir()
                (run / "web").mkdir()
                (run / "bin/conf").mkdir(parents=True)
                (run / "bin/conf/mime.types").write_text("types {}\n", encoding="utf-8")
                port = free_port()
                backend_port = stub.server_port
                if variant == "demo":
                    with mock.patch.multiple(demo, RUN=run, NGINX=run / "bin/nginx",
                                             FRONTEND=run / "web",
                                             PORTS={"java": backend_port, "web": port}):
                        (run / "nginx").mkdir()
                        demo.write_nginx()
                    config = (run / "nginx/nginx.conf").read_text(encoding="utf-8")
                else:
                    config = (ROOT / "deploy/nginx.conf").read_text(encoding="utf-8")
                    # Docker service DNS is unavailable here; keep all real locations/limits.
                    config = re.sub(r"upstream kb_java \{.*?\n\}",
                                    f"upstream kb_java {{ server 127.0.0.1:{backend_port}; }}",
                                    config, count=1, flags=re.S)
                    config = config.replace("listen 8080;", f"listen 127.0.0.1:{port};")
                    config = config.replace("/usr/share/nginx/html", (run / "web").as_posix())
                    config = "events {}\nhttp {\n" + config + "\n}\n"
                config_file = run / "test.conf"
                config_file.write_text(config, encoding="utf-8")
                command = [str(NGINX), "-p", run.as_posix() + "/", "-c", "test.conf",
                           "-g", "daemon off; master_process off;"]
                syntax = subprocess.run(command + ["-t"], capture_output=True)
                self.assertEqual(syntax.returncode, 0, syntax.stderr.decode(errors="replace"))
                process = subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                try:
                    url = f"http://127.0.0.1:{port}"
                    deadline = time.monotonic() + 5
                    with httpx.Client(trust_env=False, timeout=3) as client:
                        while True:
                            try:
                                client.get(url + "/api/health")
                                break
                            except httpx.ConnectError:
                                if time.monotonic() >= deadline or process.poll() is not None:
                                    self.fail("Temporary nginx did not start")
                                time.sleep(0.05)
                        yield client, url, seen, five_inflight, release
                finally:
                    release.set()
                    process.terminate()
                    process.wait(timeout=5)
        finally:
            release.set()

    def test_rotating_names_are_bounded_and_login_recovers_after_one_second(self):
        for variant in ("demo", "compose"):
            with self.subTest(variant=variant), self.gateway(variant) as (client, url, seen, _, _release):
                statuses = [client.post(url + "/api/auth/login", json={
                    "username": f"nonexistent-{index}", "password": "wrong-test-only",
                }, headers={"X-Forwarded-For": f"203.0.113.{index}",
                            "X-Real-IP": f"198.51.100.{index}", "Forwarded": "for=192.0.2.1",
                            "Host": f"attacker-{index}.invalid"}).status_code for index in range(20)]
                self.assertIn(429, statuses)
                self.assertLessEqual(len(seen), 7)
                self.assertTrue(set(statuses) <= {401, 429})
                for headers in seen:
                    normalized = {key.lower(): value for key, value in headers.items()}
                    self.assertEqual(normalized.get("x-real-ip"), "127.0.0.1")
                    self.assertNotIn("x-forwarded-for", normalized)
                    self.assertNotIn("forwarded", normalized)
                time.sleep(1.1)
                self.assertEqual(client.post(url + "/api/auth/login", json={
                    "username": "another-account", "password": "correct-test-only",
                }).status_code, 200)

    def test_slow_logins_have_at_most_five_upstream_requests_inflight(self):
        for variant in ("demo", "compose"):
            with self.subTest(variant=variant), self.gateway(variant) as (client, url, seen, five, release):
                pool = ThreadPoolExecutor(max_workers=5)
                pending = [pool.submit(client.post, url + "/api/auth/login", timeout=10,
                                       json={"username": "hold", "password": "wrong-test-only"})
                           for _ in range(5)]
                try:
                    self.assertTrue(five.wait(3), "Five test requests must reach stub")
                    response = client.post(url + "/api/auth/login", json={
                        "username": "sixth", "password": "wrong-test-only",
                    })
                    self.assertEqual(response.status_code, 429)
                    self.assertEqual(len(seen), 5)
                    self.assertEqual(client.get(url + "/api/health").status_code, 200)
                finally:
                    release.set()
                    pool.shutdown(wait=True)
                    for future in pending:
                        self.assertEqual(future.result().status_code, 401)

    def test_gateway_preserves_private_paths_and_login_method_restriction(self):
        for variant in ("demo", "compose"):
            with self.subTest(variant=variant), self.gateway(variant) as (client, url, seen, _, _release):
                for path in ("/internal", "/internal/anything", "/actuator", "/actuator/health"):
                    self.assertEqual(client.get(url + path).status_code, 404)
                self.assertEqual(client.get(url + "/api/auth/login").status_code, 403)
                self.assertEqual(seen, [])


if __name__ == "__main__":
    unittest.main()
