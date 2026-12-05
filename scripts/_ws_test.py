"""Quick WebSocket plumbing test (no model required): handshake, config, PCM feed, flush."""
from __future__ import annotations

import asyncio
import json
import sys
import time

import numpy as np
import websockets


async def main(port: int = 8799, seconds: float = 3.0) -> None:
    uri = f"ws://127.0.0.1:{port}/ws/transcribe"
    seen: list[str] = []
    async with websockets.connect(uri, max_size=None) as ws:
        async def reader():
            try:
                async for msg in ws:
                    if isinstance(msg, bytes):
                        continue
                    d = json.loads(msg)
                    t = d.get("type")
                    if t not in ("status",):
                        seen.append(f"{t}: {json.dumps(d, ensure_ascii=False)[:180]}")
                    if t == "ready":
                        await ws.send(json.dumps({"type": "config", "num_threads": 4, "preview_interval_ms": 300}))
            except Exception as e:  # noqa: BLE001
                seen.append(f"reader-exit {type(e).__name__}: {e}")

        task = asyncio.create_task(reader())
        await asyncio.sleep(0.5)
        sr = 16000
        chunk = int(sr * 0.1)
        # speech-ish tone burst so VAD has something to chew on
        t = np.arange(chunk, dtype=np.float32)
        for i in range(int(seconds / 0.1)):
            phase = np.sin(2 * np.pi * 180 * (t + i * chunk) / sr) * 0.25
            pcm = (phase * 32767).astype(np.int16)
            await ws.send(pcm.tobytes())
            await asyncio.sleep(0.1)
        await ws.send(json.dumps({"type": "flush"}))
        await asyncio.sleep(6)
        task.cancel()

    print(f"[ws] {len(seen)} events")
    for s in seen[:40]:
        print("  " + s)


if __name__ == "__main__":
    asyncio.run(main(int(sys.argv[1]) if len(sys.argv) > 1 else 8799))
