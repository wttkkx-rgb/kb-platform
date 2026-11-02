"""Isolated regression tests; never use an existing demo runtime or service."""
import ctypes
import importlib.util
import json
from pathlib import Path
import tempfile
import types
import unittest
from unittest import mock

import httpx
import yaml


_SPEC = importlib.util.spec_from_file_location(
    "free_demo_under_test", Path(__file__).with_name("free-demo.py")
)
demo = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(demo)


class FreeDemoTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="kb-free-demo-test-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.run = self.root / ".data" / "free-demo"
        self.run.mkdir(parents=True)
        self.state_file = self.run / "state.json"
        for name, value in {
            "ROOT": self.root,
            "RUN": self.run,
            "STATE": self.state_file,
            "NGINX": self.run / "bin/nginx/nginx.exe",
            "FRONTEND": self.run / "web",
        }.items():
            self.patch(demo, name, value)

        # A missed stub must fail the test before any real external operation.
        self.db_connect = self.patch(
            demo.pymysql, "connect", side_effect=AssertionError("Unexpected database access")
        )
        self.http_client = self.patch(
            demo.httpx, "Client", side_effect=AssertionError("Unexpected HTTP client")
        )
        self.patch(
            demo.socket, "create_connection", side_effect=AssertionError("Unexpected socket access")
        )
        self.popen = self.patch(
            demo.subprocess, "Popen", side_effect=AssertionError("Unexpected process creation")
        )
        self.subprocess_run = self.patch(
            demo.subprocess, "run", side_effect=AssertionError("Unexpected command execution")
        )
        self.kernel = mock.MagicMock()
        self.patch(demo.ctypes, "windll", types.SimpleNamespace(kernel32=self.kernel), create=True)
        self.patch("builtins", "print")

    def patch(self, target, name, *args, **kwargs):
        if isinstance(target, str):
            patcher = mock.patch(target + "." + name, *args, **kwargs)
        else:
            patcher = mock.patch.object(target, name, *args, **kwargs)
        result = patcher.start()
        self.addCleanup(patcher.stop)
        return result

    def write_state(self, **changes):
        state = {
            "root": str(self.root),
            "ports": demo.PORTS.copy(),
            "database": "kb_demo_a1b2c3d4",
            "db_user": "unused_test_user",
            "db_password": "unused-test-password",
            "processes": {},
        }
        state.update(changes)
        self.state_file.write_text(json.dumps(state), encoding="utf-8")
        return state

    def process_handle(self, actual_birth):
        handle = 987654
        self.kernel.OpenProcess.return_value = handle
        self.kernel.TerminateProcess.return_value = 1
        self.kernel.WaitForSingleObject.side_effect = [258, 0]

        def process_times(received_handle, creation, _exit, _kernel, _user):
            self.assertEqual(received_handle, handle)
            ctypes.cast(creation, ctypes.POINTER(ctypes.c_ulonglong))[0] = actual_birth
            return 1

        self.kernel.GetProcessTimes.side_effect = process_times
        return handle

    def test_launch_with_missing_birth_starts_and_records_new_process(self):
        for missing_birth in (None, 0):
            with self.subTest(birth=missing_birth):
                self.write_state(processes={"ai": {"pid": 101, "birth": missing_birth}})
                (self.run / "logs").mkdir(exist_ok=True)
                self.popen.reset_mock()
                self.popen.side_effect = None
                self.popen.return_value.pid = 202
                birth = self.patch(demo, "process_birth", side_effect=lambda pid: 9001 if pid == 202 else None)
                listening = self.patch(demo, "listening", return_value=False)

                demo.launch("ai", ["unused-python", "unused-app"], str(self.root), {})

                self.popen.assert_called_once()
                listening.assert_called_once_with(demo.PORTS["ai"])
                self.assertIn(mock.call(202), birth.call_args_list)
                self.assertEqual(demo.read_state()["processes"]["ai"], {"pid": 202, "birth": 9001})

    def test_launch_with_matching_birth_retains_owned_process(self):
        self.write_state(processes={"ai": {"pid": 101, "birth": 9001}})
        self.patch(demo, "process_birth", return_value=9001)

        demo.launch("ai", ["unused-python"], str(self.root), {})

        self.popen.assert_not_called()
        self.assertEqual(demo.read_state()["processes"]["ai"]["pid"], 101)

    def test_prepare_existing_state_recreates_configuration_without_database_access(self):
        original = self.write_state()
        deploy = self.root / "deploy"
        deploy.mkdir()
        (deploy / "application-prod.yml").write_text(
            yaml.safe_dump({
                "server": {},
                "spring": {"datasource": {}},
                "kb": {"ai": {}, "storage": {}},
            }), encoding="utf-8"
        )
        configure = self.patch(demo, "configure", wraps=demo.configure)

        demo.prepare()

        configure.assert_called_once_with(original)
        self.db_connect.assert_not_called()
        self.subprocess_run.assert_not_called()
        self.assertEqual(demo.read_state(), original)
        generated = yaml.safe_load((self.run / "config/application-demo.yml").read_text(encoding="utf-8"))
        self.assertEqual(generated["server"]["port"], demo.PORTS["java"])
        self.assertEqual(generated["spring"]["datasource"]["username"], original["db_user"])
        self.assertIn("/" + original["database"] + "?", generated["spring"]["datasource"]["url"])
        self.assertTrue((self.run / "nginx/nginx.conf").is_file())

    def test_shared_ingress_keeps_account_protection_without_five_minute_ip_lock(self):
        source = Path(__file__).resolve().parents[2] / "deploy/application-prod.yml"
        deploy = self.root / "deploy"
        deploy.mkdir()
        (deploy / "application-prod.yml").write_bytes(source.read_bytes())

        demo.configure(self.write_state())

        config = yaml.safe_load((self.run / "config/application-demo.yml").read_text(encoding="utf-8"))
        policy = config["kb"]["login-rate-limit"]
        self.assertTrue(policy["enabled"])
        self.assertEqual(policy["max-failures-per-account"], 5)
        self.assertEqual(policy["account-window-seconds"], 300)
        self.assertEqual(policy["max-failures-per-ip"], 20)
        self.assertEqual(policy["ip-window-seconds"], 1)

    def test_demo_login_has_shared_rate_and_inflight_limits(self):
        (self.run / "nginx").mkdir()
        demo.write_nginx()
        config = (self.run / "nginx/nginx.conf").read_text(encoding="utf-8")
        self.assertIn('limit_req_zone $server_name zone=login_ingress:1m rate=1r/s;', config)
        self.assertIn('limit_conn_zone $server_name zone=login_inflight:1m;', config)
        login = config.split('location = /api/auth/login {', 1)[1].split('proxy_pass', 1)[0]
        self.assertIn('limit_req zone=login_ingress burst=5 nodelay;', login)
        self.assertIn('limit_conn login_inflight 5;', login)
        self.assertIn('limit_req_status 429;', config)
        self.assertIn('limit_conn_status 429;', config)
        self.assertIn('proxy_set_header X-Real-IP $remote_addr;', config)
        self.assertIn('proxy_set_header X-Forwarded-For "";', config)
        self.assertIn('proxy_set_header Forwarded "";', config)
        self.assertNotIn('real_ip_header', config)

    def test_compose_login_matches_shared_ingress_policy(self):
        source = Path(__file__).resolve().parents[2] / "deploy/nginx.conf"
        config = source.read_text(encoding="utf-8")
        self.assertIn('limit_req_zone $server_name zone=login_ingress:1m rate=1r/s;', config)
        self.assertIn('limit_conn_zone $server_name zone=login_inflight:1m;', config)
        login = config.split('location = /api/auth/login {', 1)[1].split('proxy_pass', 1)[0]
        self.assertIn('limit_req zone=login_ingress burst=5 nodelay;', login)
        self.assertIn('limit_conn login_inflight 5;', login)
        self.assertIn('limit_req_status 429;', config)
        self.assertIn('limit_conn_status 429;', config)
        self.assertIn('proxy_set_header X-Forwarded-For "";', config)
        self.assertIn('proxy_set_header Forwarded "";', config)

    def test_provisioned_state_does_not_repeat_import_or_other_api_operations(self):
        original = self.write_state(provisioned=True, kb_id="7", demo_user_id="9")
        ensure_documents = self.patch(demo, "ensure_documents", side_effect=AssertionError("Unexpected import"))

        demo.provision()

        self.http_client.assert_not_called()
        ensure_documents.assert_not_called()
        self.db_connect.assert_not_called()
        self.assertEqual(demo.read_state(), original)

    def test_existing_documents_use_page_list_and_are_not_uploaded_again(self):
        self.write_state()
        sample_dir = self.root / "demo"
        sample_dir.mkdir()
        # There is deliberately no sample content file: an attempted re-upload fails.
        (sample_dir / "import_demo.py").write_text(
            'DOCS = [{"title": "Existing policy", "file": "policy.md", "tags": "demo"}]\n',
            encoding="utf-8",
        )
        client = mock.Mock(spec=["request", "post"])
        paths = []

        def respond(method, url, **_kwargs):
            self.assertEqual(method, "GET")
            path = url.removeprefix("http://127.0.0.1:18081")
            paths.append(path)
            data = {
                "/api/kb?pageNum=1&pageSize=100": {"list": [{"id": 7, "code": "demo-policy"}], "total": 1},
                "/api/doc?kbId=7&pageNum=1&pageSize=100": {"list": [{"id": 11, "title": "Existing policy", "status": "READY"}], "total": 1},
                "/api/doc/11/status": {"status": "READY"},
            }[path]
            return httpx.Response(200, json={"code": 0, "data": data}, request=httpx.Request(method, url))

        client.request.side_effect = respond

        kb_id = demo.ensure_documents(client, "unused-test-admin-token")

        self.assertEqual(kb_id, "7")
        self.assertIn("/api/doc?kbId=7&pageNum=1&pageSize=100", paths)
        client.post.assert_not_called()

    def test_read_grant_already_present_does_not_post(self):
        client = object()
        api = self.patch(demo, "api", return_value={"list": [
            {"subjectId": 99, "permLevel": "MANAGE"},
            {"subjectId": 9, "permLevel": "READ"},
        ], "total": 2})

        demo.ensure_read_grant(client, "unused-admin-token", "7", "9")

        api.assert_called_once_with(
            client, "GET", "/api/kb/7/authorize?subjectType=USER&pageNum=1&pageSize=100",
            token="unused-admin-token",
        )

    def test_read_grant_rejects_existing_broader_permission_without_post(self):
        client = object()
        for permission in ("WRITE", "MANAGE"):
            with self.subTest(permission=permission), mock.patch.object(
                demo, "api", return_value={"list": [{"subjectId": 9, "permLevel": permission}], "total": 1}
            ) as api:
                with self.assertRaisesRegex(RuntimeError, "Unexpected demo permission"):
                    demo.ensure_read_grant(client, "unused-admin-token", "7", "9")

                api.assert_called_once_with(
                    client, "GET", "/api/kb/7/authorize?subjectType=USER&pageNum=1&pageSize=100",
                    token="unused-admin-token",
                )

    def test_read_grant_recovers_after_committed_response_is_lost(self):
        client = object()
        api = self.patch(demo, "api", side_effect=[
            {"list": [], "total": 0},
            httpx.ReadTimeout("Synthetic lost response"),
            {"list": [{"subjectId": 9, "permLevel": "READ"}], "total": 1},
        ])

        demo.ensure_read_grant(client, "unused-admin-token", "7", "9")

        query = mock.call(client, "GET", "/api/kb/7/authorize?subjectType=USER&pageNum=1&pageSize=100", token="unused-admin-token")
        grant = mock.call(client, "POST", "/api/kb/7/authorize", {
            "grants": [{"subjectType": "USER", "subjectId": "9", "permLevel": "READ"}], "replace": False,
        }, "unused-admin-token")
        self.assertEqual(api.call_args_list, [query, grant, query])

    def test_read_grant_reraises_timeout_when_permission_was_not_committed(self):
        client = object()
        timeout = httpx.ReadTimeout("Synthetic uncommitted request")
        api = self.patch(demo, "api", side_effect=[
            {"list": [], "total": 0}, timeout, {"list": [], "total": 0},
        ])

        with self.assertRaises(httpx.ReadTimeout) as caught:
            demo.ensure_read_grant(client, "unused-admin-token", "7", "9")

        self.assertIs(caught.exception, timeout)
        self.assertEqual([call.args[1] for call in api.call_args_list], ["GET", "POST", "GET"])

    def test_stop_checks_identity_and_terminates_through_one_handle(self):
        self.write_state(processes={"java": {"pid": 101, "birth": 9001}})
        handle = self.process_handle(actual_birth=9001)

        demo.stop()

        self.kernel.OpenProcess.assert_called_once()
        access, inherit, pid = self.kernel.OpenProcess.call_args.args
        self.assertEqual(access & (0x1000 | 0x100000 | 1), 0x1000 | 0x100000 | 1)
        self.assertFalse(inherit)
        self.assertEqual(pid, 101)
        self.kernel.GetProcessTimes.assert_called_once()
        self.assertEqual(self.kernel.GetProcessTimes.call_args.args[0], handle)
        self.kernel.TerminateProcess.assert_called_once_with(handle, 0)
        self.assertEqual(self.kernel.WaitForSingleObject.call_args_list, [mock.call(handle, 0), mock.call(handle, 10000)])
        self.kernel.CloseHandle.assert_called_once_with(handle)

    def test_stop_does_not_terminate_a_reused_pid(self):
        self.write_state(processes={"java": {"pid": 101, "birth": 9001}})
        handle = self.process_handle(actual_birth=9002)

        demo.stop()

        self.kernel.OpenProcess.assert_called_once()
        self.kernel.TerminateProcess.assert_not_called()
        self.kernel.CloseHandle.assert_called_once_with(handle)

    def test_stop_does_not_open_a_process_without_recorded_birth(self):
        self.write_state(processes={"java": {"pid": 101, "birth": None}})

        demo.stop()

        self.kernel.OpenProcess.assert_not_called()
        self.kernel.TerminateProcess.assert_not_called()

    def test_stop_skips_a_process_that_has_already_exited(self):
        self.write_state(processes={"java": {"pid": 101, "birth": 9001}})
        handle = self.process_handle(actual_birth=9001)
        self.kernel.WaitForSingleObject.side_effect = [0]

        demo.stop()

        self.kernel.TerminateProcess.assert_not_called()
        self.kernel.CloseHandle.assert_called_once_with(handle)

    def test_stop_reports_termination_failure_and_closes_handle(self):
        self.write_state(processes={"java": {"pid": 101, "birth": 9001}})
        handle = self.process_handle(actual_birth=9001)
        self.kernel.TerminateProcess.return_value = 0

        with self.assertRaisesRegex(RuntimeError, "Unable to stop"):
            demo.stop()

        self.kernel.CloseHandle.assert_called_once_with(handle)

    def test_stop_reports_exit_timeout_and_closes_handle(self):
        self.write_state(processes={"java": {"pid": 101, "birth": 9001}})
        handle = self.process_handle(actual_birth=9001)
        self.kernel.WaitForSingleObject.side_effect = [258, 258]

        with self.assertRaisesRegex(RuntimeError, "did not exit"):
            demo.stop()

        self.kernel.TerminateProcess.assert_called_once_with(handle, 0)
        self.kernel.CloseHandle.assert_called_once_with(handle)

    def test_read_state_accepts_only_an_isolated_demo_database(self):
        valid = self.write_state()
        self.assertEqual(demo.read_state(), valid)
        for database in ("kb_platform", "kb_demo_", "kb_demo_a-b", "kb_demo_a`;DROP DATABASE x", "other_demo_a1"):
            with self.subTest(database=database):
                self.write_state(database=database)
                with self.assertRaisesRegex(RuntimeError, "Refusing non-demo database"):
                    demo.read_state()
        self.db_connect.assert_not_called()


if __name__ == "__main__":
    unittest.main()
