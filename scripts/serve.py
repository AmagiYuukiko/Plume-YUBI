"""Launch the workbench, defaulting to loopback 127.0.0.1.

Usage:
  python scripts/serve.py [port] [--host HOST]
  YUBI_WEB_HOST=0.0.0.0 YUBI_WEB_TOKEN=secret python scripts/serve.py

Binding a non-loopback address (e.g. 0.0.0.0) requires the ``YUBI_WEB_TOKEN``
environment variable; otherwise startup is refused. Sensitive API endpoints
then require ``Authorization: Bearer <token>`` or ``X-Yubi-Token``.
"""
from __future__ import annotations

import argparse
import ipaddress
import os
import socket
import sys
from pathlib import Path

BASE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BASE))


def is_loopback_host(host: str) -> bool:
    h = (host or "").strip().strip("[]").lower()
    if h in ("", "localhost"):
        return True
    try:
        return ipaddress.ip_address(h).is_loopback
    except ValueError:
        return False


def free_port(start: int = 8765, tries: int = 40, host: str = "127.0.0.1") -> int:
    bind_host = host.strip("[]") or "127.0.0.1"
    for p in range(start, start + tries):
        family = socket.AF_INET6 if ":" in bind_host else socket.AF_INET
        with socket.socket(family, socket.SOCK_STREAM) as s:
            try:
                s.bind((bind_host, p))
            except OSError:
                continue
        return p
    raise SystemExit(f"no free port in {start}..{start + tries}")


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Launch the Plume workbench server")
    parser.add_argument("port", nargs="?", type=int, default=None, help="preferred port (default: 8765 / YUBI_WEB_PORT)")
    parser.add_argument(
        "--host",
        default=os.environ.get("YUBI_WEB_HOST", "127.0.0.1"),
        help="bind address (default: 127.0.0.1; env YUBI_WEB_HOST)",
    )
    return parser.parse_args(argv)


def main() -> None:
    args = parse_args()
    host = str(args.host or "127.0.0.1").strip() or "127.0.0.1"
    want = args.port
    if want is None:
        env_port = os.environ.get("YUBI_WEB_PORT", "").strip()
        want = int(env_port) if env_port.isdigit() else 8765
    token = os.environ.get("YUBI_WEB_TOKEN", "").strip()
    loopback = is_loopback_host(host)
    if not loopback and not token:
        raise SystemExit(
            f"[serve] 拒绝绑定非回环地址 {host!r}：请设置环境变量 YUBI_WEB_TOKEN 后重试，"
            "或使用默认的 127.0.0.1。"
        )
    port = free_port(want, host=host)
    if port != want:
        print(f"[serve] port {want} busy -> using {port}", flush=True)
    os.environ["YUBI_WEB_HOST"] = host
    if token:
        os.environ["YUBI_WEB_TOKEN"] = token
    display = host if loopback else f"{host} (非回环，已启用 token 校验)"
    print(f"[serve] workbench: http://{host}:{port}  [{display}]", flush=True)
    import uvicorn
    uvicorn.run("app.main:app", host=host, port=port, log_level="info", reload=False)


if __name__ == "__main__":
    main()
