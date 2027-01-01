#!/usr/bin/env python3
"""Offline neural narration for the explainer video (Kokoro-82M via ONNX; nothing leaves the machine).

Called by explainer.py with the interpreter of a venv that has `kokoro-onnx` + `soundfile`:

    python tts_kokoro.py lines.json out_dir [--voice af_heart]

lines.json = [{"text": str, "slot": seconds available before the next line}, ...]
Writes out_dir/NN.wav (24 kHz mono) and out_dir/manifest.json with each clip's duration.
Lines longer than their slot are re-spoken up to 20% faster. Clips are cached by text/voice/slot.
"""
import hashlib
import json
import os
import sys

import soundfile as sf
from kokoro_onnx import Kokoro

MODEL_DIR = os.environ.get("KOKORO_DIR", os.path.expanduser("~/.cache/kokoro"))


def main():
    src, out = sys.argv[1], sys.argv[2]
    voice = sys.argv[sys.argv.index("--voice") + 1] if "--voice" in sys.argv else "af_heart"
    lines = json.load(open(src))
    os.makedirs(out, exist_ok=True)
    k = Kokoro(os.path.join(MODEL_DIR, "kokoro-v1.0.onnx"), os.path.join(MODEL_DIR, "voices-v1.0.bin"))
    manifest = []
    for i, ln in enumerate(lines):
        key = hashlib.sha1(f"{voice}|{ln['text']}|{ln['slot']:.2f}".encode()).hexdigest()[:12]
        path = os.path.join(out, f"{i:02d}_{key}.wav")
        if not os.path.exists(path):
            speed = 1.0
            audio, sr = k.create(ln["text"], voice=voice, speed=speed, lang="en-us")
            room = ln["slot"] - 0.3
            if len(audio) / sr > room:
                speed = min(1.2, (len(audio) / sr) / room)
                audio, sr = k.create(ln["text"], voice=voice, speed=speed, lang="en-us")
            sf.write(path, audio, sr)
        info = sf.info(path)
        manifest.append({"file": path, "duration": info.frames / info.samplerate, "rate": info.samplerate})
        print(f"  voice {i:2d}: {manifest[-1]['duration']:.1f}s / slot {ln['slot']:.1f}s", flush=True)
    json.dump(manifest, open(os.path.join(out, "manifest.json"), "w"), indent=1)


if __name__ == "__main__":
    main()
