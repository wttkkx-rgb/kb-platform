"""初始化脚本的安全行为测试；所有生成文件均位于临时目录。"""

import base64
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("init_env.py")
HEX_SECRETS = (
    "MYSQL_ROOT_PASSWORD",
    "MYSQL_PASSWORD",
    "KB_JWT_SECRET",
    "KB_INTERNAL_TOKEN",
)
SECRET_KEYS = (*HEX_SECRETS, "KB_AI_CRYPTO_KEY")
DEFAULTS = {
    "KB_BIND_ADDRESS": "127.0.0.1",
    "KB_HTTP_PORT": "18080",
    "KB_AI_EMBEDDING_PROVIDER": "none",
    "KB_AI_EMBEDDING_MODEL": "",
    "KB_AI_EMBEDDING_BASE_URL": "",
    "KB_AI_EMBEDDING_API_KEY": "",
    "KB_AI_LLM_PROVIDER": "none",
    "KB_AI_LLM_MODEL": "",
    "KB_AI_LLM_BASE_URL": "",
    "KB_AI_LLM_API_KEY": "",
}


class InitEnvCliTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        self.output = self.root / ".env"

    def run_cli(self, output=None, script=SCRIPT, arguments=None):
        command = [sys.executable, "-B", str(script)]
        command.extend(arguments if arguments is not None else ["--output", str(output or self.output)])
        return subprocess.run(
            command, cwd=self.root, capture_output=True,
            text=True, encoding="utf-8", timeout=15,
        )

    def read_environment(self, output=None):
        lines = (output or self.output).read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(lines), len(SECRET_KEYS) + len(DEFAULTS))
        return dict(line.split("=", 1) for line in lines)

    def test_generates_complete_environment_with_safe_defaults(self):
        result = self.run_cli()
        self.assertEqual(result.returncode, 0, result.stderr)
        values = self.read_environment()
        self.assertEqual(set(values), set(SECRET_KEYS) | set(DEFAULTS))
        for key, value in DEFAULTS.items():
            with self.subTest(key=key):
                self.assertEqual(values[key], value)
        for key in HEX_SECRETS:
            with self.subTest(key=key):
                self.assertRegex(values[key], r"\A[0-9a-f]{64}\Z")
        aes_key = base64.b64decode(values["KB_AI_CRYPTO_KEY"], validate=True)
        self.assertEqual(len(aes_key), 32)

    def test_separate_files_receive_different_secrets(self):
        second = self.root / "second.env"
        for output in (self.output, second):
            result = self.run_cli(output=output)
            self.assertEqual(result.returncode, 0, result.stderr)
        first_values = self.read_environment()
        second_values = self.read_environment(second)
        for key in SECRET_KEYS:
            with self.subTest(key=key):
                self.assertNotEqual(first_values[key], second_values[key])

    def test_success_output_contains_only_path(self):
        result = self.run_cli()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), str(self.output.absolute()))
        self.assertEqual(result.stderr, "")
        values = self.read_environment()
        for key in SECRET_KEYS:
            with self.subTest(key=key):
                self.assertNotIn(values[key], result.stdout + result.stderr)

    def test_existing_file_is_preserved_without_echoing_its_content(self):
        original = b"MYSQL_PASSWORD=private-existing-value\n"
        self.output.write_bytes(original)
        result = self.run_cli()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.output.read_bytes(), original)
        self.assertEqual(result.stdout, "")
        self.assertNotIn("private-existing-value", result.stderr)
        self.assertNotIn("Traceback", result.stderr)

    def test_concurrent_creators_allow_exactly_one_writer(self):
        command = [sys.executable, "-B", str(SCRIPT), "--output", str(self.output)]
        processes = [
            subprocess.Popen(command, cwd=self.root, stdout=subprocess.PIPE,
                             stderr=subprocess.PIPE, text=True, encoding="utf-8")
            for _ in range(8)
        ]
        try:
            results = [(process.communicate(timeout=15), process.returncode) for process in processes]
        finally:
            for process in processes:
                if process.poll() is None:
                    process.kill()
                    process.communicate()
        self.assertEqual(sum(code == 0 for _, code in results), 1)
        values = self.read_environment()
        for (stdout, stderr), code in results:
            if code != 0:
                self.assertEqual(stdout, "")
                self.assertNotIn("Traceback", stderr)
            for key in SECRET_KEYS:
                self.assertNotIn(values[key], stdout + stderr)

    def test_symbolic_links_are_rejected_including_dangling_links(self):
        target = self.root / "target.env"
        for dangling in (False, True):
            with self.subTest(dangling=dangling):
                if not dangling:
                    target.write_bytes(b"preserve-target\n")
                try:
                    self.output.symlink_to(target)
                except (OSError, NotImplementedError) as error:
                    self.skipTest(f"Symbolic links unavailable: {type(error).__name__}")
                result = self.run_cli()
                self.assertNotEqual(result.returncode, 0)
                self.assertTrue(self.output.is_symlink())
                if dangling:
                    self.assertFalse(target.exists())
                else:
                    self.assertEqual(target.read_bytes(), b"preserve-target\n")
                    target.unlink()
                self.output.unlink()

    def test_missing_parent_fails_without_traceback(self):
        result = self.run_cli(output=self.root / "missing" / ".env")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, "")
        self.assertNotIn("Traceback", result.stderr)
        self.assertFalse((self.root / "missing").exists())

    def test_invalid_arguments_do_not_echo_potentially_sensitive_values(self):
        result = self.run_cli(arguments=["--unsupported", "private-argument-value"])
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, "")
        self.assertNotIn("private-argument-value", result.stderr)
        self.assertNotIn("Traceback", result.stderr)
        self.assertFalse(self.output.exists())

    def test_default_path_is_next_to_script_regardless_of_working_directory(self):
        deployment = self.root / "deploy"
        deployment.mkdir()
        copied_script = deployment / "init_env.py"
        shutil.copyfile(SCRIPT, copied_script)
        result = self.run_cli(script=copied_script, arguments=[])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((deployment / ".env").is_file())
        self.assertFalse(self.output.exists())

    def test_import_has_no_output_or_filesystem_side_effects(self):
        copied_script = self.root / "init_env.py"
        shutil.copyfile(SCRIPT, copied_script)
        code = (
            "import importlib.util, sys; "
            "sys.argv = ['init_env.py', '--output', '.env']; "
            "spec = importlib.util.spec_from_file_location('init_env', 'init_env.py'); "
            "spec.loader.exec_module(importlib.util.module_from_spec(spec))"
        )
        before = set(self.root.iterdir())
        result = subprocess.run(
            [sys.executable, "-B", "-c", code], cwd=self.root,
            capture_output=True, text=True, encoding="utf-8", timeout=15,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout + result.stderr, "")
        self.assertEqual(set(self.root.iterdir()), before)

    @unittest.skipUnless(os.name == "posix", "Windows permissions depend on directory ACLs")
    def test_posix_file_permissions_are_private_at_creation(self):
        result = self.run_cli()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(stat.S_IMODE(self.output.stat().st_mode), 0o600)


if __name__ == "__main__":
    unittest.main()
