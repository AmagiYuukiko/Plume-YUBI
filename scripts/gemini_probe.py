r"""Real Gemini endpoint connectivity probe (no key needed: 400/403 still proves reachability)."""
from __future__ import annotations

import json
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app import translate as g  # noqa: E402


def main() -> int:
    os.environ.pop("GEMINI_API_BASE", None)
    key, src = g.resolve_key()
    print(f"key: {'present via ' + src if key else 'absent'}")
    proxy, psrc = g.resolve_proxy("")
    print(f"proxy: {proxy or '(direct)'}  source={psrc}")
    print(f"api_base: {g.api_root()}")
    r = g.test_connection(model="gemini-2.5-flash", proxy_url="")
    print(json.dumps(r, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
