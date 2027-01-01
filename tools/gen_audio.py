#!/usr/bin/env python3
"""Synthesises Orbitarium's sound effects as 16-bit mono WAVs (no external assets or deps).

Usage: python3 tools/gen_audio.py [out_dir]   (default: app/src/main/assets/audio)
"""
import math
import os
import random
import struct
import sys
import wave

SR = 44100
random.seed(7)


def env(t, dur, attack=0.01, release=None):
    release = dur * 0.6 if release is None else release
    a = min(1.0, t / attack) if attack > 0 else 1.0
    r = min(1.0, max(0.0, (dur - t) / release)) if release > 0 else 1.0
    return a * r


def write(path, samples):
    peak = max(1e-9, max(abs(s) for s in samples))
    gain = 0.89 / peak
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SR)
        w.writeframes(b"".join(struct.pack("<h", int(max(-1, min(1, s * gain)) * 32767)) for s in samples))


def sweep(dur, f0, f1, shape="sine", attack=0.005, release=None, vibrato=0.0):
    out, ph = [], 0.0
    n = int(SR * dur)
    for i in range(n):
        t = i / SR
        k = t / dur
        f = f0 * (f1 / f0) ** k
        f *= 1 + vibrato * math.sin(2 * math.pi * 6 * t)
        ph += 2 * math.pi * f / SR
        if shape == "sine":
            v = math.sin(ph)
        else:  # soft triangle-ish
            v = (2 / math.pi) * math.asin(math.sin(ph))
        out.append(v * env(t, dur, attack, release))
    return out


def noise(dur, lp=0.1, attack=0.002, release=None):
    out, y = [], 0.0
    for i in range(int(SR * dur)):
        t = i / SR
        y += lp * (random.uniform(-1, 1) - y)
        out.append(y * env(t, dur, attack, release))
    return out


def mix(*tracks):
    n = max(len(t) for t in tracks)
    return [sum(t[i] if i < len(t) else 0.0 for t in tracks) for i in range(n)]


def chime(freqs, dur, spacing=0.0):
    tracks = []
    for j, f in enumerate(freqs):
        pad = [0.0] * int(SR * spacing * j)
        tone = [
            (math.sin(2 * math.pi * f * i / SR) + 0.3 * math.sin(4 * math.pi * f * i / SR))
            * math.exp(-3.2 * i / SR / dur * 2)
            * min(1.0, i / (0.004 * SR))
            for i in range(int(SR * dur))
        ]
        tracks.append(pad + tone)
    return mix(*tracks)


def ambient(dur=8.0):
    """Seamless loop: every partial completes an integer number of cycles over `dur`."""
    n = int(SR * dur)
    partials = [(55.0, 1.0), (82.5, 0.55), (110.0, 0.35), (165.0, 0.18), (220.0, 0.08)]
    out = []
    for i in range(n):
        t = i / SR
        v = 0.0
        for f, a in partials:
            fq = round(f * dur) / dur
            lfo = 0.6 + 0.4 * math.sin(2 * math.pi * (round(dur / 4) / dur) * t + f)
            v += a * lfo * math.sin(2 * math.pi * fq * t)
        out.append(v)
    return out


def main():
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    out_dir = sys.argv[1] if len(sys.argv) > 1 else os.path.join(root, "app", "src", "main", "assets", "audio")
    os.makedirs(out_dir, exist_ok=True)
    sounds = {
        "spawn": sweep(0.35, 320, 880, vibrato=0.01),
        "launch": mix(sweep(0.45, 900, 160, "tri"), [0.35 * s for s in noise(0.3, 0.25)]),
        "impact": mix(noise(0.6, 0.06, release=0.55), sweep(0.5, 120, 45)),
        "absorb": sweep(1.1, 420, 38, vibrato=0.05, release=0.9),
        "escape": sweep(0.8, 520, 1600, attack=0.05, release=0.7),
        "success": chime([523.25, 659.25, 783.99, 1046.5], 0.9, spacing=0.11),
        "select": chime([1318.5], 0.12),
        "ambient": ambient(),
    }
    for name, data in sounds.items():
        path = os.path.join(out_dir, name + ".wav")
        write(path, data)
        print(f"{path}  {len(data) / SR:.2f}s")


if __name__ == "__main__":
    main()
