import json
from pathlib import Path
import socket
import sys

BASE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BASE))
from run import evaluate, markdown


def test_runner_is_offline_ignores_live_settings_and_is_reproducible(tmp_path, monkeypatch):
    sentinel = tmp_path / "live-data" / "kb.sqlite3"
    sentinel.parent.mkdir()
    sentinel.write_bytes(b"Do not open or change this live database")
    monkeypatch.setenv("KB_AI_DATA_DIR", str(sentinel.parent))
    monkeypatch.setenv("KB_AI_EMBEDDING_PROVIDER", "openai")
    monkeypatch.setenv("KB_AI_LLM_PROVIDER", "openai")
    monkeypatch.setenv("KB_AI_INTERNAL_TOKEN", "invalid")

    def no_network(*args, **kwargs):
        raise AssertionError("Offline evaluation attempted a network connection")

    monkeypatch.setattr(socket.socket, "connect", no_network)
    monkeypatch.setattr(socket.socket, "connect_ex", no_network)
    monkeypatch.setattr(socket, "create_connection", no_network)
    first = evaluate(repeats=1)
    second = evaluate(repeats=1)
    assert sentinel.read_bytes() == b"Do not open or change this live database"
    assert list(sentinel.parent.iterdir()) == [sentinel]
    assert first["config"]["embedding"] == first["config"]["llm"] == "none"
    assert first["summary"]["case_count"] == 28
    assert first["summary"]["answerable_count"] == 20
    assert first["summary"]["latency_ms"]["sample_count"] == 28
    assert first["summary"]["scope_violation_cases"] == 0
    assert first["summary"]["metrics"] == second["summary"]["metrics"]
    for left, right in zip(first["cases"], second["cases"]):
        assert left["hits"] == right["hits"]
        assert left["scores"] == right["scores"]
    assert "临时 SQLite" in markdown(first)
    json.dumps(first, ensure_ascii=False)  # Report includes no non-serializable runtime objects.
