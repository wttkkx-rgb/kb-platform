"""生成部署所需的私有环境文件，不读取本机开发配置。"""

import argparse
import base64
import os
from pathlib import Path
import secrets
import sys


class PrivateArgumentParser(argparse.ArgumentParser):
    def error(self, message):
        # argparse 默认会复述非法参数值，统一提示以避免将误传的密钥写进日志。
        self.exit(2, "Invalid arguments; use --help for usage.\n")


def create_environment(output: Path) -> Path:
    """独占创建文件；已有普通文件、目录或符号链接均不会被覆盖。"""
    values = {
        "KB_BIND_ADDRESS": "127.0.0.1",
        "KB_HTTP_PORT": "18080",
        "MYSQL_ROOT_PASSWORD": secrets.token_hex(32),
        "MYSQL_PASSWORD": secrets.token_hex(32),
        "KB_JWT_SECRET": secrets.token_hex(32),
        "KB_INTERNAL_TOKEN": secrets.token_hex(32),
        "KB_AI_CRYPTO_KEY": base64.b64encode(secrets.token_bytes(32)).decode("ascii"),
        "KB_AI_EMBEDDING_PROVIDER": "none",
        "KB_AI_EMBEDDING_MODEL": "",
        "KB_AI_EMBEDDING_BASE_URL": "",
        "KB_AI_EMBEDDING_API_KEY": "",
        "KB_AI_LLM_PROVIDER": "none",
        "KB_AI_LLM_MODEL": "",
        "KB_AI_LLM_BASE_URL": "",
        "KB_AI_LLM_API_KEY": "",
    }
    contents = "".join(f"{key}={value}\n" for key, value in values.items())
    # 不使用 resolve()：它会跟随已有的悬空符号链接并意外创建链接目标。
    output = output.absolute()
    # POSIX 创建权限为 0600（umask 只会进一步收紧）；Windows 以所在目录 ACL 为准。
    descriptor = os.open(output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(contents)
    return output


def main(argv: list[str] | None = None) -> int:
    parser = PrivateArgumentParser(description="Create a private deployment environment file.")
    parser.add_argument(
        "--output", type=Path, default=Path(__file__).absolute().with_name(".env"),
        help="Output path (default: .env next to this script); existing paths are never overwritten.",
    )
    args = parser.parse_args(argv)
    try:
        output = create_environment(args.output)
    except FileExistsError:
        print("Output already exists; refusing to overwrite.", file=sys.stderr)
        return 1
    except (OSError, ValueError):
        # 不打印异常正文，避免将路径之外的私密上下文带入日志。
        print("Unable to create the environment file.", file=sys.stderr)
        return 1
    print(output)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
