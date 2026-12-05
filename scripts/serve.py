"""Launch the workbench, auto-selecting a free port starting at 8765."""
from __future__ import annotations

import socket
import sys
from pathlib import Path

import uvicorn

BASE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BASE))


def free_port(start: int = 8765, tries: int = 40) -> int:
    for p in range(start, start + tries):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            try:
                s.bind(("127.0.0.1", p))
            except OSError:
                continue
        return p
    raise SystemExit(f"no free port in {start}..{start + tries}")


def main() -> None:
    want = int(sys.argv[1]) if len(sys.argv) > 1 else 8765
    port = free_port(want)
    if port != want:
        print(f"[serve] port {want} busy -> using {port}", flush=True)
    print(f"[serve] workbench: http://127.0.0.1:{port}", flush=True)
    uvicorn.run("app.main:app", host="127.0.0.1", port=port, log_level="info", reload=False)


if __name__ == "__main__":
    main()
