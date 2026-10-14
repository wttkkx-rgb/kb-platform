# -*- coding: utf-8 -*-
"""共享的 mysql 命令行客户端 —— `tools/verify/` 下需要"看一眼库里那一行"的脚本用。

## 为什么是命令行客户端，不是驱动

这台机器上没有装 mysql-connector / PyMySQL，但 `D:/MySQL/Server/bin/mysql.exe`
一直在。验证脚本要查的东西都很小（一个时间戳、一个计数），用 `-N -B`
（不输出列名 + 制表符分隔）拿回来就是好解析的纯文本，不值得为它引一个驱动依赖。

## 用法

    import sys, os
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    from lib.sqlcli import scalar, sql, sql_ready

    if sql_ready():
        before = scalar("SELECT updated_at FROM kb_info WHERE id = %s;" % kb_id)
    else:
        skip("...", "拿不到 mysql 客户端或查询失败")

## ★ 拿不到客户端时不许 FAIL，也不许 PASS

`sql_ready()` 返回 False 时调用方必须打印 **SKIP** 并计入跳过数（`kb_crud.py`、
`kb_authorize.py` 都是这么做的，结尾会把跳过数写出来）。理由：这类断言验的是
**MySQL 特有行为**（`ON UPDATE CURRENT_TIMESTAMP`、`utf8mb4_0900_ai_ci` 排序规则），
换台没装客户端的机器并不代表代码有问题 —— 但也绝不能算通过，否则"全绿"两个字的含义
就被稀释了。所以两条路都不走，走 SKIP。

## 环境变量

    KB_MYSQL     mysql.exe 路径（默认 D:/MySQL/Server/bin/mysql.exe）
    KB_DB        库名（默认 kb_platform）
    KB_DB_USER   账号（默认 root）
    KB_DB_PASS   密码（默认 1234）

## 一个容易踩的坑

命令行上出现的**中文值**必须配 `--default-character-set=utf8mb4`，否则客户端拿
GBK 去讲，直接撞 collation 不匹配（`Illegal mix of collations`）。所以下面这条
命令里那个参数不是可选项。
"""
import os
import subprocess

MYSQL = os.environ.get("KB_MYSQL", "D:/MySQL/Server/bin/mysql.exe")
DB = os.environ.get("KB_DB", "kb_platform")
DB_USER = os.environ.get("KB_DB_USER", "root")
DB_PASS = os.environ.get("KB_DB_PASS", "1234")

# 只探一次：进程内缓存，避免每个调用点都去起一个 mysql.exe
_ready = None


def sql(statements, as_lines=True):
    """跑一段 SQL。失败返回 None（**不抛异常**，让调用方自己决定是 SKIP 还是 FAIL）。

    as_lines=False 时返回原始字符串，用于看错误之外的完整输出。
    """
    try:
        r = subprocess.run(
            [MYSQL, "-u" + DB_USER, "-p" + DB_PASS, "--default-character-set=utf8mb4",
             "-N", "-B", DB, "-e", statements],
            capture_output=True)
    except Exception:  # noqa: BLE001  （没装客户端 / 路径不对，一律当"用不了"）
        return None
    if r.returncode != 0:
        # 把 mysql 自己的报错打出来 —— 否则"查不到"和"SQL 写错"看起来一模一样
        print("   [mysql] %s" % r.stderr.decode("utf-8", "replace").strip()[:200])
        return None
    out = r.stdout.decode("utf-8", "replace")
    return [l for l in out.splitlines() if l.strip()] if as_lines else out


def scalar(statement):
    """取第一行第一列。查不到 / 客户端不可用都返回 None。"""
    lines = sql(statement)
    if not lines:
        return None
    return lines[0].split("\t")[0]


def sql_ready():
    """mysql 客户端可用且真能连上库（不是只看文件在不在）。"""
    global _ready
    if _ready is None:
        if not os.path.exists(MYSQL):
            _ready = False
        else:
            _ready = sql("SELECT 1;") is not None
    return _ready
