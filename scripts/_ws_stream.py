"""Stream samples/french_demo.wav into the WebSocket at 1x to exercise the full pipeline."""
from __future__ import annotations

import asyncio
import json
import sys
import time
import wave
from pathlib import Path

import websockets

WAV = Path(__file__).resolve().parents[1] / "samples" / "french_demo.wav"


async def main(port: int, speed: float = 1.0, threads: int | None = None) -> None:
    with wave.open(str(WAV), "rb") as w:
        sr = w.getframerate()
        raw = w.readframes(w.getnframes())
    dur = len(raw) / 2 / sr
    print(f"[ws] {WAV.name}: {dur:.2f}s @ {sr}Hz -> ws://127.0.0.1:{port}")

    t0 = time.time()
    async with websockets.connect(f"ws://127.0.0.1:{port}/ws/transcribe", max_size=None) as ws:
        async def reader():
            async for m in ws:
                if isinstance(m, bytes):
                    continue
                d = json.loads(m)
                t = d.get("type")
                if t == "status":
                    continue
                if t == "ready":
                    print(f"  ready loaded={d.get('model_loaded')} threads={d.get('num_threads')}")
                    if threads:
                        await ws.send(json.dumps({"type": "config", "num_threads": threads}))
                    continue
                if t == "partial":
                    print(f"  [partial {d['audio_sec']:.2f}s {d['ms']}ms rtf={d['rtf']:.2f}] {d['text']}")
                elif t == "final":
                    print(f"  [FINAL {d['dur']:.2f}s {d['ms']}ms rtf={d['rtf']:.2f}] {d['text']}")
                elif t == "vad":
                    print(f"  [vad speaking={d['speaking']} t={time.time()-t0:.1f}s]")
                else:
                    print(f"  [{t}] {json.dumps(d, ensure_ascii=False)[:200]}")

        task = asyncio.create_task(reader())
        await asyncio.sleep(0.4)
        chunk = int(sr * 0.1) * 2
        step = 0.1 / speed
        for i in range(0, len(raw), chunk):
            await ws.send(raw[i : i + chunk])
            await asyncio.sleep(step)
        await asyncio.sleep(1.0)
        await ws.send(json.dumps({"type": "flush"}))
        await asyncio.sleep(4)
        task.cancel()
    print(f"[ws] done in {time.time()-t0:.1f}s")


if __name__ == "__main__":
    asyncio.run(main(int(sys.argv[1]) if len(sys.argv) > 1 else 8799,
                     float(sys.argv[2]) if len(sys.argv) > 2 else 1.0,
                     int(sys.argv[3]) if len(sys.argv) > 3 else None))
