"""Real SQLite connection lifetime and transaction regressions."""
import sqlite3

import pytest

from app.store import db


def assert_closed(connection):
    with pytest.raises(sqlite3.ProgrammingError, match="closed"):
        connection.execute("SELECT 1")


def test_success_commits_closes_and_retains_readable_rows(tmp_path):
    path = tmp_path / "success.sqlite3"
    with db.connect(path) as connection:
        connection.execute("CREATE TABLE sample (value TEXT)")
        connection.execute("INSERT INTO sample VALUES ('committed')")
        row = connection.execute("SELECT value FROM sample").fetchone()
    assert_closed(connection)
    assert row["value"] == "committed"
    with db.connect(path) as check:
        assert check.execute("SELECT value FROM sample").fetchone()["value"] == "committed"
    # Both connection objects remain strongly referenced: no GC can hide a leak.
    assert_closed(check)
    path.unlink()


def test_body_error_rolls_back_and_closes(tmp_path):
    path = tmp_path / "rollback.sqlite3"
    with db.connect(path) as setup:
        setup.execute("CREATE TABLE sample (value TEXT)")
    with pytest.raises(RuntimeError, match="abort"):
        with db.connect(path) as connection:
            connection.execute("INSERT INTO sample VALUES ('must rollback')")
            raise RuntimeError("abort")
    assert_closed(connection)
    with db.connect(path) as check:
        assert check.execute("SELECT COUNT(*) FROM sample").fetchone()[0] == 0


def test_pragma_failure_closes_connection_before_yield(tmp_path, monkeypatch):
    actual_connect = sqlite3.connect
    created = []

    class FailPragma(sqlite3.Connection):
        def execute(self, sql, *args, **kwargs):
            if sql == "PRAGMA synchronous=NORMAL":
                raise sqlite3.OperationalError("simulated pragma failure")
            return super().execute(sql, *args, **kwargs)

    def connect(*args, **kwargs):
        connection = actual_connect(*args, factory=FailPragma, **kwargs)
        created.append(connection)
        return connection

    monkeypatch.setattr(db.sqlite3, "connect", connect)
    with pytest.raises(sqlite3.OperationalError, match="simulated pragma failure"):
        with db.connect(tmp_path / "setup-failure.sqlite3"):
            pytest.fail("Initialization failed but context body was entered")
    assert len(created) == 1
    assert_closed(created[0])


def test_commit_error_rolls_back_and_closes(tmp_path):
    path = tmp_path / "commit-failure.sqlite3"
    with db.connect(path) as setup:
        setup.execute("PRAGMA foreign_keys=ON")
        setup.execute("CREATE TABLE parent (id INTEGER PRIMARY KEY)")
        setup.execute("CREATE TABLE child (parent_id INTEGER REFERENCES parent(id) DEFERRABLE INITIALLY DEFERRED)")
    with pytest.raises(sqlite3.IntegrityError):
        with db.connect(path) as connection:
            connection.execute("PRAGMA foreign_keys=ON")
            connection.execute("INSERT INTO child VALUES (999)")
    assert_closed(connection)
    with db.connect(path) as check:
        assert check.execute("SELECT COUNT(*) FROM child").fetchone()[0] == 0
