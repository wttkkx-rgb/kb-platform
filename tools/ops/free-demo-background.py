"""Log the detached demo controller without inheriting a terminal's handles."""
from pathlib import Path
import contextlib
import runpy
import sys

repo = Path(__file__).resolve().parents[2]
log_path = repo / ".data/free-demo/logs/controller.log"
with log_path.open("a", encoding="utf-8", buffering=1) as log:
    with contextlib.redirect_stdout(log), contextlib.redirect_stderr(log):
        sys.argv = [str(Path(__file__).with_name("free-demo.py")), "resume"]
        runpy.run_path(sys.argv[0], run_name="__main__")
