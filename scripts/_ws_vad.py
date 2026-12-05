import asyncio, json, sys
import numpy as np, websockets
async def main():
    seen=[]
    async with websockets.connect("ws://127.0.0.1:8799/ws/transcribe", max_size=None) as ws:
        async def rd():
            async for m in ws:
                if isinstance(m,bytes): continue
                d=json.loads(m); t=d.get("type")
                if t!="status": seen.append(f"{t}: {json.dumps(d,ensure_ascii=False)[:200]}")
        tk=asyncio.create_task(rd()); await asyncio.sleep(0.4)
        rng=np.random.default_rng(0); sr=16000; ch=1600
        for i in range(20):   # 2s noise @0.35
            await ws.send((rng.standard_normal(ch).astype(np.float32)*0.35*32767).astype(np.int16).tobytes()); await asyncio.sleep(0.1)
        for i in range(12):   # 1.2s silence
            await ws.send(np.zeros(ch,dtype=np.int16).tobytes()); await asyncio.sleep(0.1)
        await ws.send(json.dumps({"type":"flush"})); await asyncio.sleep(5); tk.cancel()
    for s in seen: print(" ",s)
asyncio.run(main())
