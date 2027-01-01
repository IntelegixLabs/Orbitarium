#!/usr/bin/env python3
"""Adds a spoken voiceover to dist/Orbitarium_Explainer.mp4 using macOS `say`.

Run on your Mac (outside any sandbox):   python3 tools/video/add_voiceover.py [--voice Samantha]
Output: dist/Orbitarium_Explainer_voiced.mp4 (music is ducked under the voice).
"""
import argparse
import json
import os
import subprocess
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
DIST = os.path.join(ROOT, "dist")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--voice", default="Samantha")
    ap.add_argument("--rate", default="172", help="words per minute")
    args = ap.parse_args()
    lines = json.load(open(os.path.join(DIST, "narration.json")))
    tmp = tempfile.mkdtemp(prefix="orbitarium_vo_")
    inputs, filters = [], []
    for i, ln in enumerate(lines):
        seg = os.path.join(tmp, f"vo{i:02d}.aiff")
        subprocess.run(["say", "-v", args.voice, "-r", args.rate, "-o", seg, ln["text"]], check=True)
        if os.path.getsize(seg) < 8192:
            raise SystemExit("`say` produced no audio. Run this script outside a sandboxed shell.")
        inputs += ["-i", seg]
        ms = int(ln["start"] * 1000)
        filters.append(f"[{i + 1}:a]aformat=sample_rates=44100:channel_layouts=stereo,adelay={ms}|{ms}[v{i}]")
    n = len(lines)
    vo = "".join(f"[v{i}]" for i in range(n))
    filters.append(f"{vo}amix=inputs={n}:normalize=0,volume=1.6[vo]")
    filters.append("[vo]asplit=2[vo1][vo2]")
    filters.append("[0:a][vo1]sidechaincompress=threshold=0.03:ratio=6:attack=20:release=400[duck]")
    filters.append("[duck][vo2]amix=inputs=2:normalize=0,alimiter=limit=0.95[aout]")
    out = os.path.join(DIST, "Orbitarium_Explainer_voiced.mp4")
    cmd = ["ffmpeg", "-y", "-loglevel", "error", "-i", os.path.join(DIST, "Orbitarium_Explainer.mp4"), *inputs,
           "-filter_complex", ";".join(filters), "-map", "0:v", "-map", "[aout]", "-c:v", "copy", "-c:a", "aac", "-b:a", "192k", out]
    subprocess.run(cmd, check=True)
    print("Wrote", out)


if __name__ == "__main__":
    main()
