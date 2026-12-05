"""Generate samples/french_terms.wav — a French sentence packed with hard proper nouns.

    .\\.venv\\Scripts\\python.exe scripts/make_terms_wav.py

edge-tts (fr-FR-HenriNeural) -> mp3 -> ffmpeg -> 16 kHz mono pcm_s16le wav.
The terms are deliberately unusual so a hotword / context prompt can show a
measurable difference: Sherpa-ONNX, Qualcomm Snapdragon, pharmacovigilance,
Clermont-Ferrand, effet indésirable, AMM.
"""
from __future__ import annotations

import asyncio
import subprocess
import sys
from pathlib import Path

import edge_tts
import imageio_ffmpeg

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "samples" / "french_terms.wav"
MP3 = ROOT / "samples" / "_terms.mp3"

TEXT = (
    "Bonjour à toutes et à tous. Cette réunion de pharmacovigilance se tient à Clermont-Ferrand. "
    "Nous évaluons Sherpa-ONNX sur un Qualcomm Snapdragon huit Elite, avec un pipeline entièrement local. "
    "Nous parlerons aussi de l'effet indésirable rare et du dossier d'AMM déposé en mars."
)
VOICE = "fr-FR-HenriNeural"


async def synth() -> None:
    comm = edge_tts.Communicate(TEXT, VOICE, rate="-6%")
    await comm.save(str(MP3))


def main() -> int:
    asyncio.run(synth())
    ff = imageio_ffmpeg.get_ffmpeg_exe()
    cmd = [ff, "-y", "-i", str(MP3), "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", str(OUT)]
    subprocess.run(cmd, check=True, capture_output=True)
    MP3.unlink(missing_ok=True)
    import wave

    with wave.open(str(OUT)) as w:
        dur = w.getnframes() / w.getframerate()
    print(f"wrote {OUT}  {dur:.2f}s  {OUT.stat().st_size} bytes")
    print("text:", TEXT)
    return 0


if __name__ == "__main__":
    sys.exit(main())
