#!/usr/bin/env python3
"""Renders Orbitarium's 3D explainer video.

Driven by a port of the app's N-body physics (same integrator, softening, merge rules and mission
setups). The table, planets and rings are path-traced with Mitsuba 3 (pathtrace.py); a numpy +
Pillow layer adds the room/space backdrops, stars, glows, trails and perspective-warped UI panels.
Audio = the app's own synthesised sound effects + a generated ambient score.
Requires: python3, numpy, Pillow, ffmpeg, mitsuba (optional: --no-pathtrace skips it).

Usage:  python3 tools/video/explainer.py [--preview SECONDS ...] [--jobs N] [--spp N]
Output: dist/Orbitarium_Explainer.mp4 (+ .srt captions, narration.json for add_voiceover.py)
"""
import argparse
import json
import math
import multiprocessing as mp
import os
import shutil
import subprocess
import sys
import wave

import numpy as np
from PIL import Image, ImageDraw, ImageFont

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
DIST = os.path.join(ROOT, "dist")
AUDIO_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "audio")
TMP = os.environ.get("TMPDIR", "/tmp")
FRAMES = os.path.join(TMP, "orbitarium_frames")

W, H = 1280, 720
SS = 1.5  # supersampling factor (render at 1920x1080, downsample for anti-aliasing)
RW, RH = int(W * SS), int(H * SS)
FPS = 30
SR = 44100

# ------------------------------------------------------------------------------------------------
# Style
# ------------------------------------------------------------------------------------------------
FONT_PATH = "/System/Library/Fonts/Avenir Next.ttc"
WEIGHTS = {"bold": 0, "demi": 2, "medium": 5, "regular": 7, "heavy": 8, "light": 10}
_fonts = {}


def font(px, weight="medium"):
    key = (int(px * SS), weight)
    if key not in _fonts:
        try:
            _fonts[key] = ImageFont.truetype(FONT_PATH, key[0], index=WEIGHTS[weight])
        except OSError:
            _fonts[key] = ImageFont.truetype("/System/Library/Fonts/Helvetica.ttc", key[0])
    return _fonts[key]


def hexc(v):
    return ((v >> 16) & 255, (v >> 8) & 255, v & 255)


ACCENT = (124, 245, 255)
GOLD = (255, 201, 77)
SUCCESS = (61, 220, 151)
DANGER = (255, 90, 90)
PINK = (255, 77, 210)
WHITE = (255, 255, 255)
MUTED = (170, 180, 205)
PANEL = (12, 16, 32)

# ------------------------------------------------------------------------------------------------
# Physics: a port of domain/physics/NBodySimulator.kt
# ------------------------------------------------------------------------------------------------
KINDS = {  # default mass, base radius, color, emissive
    "star": (1.0, 0.085, 0xFFC94D, True),
    "planet": (0.003, 0.034, 0x4D9BFF, False),
    "giant": (0.02, 0.055, 0xE0A46B, False),
    "moon": (0.0004, 0.017, 0xC9CED6, False),
    "asteroid": (0.00005, 0.011, 0x9C8A78, False),
    "probe": (1e-6, 0.012, 0x5CFFB0, True),
    "hole": (2.0, 0.05, 0x0B0B12, False),
    "beacon": (0.0, 0.03, 0xFF4DD2, True),
}
UP = np.array([0.0, 1.0, 0.0])


class Body:
    _next = 0

    def __init__(self, kind, pos, vel=(0, 0, 0), mass=None, fixed=None, color=None):
        dm, _, col, emis = KINDS[kind]
        self.kind = kind
        self.mass = dm if mass is None else mass
        self.p = np.array(pos, float)
        self.v = np.array(vel, float)
        self.fixed = (kind == "beacon") if fixed is None else fixed
        self.massless = kind in ("probe", "beacon")
        self.held = False
        self.alive = True
        self.color = hexc(color if color is not None else col)
        self.emissive = emis
        self.trail = []
        self.id = Body._next
        Body._next += 1
        self.update_radius()

    def update_radius(self):
        dm, base, _, _ = KINDS[self.kind]
        self.r = base * min(3.0, max(0.5, (self.mass / dm) ** (1 / 3))) if dm > 0 and self.mass > 0 else base


class Sim:
    G, EPS2, H, BOUNDS = 1.0, 0.012**2, 1.0 / 240.0, 2.6

    def __init__(self):
        self.bodies, self.events, self.acc, self.time = [], [], 0.0, 0.0

    def add(self, *a, **k):
        b = Body(*a, **k)
        self.bodies.append(b)
        return b

    def circ(self, pos, around, normal=UP):
        rel = np.array(pos, float) - around.p
        r = np.linalg.norm(rel)
        t = np.cross(normal, rel)
        t /= np.linalg.norm(t)
        return around.v + t * math.sqrt(self.G * around.mass / r)

    def _accel(self, P, M):
        d = P[None, :, :] - P[:, None, :]
        r2 = (d * d).sum(-1) + self.EPS2
        inv = M[None, :] / (r2 * np.sqrt(r2))
        np.fill_diagonal(inv, 0.0)
        return self.G * (d * inv[:, :, None]).sum(1)

    def step(self):
        live = self.bodies
        if not live:
            return
        P = np.array([b.p for b in live])
        V = np.array([b.v for b in live])
        M = np.array([0.0 if b.massless else b.mass for b in live])
        mv = np.array([not (b.fixed or b.held) for b in live])
        h = self.H
        a = self._accel(P, M)
        V[mv] += a[mv] * h * 0.5
        P[mv] += V[mv] * h
        a = self._accel(P, M)
        V[mv] += a[mv] * h * 0.5
        for i, b in enumerate(live):
            if mv[i]:
                b.p, b.v = P[i], V[i]
        self.time += h
        self._contacts()
        self._escape()

    def _survivor(self, a, b):
        for test in (lambda x: x.kind == "hole", lambda x: x.fixed):
            if test(a) and not test(b):
                return a, b
            if test(b) and not test(a):
                return b, a
        return (a, b) if a.mass >= b.mass else (b, a)

    def _contacts(self):
        n = len(self.bodies)
        for i in range(n):
            a = self.bodies[i]
            for j in range(i + 1, n):
                b = self.bodies[j]
                if not (a.alive and b.alive):
                    continue
                if np.linalg.norm(a.p - b.p) >= (a.r + b.r) * 0.85:
                    continue
                if "beacon" in (a.kind, b.kind):
                    other = b if a.kind == "beacon" else a
                    if other.kind == "probe":
                        self.events.append(("beacon", self.time, other.id, other.p.copy()))
                    continue
                if a.held or b.held:
                    continue
                s, x = self._survivor(a, b)
                tot = s.mass + x.mass
                if not s.fixed and tot > 0:
                    s.v = (s.v * s.mass + x.v * x.mass) / tot
                s.mass = tot
                if s.kind == "planet" and s.mass >= 0.6 * KINDS["giant"][0]:
                    s.kind, s.color = "giant", hexc(KINDS["giant"][2])
                s.update_radius()
                x.alive = False
                self.events.append(("merge", self.time, s.id, x.id, x.kind, s.kind, s.p.copy()))
        self.bodies = [b for b in self.bodies if b.alive]

    def _escape(self):
        keep = []
        for b in self.bodies:
            if not b.fixed and np.dot(b.p, b.p) > self.BOUNDS**2:
                self.events.append(("escape", self.time, b.id))
            else:
                keep.append(b)
        self.bodies = keep

    def advance(self, dt):
        self.acc += dt
        n = 0
        while self.acc >= self.H and n < 96:
            self.step()
            self.acc -= self.H
            n += 1

    def drain(self):
        e, self.events = self.events, []
        return e

    def find(self, bid):
        return next((b for b in self.bodies if b.id == bid), None)

    def predict(self, start, vel, ignore=None, steps=240, st=1 / 60, pr=0.02):
        gh = [b for b in self.bodies if b.id != ignore and not b.massless and b.mass > 0]
        GP = np.array([b.p for b in gh])
        GV = np.array([b.v for b in gh])
        GM = np.array([b.mass for b in gh])
        GR = np.array([b.r for b in gh])
        GF = np.array([b.fixed for b in gh])
        p, v = np.array(start, float), np.array(vel, float)
        pts, h = [p.copy()], st / 4
        for _ in range(steps):
            for _ in range(4):
                if len(gh) > 1 and (~GF).any():
                    a = self._accel(GP, GM)
                    GV[~GF] += a[~GF] * h
                    GP[~GF] += GV[~GF] * h
                d = GP - p
                r2 = (d * d).sum(1) + self.EPS2
                v = v + ((self.G * GM / (r2 * np.sqrt(r2)))[:, None] * d).sum(0) * h
                p = p + v * h
            pts.append(p.copy())
            if (np.sqrt(((GP - p) ** 2).sum(1)) < GR + pr).any():
                return np.array(pts), True
            if np.dot(p, p) > self.BOUNDS**2:
                break
        return np.array(pts), False

    def energy(self):
        ke = sum(0.5 * b.mass * np.dot(b.v, b.v) for b in self.bodies if not b.massless)
        pe = 0.0
        bs = [b for b in self.bodies if not b.massless]
        for i in range(len(bs)):
            for j in range(i + 1, len(bs)):
                d = np.linalg.norm(bs[i].p - bs[j].p)
                pe -= self.G * bs[i].mass * bs[j].mass / math.sqrt(d * d + self.EPS2)
        return ke + pe


TRAIL = 90


def record(sim):
    for b in sim.bodies:
        if not (b.fixed or b.held):
            b.trail.append(b.p.copy())
            if len(b.trail) > 2000:
                del b.trail[:-1800]


def snapshot(sim, trail_len=TRAIL):
    out = []
    for b in sim.bodies:
        tr = np.array(b.trail[-trail_len:]) if len(b.trail) > 2 else None
        out.append(dict(id=b.id, kind=b.kind, p=b.p.copy(), r=b.r, color=b.color, emissive=b.emissive, trail=tr))
    return out


def prewarm(sim, seconds, rate=1.0):
    for _ in range(int(seconds * FPS)):
        sim.advance(rate / FPS)
        record(sim)
    sim.drain()


class View:
    """Maps simulation units into world meters."""

    def __init__(self, origin=(0, 0, 0), scale=1.0, bs=1.0):
        self.origin, self.scale, self.bs = np.array(origin, float), scale, bs

    def w(self, p):
        return self.origin + np.asarray(p) * self.scale


# Planets read as dots at true orrery scale; enlarge them on screen (physics untouched).
BODY_BOOST = {"planet": 1.6, "giant": 1.2, "moon": 1.8, "asteroid": 1.6}


def universe(spec, snap, view, hl=(), trail_alpha=0.55, extra_trail=None):
    for b in snap:
        spec["bodies"].append(
            dict(p=view.w(b["p"]), r=b["r"] * view.scale * view.bs * BODY_BOOST.get(b["kind"], 1.0), color=b["color"], emissive=b["emissive"],
                 kind=b["kind"], hl=b["id"] in hl)
        )
        tr = b["trail"]
        if tr is not None and len(tr) > 2 and b["kind"] != "beacon":
            n = extra_trail.get(b["id"], len(tr)) if extra_trail else len(tr)
            spec["lines"].append(dict(pts=view.w(tr[-n:]), color=b["color"], width=2.2, alpha=trail_alpha, fade=True))


# ------------------------------------------------------------------------------------------------
# Camera + renderer
# ------------------------------------------------------------------------------------------------
class Cam:
    def __init__(self, eye, target, fov=50):
        self.eye = np.array(eye, float)
        f = np.array(target, float) - self.eye
        f /= np.linalg.norm(f)
        r = np.cross(f, UP)
        r /= np.linalg.norm(r)
        u = np.cross(r, f)
        self.R = np.stack([r, u, f])
        self.f = (RH / 2) / math.tan(math.radians(fov) / 2)

    def cam(self, P):
        return (np.asarray(P, float) - self.eye) @ self.R.T

    def project(self, P):
        c = self.cam(P)
        z = c[..., 2]
        zz = np.maximum(z, 1e-4)
        return RW / 2 + self.f * c[..., 0] / zz, RH / 2 - self.f * c[..., 1] / zz, z


def lerp(a, b, t):
    return a + (b - a) * t


def ease(t):
    t = min(1.0, max(0.0, t))
    return t * t * (3 - 2 * t)


def window(t, a, b, fade=0.35):
    """1 inside [a,b] with soft edges, 0 outside."""
    if t < a or t > b:
        return 0.0
    return min(1.0, (t - a) / fade, (b - t) / fade)


_rng = np.random.default_rng(11)
_n = 2600
_dirs = _rng.normal(size=(_n, 3))
_dirs /= np.linalg.norm(_dirs, axis=1)[:, None]
_band = _rng.normal(size=(1800, 3)) * np.array([1.0, 0.09, 1.0])
_band /= np.linalg.norm(_band, axis=1)[:, None]
_tilt = np.array([[1, 0, 0], [0, math.cos(0.5), -math.sin(0.5)], [0, math.sin(0.5), math.cos(0.5)]])
STARS = np.concatenate([_dirs, _band @ _tilt.T])
STAR_B = np.concatenate([30 + 225 * _rng.random(_n) ** 7, 18 + 60 * _rng.random(1800) ** 3])
_tint = _rng.random(len(STARS))
STAR_C = np.stack([0.8 + 0.2 * _tint, 0.85 + 0.1 * _tint, 1.0 - 0.15 * _tint], 1)


def _gradient(top, bottom):
    t = np.linspace(0, 1, RH, dtype=np.float32)[:, None, None]
    g = np.array(top, np.float32) * (1 - t) + np.array(bottom, np.float32) * t
    return np.broadcast_to(g, (RH, RW, 3)).copy()


def _nebula():
    rng = np.random.default_rng(5)
    small = rng.random((9, 16, 3)).astype(np.float32)
    img = Image.fromarray((small * 255).astype(np.uint8)).resize((RW, RH), Image.BICUBIC)
    a = np.asarray(img, np.float32) / 255.0
    tint = np.array([40, 18, 70], np.float32) * a[..., :1] + np.array([0, 40, 55], np.float32) * a[..., 1:2]
    return tint * 0.45


SPACE_BG = None
ROOM_BG = None

# Photographic assets (tools/video/fetch_assets.py): Solar System Scope maps (CC BY 4.0, NASA-based) and a
# Poly Haven interior HDRI (CC0). Loaded once in the parent so forked render workers share the memory.
ASSETS = os.path.expanduser(os.environ.get("ORBITARIUM_ASSETS", "~/.cache/orbitarium-assets"))
TEX = {}


def load_textures():
    if TEX:
        return
    Image.MAX_IMAGE_PIXELS = None
    for name in ("earth_day", "earth_night", "earth_clouds", "mars", "jupiter", "saturn", "neptune", "uranus", "moon", "sun", "milky_way", "room"):
        path = os.path.join(ASSETS, name + ".jpg")
        if not os.path.exists(path):
            raise SystemExit(f"missing {path}: run tools/video/fetch_assets.py first")
        TEX[name] = np.asarray(Image.open(path).convert("RGB"))
    TEX["earth_clouds"] = TEX["earth_clouds"][..., 0]
    TEX["saturn_ring"] = np.asarray(Image.open(os.path.join(ASSETS, "saturn_ring.png")).convert("RGBA"))


def sample(tex, u, v):
    """Bilinear lookup in a uint8 texture; u wraps, v clamps. Returns float32 (..., C) or (...)."""
    h, w = tex.shape[:2]
    x = np.mod(u, 1.0) * w - 0.5
    y = np.clip(v, 0.0, 1.0) * h - 0.5
    x0 = np.floor(x).astype(np.int32)
    y0 = np.floor(y).astype(np.int32)
    fx, fy = (x - x0).astype(np.float32), (y - y0).astype(np.float32)
    x0 %= w
    x1 = (x0 + 1) % w
    y0c, y1c = np.clip(y0, 0, h - 1), np.clip(y0 + 1, 0, h - 1)
    if tex.ndim == 3:
        fx, fy = fx[..., None], fy[..., None]
    a = tex[y0c, x0].astype(np.float32)
    b = tex[y0c, x1].astype(np.float32)
    c = tex[y1c, x0].astype(np.float32)
    d = tex[y1c, x1].astype(np.float32)
    return (a * (1 - fx) + b * fx) * (1 - fy) + (c * (1 - fx) + d * fx) * fy


def equirect(tex, d, u_off=0.0):
    """Sample an equirectangular map along unit directions d (..., 3); -z is the image centre + u_off."""
    u = np.arctan2(d[..., 0], -d[..., 2]) / (2 * math.pi) + 0.5 + u_off
    v = np.arccos(np.clip(d[..., 1], -1, 1)) / math.pi
    return sample(tex, u, v)


def pixel_rays(fr):
    f = fr.cam.f
    yy, xx = np.mgrid[0:RH, 0:RW].astype(np.float32)
    dc = np.stack([(xx + 0.5 - RW / 2) / f, -(yy + 0.5 - RH / 2) / f, np.ones_like(xx)], -1)
    dw = dc @ fr.cam.R.astype(np.float32)
    return dw / np.linalg.norm(dw, axis=-1, keepdims=True)


def space_backdrop(fr):
    """Real Milky Way panorama, slightly deepened so planets read against it."""
    sky = equirect(TEX["milky_way"], pixel_rays(fr), SPACE_U_OFF)
    return np.clip(sky * 2.0 - 8, 0, 255)


ROOM_U_OFF, SPACE_U_OFF = 0.115, 0.18
ROOM_CAPTURE = np.array([0.0, 1.35, 0.35], np.float32)  # where the 360 photo was taken, in scene metres
ROOM_RADIUS, ROOM_CEIL = 3.4, 2.7


def room_backdrop(fr):
    """Passthrough room: the HDRI projected onto a floor, walls and ceiling so it has true parallax."""
    d = pixel_rays(fr)
    e = fr.cam.eye.astype(np.float32)
    big = np.float32(1e9)
    dy = np.where(np.abs(d[..., 1]) < 1e-6, 1e-6, d[..., 1])
    t_y = np.where(d[..., 1] < 0, (0.0 - e[1]) / dy, (ROOM_CEIL - e[1]) / dy)
    ox, oz = e[0] - ROOM_CAPTURE[0], e[2] - ROOM_CAPTURE[2]
    a = d[..., 0] ** 2 + d[..., 2] ** 2
    b = 2 * (ox * d[..., 0] + oz * d[..., 2])
    c = ox * ox + oz * oz - ROOM_RADIUS**2
    t_w = (-b + np.sqrt(np.maximum(b * b - 4 * a * c, 0))) / np.maximum(2 * a, 1e-9)
    t = np.minimum(np.where(t_y > 0, t_y, big), np.where(a > 1e-9, t_w, big))
    P = e + d * t[..., None]
    q = P - ROOM_CAPTURE
    q /= np.linalg.norm(q, axis=-1, keepdims=True)
    rgb = equirect(TEX["room"], q, ROOM_U_OFF) * 0.86
    # soft contact shadow of the table on the floor
    on_floor = (d[..., 1] < 0) & (t_y <= t_w)
    sx, sz = P[..., 0], P[..., 2]
    sh = np.exp(-((np.maximum(np.abs(sx) - 0.85, 0) / 0.22) ** 2 + (np.maximum(np.abs(sz) - 0.52, 0) / 0.22) ** 2))
    rgb *= (1 - 0.55 * sh * on_floor)[..., None]
    return rgb


def backgrounds():
    global SPACE_BG, ROOM_BG
    load_textures()
    if SPACE_BG is None:
        SPACE_BG = _gradient((3, 5, 14), (9, 8, 24)) + _nebula()
        ROOM_BG = _gradient((44, 46, 54), (20, 20, 24))
        # warm "window light" in the room passthrough
        yy, xx = np.mgrid[0:RH, 0:RW].astype(np.float32)
        ROOM_BG += (np.exp(-(((xx - RW * 0.2) / (RW * 0.35)) ** 2 + ((yy - RH * 0.25) / (RH * 0.4)) ** 2)) * 22)[..., None] * np.array(
            [1.0, 0.9, 0.75], np.float32
        )


class Frame:
    def __init__(self, cam):
        self.cam = cam
        self.c = np.zeros((RH, RW, 3), np.float32)
        self._over = None
        self._add = None

    def over(self):
        if self._over is None:
            im = Image.new("RGBA", (RW, RH), (0, 0, 0, 0))
            self._over = (im, ImageDraw.Draw(im))
        return self._over[1]

    def over_img(self):
        self.over()
        return self._over[0]

    def add(self):
        if self._add is None:
            im = Image.new("RGB", (RW, RH), (0, 0, 0))
            self._add = (im, ImageDraw.Draw(im))
        return self._add[1]

    def flush(self):
        if self._add is not None:
            self.c += np.asarray(self._add[0], np.float32)
            self._add = None
        if self._over is not None:
            a = np.asarray(self._over[0], np.float32)
            al = a[..., 3:4] / 255.0
            self.c = self.c * (1 - al) + a[..., :3] * al
            self._over = None


def draw_starfield(fr, alpha):
    if alpha <= 0:
        return
    c = STARS @ fr.cam.R.T
    m = c[:, 2] > 0.05
    c, b, col = c[m], STAR_B[m], STAR_C[m]
    x = (RW / 2 + fr.cam.f * c[:, 0] / c[:, 2]).astype(int)
    y = (RH / 2 - fr.cam.f * c[:, 1] / c[:, 2]).astype(int)
    k = (x >= 0) & (x < RW - 1) & (y >= 0) & (y < RH - 1)
    x, y, v = x[k], y[k], (col[k] * (b[k] * alpha)[:, None]).astype(np.float32)
    np.add.at(fr.c, (y, x), v)
    big = b[k] > 150
    np.add.at(fr.c, (y[big] + 1, x[big]), v[big] * 0.5)
    np.add.at(fr.c, (y[big], x[big] + 1), v[big] * 0.5)


def polyline(fr, pts, color, width=2.0, alpha=1.0, fade=False, glow=False, add=False, dash=False):
    pts = np.asarray(pts, float)
    if len(pts) < 2:
        return
    x, y, z = fr.cam.project(pts)
    n = len(pts)
    d = fr.add() if add else fr.over()
    wpx = max(1, int(round(width * SS)))
    gd = fr.add() if glow else None
    for i in range(n - 1):
        if z[i] < 0.05 or z[i + 1] < 0.05:
            continue
        if dash and (i // 3) % 2:
            continue
        a = alpha * ((i + 1) / (n - 1) if fade else 1.0)
        if a <= 0.01:
            continue
        seg = [(x[i], y[i]), (x[i + 1], y[i + 1])]
        if add:
            d.line(seg, fill=tuple(int(c * a) for c in color), width=wpx)
        else:
            d.line(seg, fill=(*color, int(255 * min(1, a))), width=wpx)
        if gd is not None:
            gd.line(seg, fill=tuple(int(c * a * 0.22) for c in color), width=wpx * 4)


def ring_pts(c, r, n=120, y_axis=True):
    t = np.linspace(0, 2 * math.pi, n + 1)
    return np.asarray(c, float) + np.stack([np.cos(t) * r, np.zeros_like(t), np.sin(t) * r], 1)


def add_glow(fr, x, y, radius, color, intensity):
    if radius < 0.5 or intensity <= 0:
        return
    R = int(radius * 2.6) + 2
    x0, y0, x1, y1 = max(0, int(x) - R), max(0, int(y) - R), min(RW, int(x) + R), min(RH, int(y) + R)
    if x0 >= x1 or y0 >= y1:
        return
    yy, xx = np.mgrid[y0:y1, x0:x1].astype(np.float32)
    g = np.exp(-((xx - x) ** 2 + (yy - y) ** 2) / (radius * radius)) * intensity
    fr.c[y0:y1, x0:x1] += g[..., None] * np.array(color, np.float32)


def add_annulus(fr, x, y, radius, width, color, intensity):
    R = int(radius + width * 4) + 2
    x0, y0, x1, y1 = max(0, int(x) - R), max(0, int(y) - R), min(RW, int(x) + R), min(RH, int(y) + R)
    if x0 >= x1 or y0 >= y1:
        return
    yy, xx = np.mgrid[y0:y1, x0:x1].astype(np.float32)
    d = np.sqrt((xx - x) ** 2 + (yy - y) ** 2)
    g = np.exp(-(((d - radius) / max(0.7, width)) ** 2)) * intensity
    fr.c[y0:y1, x0:x1] += g[..., None] * np.array(color, np.float32)


def blit_sphere(fr, x, y, rp, color, L, mode="lit", bands=False):
    R = int(math.ceil(rp)) + 2
    x0, y0 = int(math.floor(x)) - R, int(math.floor(y)) - R
    gx0, gy0, gx1, gy1 = max(0, x0), max(0, y0), min(RW, x0 + 2 * R + 1), min(RH, y0 + 2 * R + 1)
    if gx0 >= gx1 or gy0 >= gy1:
        return
    yy, xx = np.mgrid[gy0:gy1, gx0:gx1].astype(np.float32)
    nx, ny = (xx + 0.5 - x) / rp, -(yy + 0.5 - y) / rp
    rr = nx * nx + ny * ny
    a = np.clip(rp - np.sqrt(rr) * rp + 0.5, 0, 1)[..., None]
    nz = np.sqrt(np.clip(1 - rr, 0, 1))
    col = np.array(color, np.float32)
    if mode == "emissive":
        rgb = col * (0.82 + 0.3 * nz[..., None]) + (255 - col) * 0.6 * (nz**2)[..., None]
    elif mode == "hole":
        rgb = np.zeros(nz.shape + (3,), np.float32) + 3
    else:
        lam = np.clip(nx * L[0] + ny * L[1] - nz * L[2], 0, 1)
        hv = np.array([L[0], L[1], L[2] - 1.0])
        hv /= max(1e-6, np.linalg.norm(hv))
        spec = np.clip(nx * hv[0] + ny * hv[1] - nz * hv[2], 0, 1) ** 28 * 0.4
        base = col * (0.86 + 0.14 * np.sin(ny * 15.0 + 0.7 * np.sin(nx * 3.0)))[..., None] if bands else col
        rim = ((1 - nz) ** 3 * 0.45 * np.clip(lam + 0.15, 0, 1))[..., None]
        wrapl = np.clip((nx * L[0] + ny * L[1] - nz * L[2] + 0.35) / 1.35, 0, 1)
        fill = np.array([0.55, 0.65, 1.0], np.float32) * 0.16 * (1 - wrapl)[..., None]
        rgb = base * (0.16 + 0.84 * wrapl)[..., None] + base * fill + 255 * spec[..., None] + (col * 0.6 + 90) * rim
    c = fr.c[gy0:gy1, gx0:gx1]
    fr.c[gy0:gy1, gx0:gx1] = c * (1 - a) + np.clip(rgb, 0, 255) * a


# ------------------------------------------------------------------------------------------------
# Procedural 3D models: per-pixel shaded planets, gas giants, moons, stars, rings, black hole
# ------------------------------------------------------------------------------------------------
ROOM_LIGHT = 0.0  # 0 in deep space, 1 in passthrough; feeds planet fill light
FRAME_T = 0.0  # seconds since video start; set per frame in render() so surfaces spin and flow

_nrng = np.random.default_rng(1234)
_PERM = np.concatenate([_nrng.permutation(256)] * 2).astype(np.int32)
_VAL = _nrng.random(256).astype(np.float32)


def vnoise(p):
    """Smooth 3D value noise in [0, 1] for an (..., 3) array of points."""
    p = np.asarray(p, np.float32)
    fl = np.floor(p)
    f = p - fl
    i = fl.astype(np.int32) & 255
    w = f * f * (3 - 2 * f)
    ix, iy, iz = i[..., 0], i[..., 1], i[..., 2]
    wx, wy, wz = w[..., 0], w[..., 1], w[..., 2]

    def h(dx, dy, dz):
        return _VAL[_PERM[_PERM[_PERM[ix + dx] + iy + dy] + iz + dz]]

    x00 = h(0, 0, 0) + (h(1, 0, 0) - h(0, 0, 0)) * wx
    x10 = h(0, 1, 0) + (h(1, 1, 0) - h(0, 1, 0)) * wx
    x01 = h(0, 0, 1) + (h(1, 0, 1) - h(0, 0, 1)) * wx
    x11 = h(0, 1, 1) + (h(1, 1, 1) - h(0, 1, 1)) * wx
    y0 = x00 + (x10 - x00) * wy
    y1 = x01 + (x11 - x01) * wy
    return y0 + (y1 - y0) * wz


def fbm(p, octaves=4, gain=0.5):
    p = np.asarray(p, np.float32)
    tot, amp, norm = 0.0, 1.0, 0.0
    for k in range(octaves):
        tot = tot + amp * vnoise(p * (2.0**k) + np.float32(k * 17.31))
        norm += amp
        amp *= gain
    return tot / norm


def sstep(a, b, x):
    t = np.clip((x - a) / (b - a), 0, 1)
    return t * t * (3 - 2 * t)


def mixc(a, b, t):
    return a + (b - a) * (t[..., None] if np.ndim(t) else t)


def sphere_pixels(fr, x, y, rp):
    """Pixel window covering a projected sphere -> (slices, nx, ny, nz, coverage alpha)."""
    R = int(math.ceil(rp)) + 2
    x0, y0 = int(math.floor(x)) - R, int(math.floor(y)) - R
    gx0, gy0, gx1, gy1 = max(0, x0), max(0, y0), min(RW, x0 + 2 * R + 1), min(RH, y0 + 2 * R + 1)
    if gx0 >= gx1 or gy0 >= gy1:
        return None
    yy, xx = np.mgrid[gy0:gy1, gx0:gx1].astype(np.float32)
    nx, ny = (xx + 0.5 - x) / rp, -(yy + 0.5 - y) / rp
    rr = nx * nx + ny * ny
    a = np.clip(rp - np.sqrt(rr) * rp + 0.5, 0, 1)
    nz = np.sqrt(np.clip(1 - rr, 0, 1))
    return (slice(gy0, gy1), slice(gx0, gx1)), nx, ny, nz, a


def local_normals(fr, nx, ny, nz, spin, tilt):
    """Camera-space sphere normals -> body-local (spinning, axially tilted) unit vectors."""
    ncam = np.stack([nx, ny, -nz], -1)
    w = ncam @ fr.cam.R  # world-space normal
    ct, st = math.cos(tilt), math.sin(tilt)
    wx, wy = w[..., 0] * ct + w[..., 1] * st, -w[..., 0] * st + w[..., 1] * ct
    cs, sn = math.cos(spin), math.sin(spin)
    return np.stack([wx * cs + w[..., 2] * sn, wy, -wx * sn + w[..., 2] * cs], -1)


def _craters(lp, seed, count, rmin, rmax):
    rng = np.random.default_rng(seed)
    C = rng.normal(size=(count, 3)).astype(np.float32)
    C /= np.linalg.norm(C, axis=1, keepdims=True)
    rad = rng.uniform(rmin, rmax, count).astype(np.float32)
    ang = np.arccos(np.clip(lp @ C.T, -1, 1)) / rad  # (..., count), 1.0 at crater rim
    floor = np.where(ang < 0.85, -0.16, 0.0).sum(-1)
    rim = (np.exp(-(((ang - 1.0) / 0.12) ** 2)) * 0.2).sum(-1)
    return floor + rim


def surface_albedo(kind, col, lp, seed, t):
    """Albedo (..., 3), specular mask, atmosphere tint (or None) for a body-local normal field."""
    col = np.array(col, np.float32)
    off = np.float32(seed * 7.13)
    if kind == "planet":
        h = fbm(lp * 1.9 + off, 5)
        if col[2] >= col[0]:  # ocean world tinted by the body's colour
            land = sstep(0.515, 0.535, h)
            depth = np.clip((0.515 - h) / 0.14, 0, 1)
            ocean = mixc(col * 0.62 + np.array([0, 10, 25], np.float32), col * 0.28, depth)
            m = fbm(lp * 4.2 + off + 5.0, 3)
            landc = mixc(np.array([70, 116, 62], np.float32), np.array([176, 150, 104], np.float32), sstep(0.4, 0.62, m))
            landc = mixc(landc, np.array([120, 112, 100], np.float32), sstep(0.62, 0.72, h))
            alb = mixc(ocean, landc, land)
            spec = 1 - land
            atm = np.array([120, 175, 255], np.float32)
        else:  # warm desert / iron world
            m = fbm(lp * 3.1 + off + 3.0, 4)
            alb = col * (0.55 + 0.75 * (h - 0.5) + 0.35 * (m - 0.5))[..., None] + 18
            canyon = np.exp(-(((fbm(lp * 2.3 + off + 9, 3) - 0.5) / 0.025) ** 2))
            alb = mixc(alb, col * 0.35, canyon * 0.7)
            spec = np.zeros_like(h)
            atm = np.array([255, 185, 140], np.float32)
        ice = sstep(0.80, 0.86, np.abs(lp[..., 1]) + (h - 0.5) * 0.25)
        alb = mixc(alb, np.array([236, 242, 250], np.float32), ice)
        drift = np.array([t * 0.035, 0, 0], np.float32)
        cl = fbm(lp * np.array([2.2, 4.0, 2.2], np.float32) + drift + off + 11.0, 5)
        ca = sstep(0.53, 0.70, cl) * (0.85 if col[2] >= col[0] else 0.35)
        alb = mixc(alb, np.array([246, 248, 252], np.float32), ca)
        return alb, spec * (1 - ca), atm
    if kind == "giant":
        lat = lp[..., 1]
        turb = fbm(lp * np.array([2.0, 7.0, 2.0], np.float32) + off, 4)
        b1 = np.sin(lat * 17.0 + turb * 3.2) * 0.5 + 0.5
        b2 = np.sin(lat * 43.0 + turb * 6.0) * 0.5 + 0.5
        cream = np.array([242, 226, 198], np.float32)
        dark = col * 0.62 + np.array([10, 0, 0], np.float32)
        light = mixc(np.minimum(col * 1.12, 255), cream, 0.45)
        alb = mixc(dark, light, b1) * (0.9 + 0.18 * b2)[..., None]
        lon = np.arctan2(lp[..., 2], lp[..., 0])
        dl = (lon - 0.6 + math.pi) % (2 * math.pi) - math.pi
        e = (dl / 0.32) ** 2 + ((lat + 0.33) / 0.1) ** 2
        storm = np.exp(-e * 1.6) * (0.8 + 0.2 * np.sin(e * 9))
        alb = mixc(alb, np.array([196, 104, 72], np.float32), np.clip(storm, 0, 1))
        return alb, np.zeros(lat.shape, np.float32), np.array([255, 220, 170], np.float32) * 0.6
    if kind in ("moon", "asteroid"):
        n1 = fbm(lp * 3.0 + off, 4)
        mare = sstep(0.52, 0.62, fbm(lp * 1.3 + off + 2.0, 3))
        shade = 0.82 + 0.5 * (n1 - 0.5) - 0.22 * mare
        shade = shade + _craters(lp, seed, 16 if kind == "moon" else 10, 0.08, 0.3)
        alb = col * (shade * (0.8 if kind == "asteroid" else 1.0))[..., None]
        return alb, np.zeros(shade.shape, np.float32), None
    return np.broadcast_to(col, lp.shape).copy(), np.zeros(lp.shape[:-1], np.float32), None


TEX_BY_COLOR = {0x4D9BFF: "earth", 0x7FD1FF: "uranus", 0x9B7BFF: "neptune", 0x7BE0C8: "uranus", 0xFF8A5C: "mars"}


def body_texture(b):
    kind = b["kind"]
    if kind == "giant":
        return "saturn"
    if kind in ("moon", "asteroid"):
        return "moon"
    r, g, bl = (int(c) for c in b["color"])
    key = (r << 16) | (g << 8) | bl
    if key in TEX_BY_COLOR:
        return TEX_BY_COLOR[key]
    return "mars" if r > bl + 20 else "earth"


def textured_albedo(b, lp, t):
    """Real planetary maps -> albedo, specular mask, atmosphere tint, night-side emission."""
    name = body_texture(b)
    u = np.arctan2(lp[..., 2], lp[..., 0]) / (2 * math.pi) + 0.5
    v = 0.5 - np.arcsin(np.clip(lp[..., 1], -1, 1)) / math.pi
    alb = sample(TEX["earth_day" if name == "earth" else name], u, v)
    spec = np.zeros(lp.shape[:-1], np.float32)
    atm, emis = None, None
    if name == "earth":
        ocean = np.clip((alb[..., 2] - alb[..., 0] - 12) / 40, 0, 1)
        clouds = sample(TEX["earth_clouds"], u + t * 0.004, v) / 255.0
        clouds = np.clip((clouds - 0.12) * 1.25, 0, 1)
        alb = mixc(alb * 1.08, np.array([250, 251, 255], np.float32), clouds)
        spec = ocean * (1 - clouds)
        emis = sample(TEX["earth_night"], u, v) * (1 - clouds)[..., None] * np.array([1.0, 0.85, 0.6], np.float32)
        atm = np.array([110, 165, 255], np.float32)
    elif name in ("uranus", "neptune"):
        atm = np.array([150, 205, 255], np.float32) if name == "uranus" else np.array([90, 130, 255], np.float32)
    elif name == "mars":
        atm = np.array([255, 170, 120], np.float32) * 0.5
    elif name == "saturn":
        atm = np.array([255, 225, 180], np.float32) * 0.35
    elif b["kind"] == "asteroid":
        alb = alb * np.array([0.62, 0.55, 0.48], np.float32)
    return alb, spec, atm, emis


def shade_body(fr, b, x, y, rp, col, L, alpha=1.0):
    px = sphere_pixels(fr, x, y, rp)
    if px is None:
        return
    sl, nx, ny, nz, a = px
    kind, seed, t = b["kind"], int(b.get("id", 0)) + 1, FRAME_T
    spin = {"planet": 0.22, "giant": 0.32, "moon": 0.08, "asteroid": 0.6}.get(kind, 0.1) * t + seed * 1.7
    tilt = {"planet": 0.38, "giant": 0.1}.get(kind, 0.2)
    lp = local_normals(fr, nx, ny, nz, spin, tilt)
    alb, spec_mask, atm, emis = textured_albedo(b, lp, t)
    lam = nx * L[0] + ny * L[1] - nz * L[2]
    wrapl = np.clip((lam + 0.22) / 1.22, 0, 1)
    term = wrapl * wrapl * (3 - 2 * wrapl)  # soft terminator
    hv = np.array([L[0], L[1], L[2] - 1.0])
    hv /= max(1e-6, np.linalg.norm(hv))
    spec = np.clip(nx * hv[0] + ny * hv[1] - nz * hv[2], 0, 1) ** 40 * 0.55 * spec_mask
    # Sky fill (room light in passthrough, Milky Way glow in space) so night sides keep texture,
    # plus a thin sun-side rim that separates the planet from dark backgrounds.
    fill = np.array([0.62, 0.70, 1.0], np.float32) * (0.10 + 0.22 * ROOM_LIGHT) * (1 - term)[..., None]
    rim = np.clip(1 - nz, 0, 1) ** 3 * np.clip(lam + 0.6, 0, 1) * 0.55
    rgb = alb * (0.05 + 1.12 * term)[..., None] + alb * fill + 255 * spec[..., None] + alb * rim[..., None]
    if emis is not None:
        rgb = rgb + emis * (1 - sstep(0.0, 0.25, lam + 0.05))[..., None] * 1.1
    if atm is not None:
        fres = (1 - nz) ** 2.4
        rgb = rgb + atm * (fres * 0.75 * np.clip(lam + 0.35, 0, 1))[..., None]
    a = (a * alpha)[..., None]
    fr.c[sl] = fr.c[sl] * (1 - a) + np.clip(rgb, 0, 255) * a
    if atm is not None and kind == "planet":
        add_annulus(fr, x, y, rp * 1.02, max(1.0, rp * 0.05), tuple(int(c) for c in atm), 0.32 * alpha)


def shade_star(fr, b, x, y, rp, col, alpha=1.0):
    t = FRAME_T
    px = sphere_pixels(fr, x, y, rp)
    if px is None:
        return
    sl, nx, ny, nz, a = px
    col = np.array(col, np.float32)
    lp = local_normals(fr, nx, ny, nz, 0.05 * t + b.get("id", 0), 0.1)
    u = np.arctan2(lp[..., 2], lp[..., 0]) / (2 * math.pi) + 0.5 + t * 0.003
    v = 0.5 - np.arcsin(np.clip(lp[..., 1], -1, 1)) / math.pi
    surf = sample(TEX["sun"], u, v) / 255.0
    lum = surf.mean(-1)
    limb = nz**0.5
    center = mixc(col, np.array([255, 250, 232], np.float32), 0.8)
    edge = col * np.array([1.0, 0.62, 0.36], np.float32)
    rgb = mixc(edge, center, limb) * (0.55 + 0.9 * lum)[..., None] * 1.25
    a = (a * alpha)[..., None]
    fr.c[sl] = fr.c[sl] * (1 - a) + np.clip(rgb, 0, 255) * a


def star_corona(fr, x, y, rp, col, alpha):
    """Additive flickering corona with radial streamers."""
    R = rp * 3.6
    x0, x1 = max(0, int(x - R)), min(RW, int(x + R) + 1)
    y0, y1 = max(0, int(y - R)), min(RH, int(y + R) + 1)
    if x0 >= x1 or y0 >= y1:
        return
    yy, xx = np.mgrid[y0:y1, x0:x1].astype(np.float32)
    dx, dy = xx - x, yy - y
    d = np.sqrt(dx * dx + dy * dy) / rp
    ang = np.arctan2(dy, dx)
    p = np.stack([np.cos(ang) * 3.0, np.sin(ang) * 3.0, np.full_like(ang, FRAME_T * 0.25)], -1)
    streak = 0.55 + 0.9 * (fbm(p, 3) - 0.5) * 2 * 0.5
    fall = np.exp(-np.maximum(d - 0.98, 0) * 2.6) * sstep(0.9, 1.02, d)
    cc = mixc(np.array(col, np.float32), np.array([255, 245, 220], np.float32), 0.5)
    fr.c[y0:y1, x0:x1] += (fall * streak * 0.9 * alpha)[..., None] * cc


def plane_hits(fr, center, nrm, r_out_world, z_center):
    """Ray/plane intersection for every pixel around a disc -> (slices, depth, rel, ray dirs) or None."""
    f = fr.cam.f
    rpb = f * r_out_world / max(0.05, z_center - r_out_world) * 1.05
    x, y, _ = fr.cam.project(center)
    x0, x1 = max(0, int(x - rpb)), min(RW, int(x + rpb) + 1)
    y0, y1 = max(0, int(y - rpb)), min(RH, int(y + rpb) + 1)
    if x0 >= x1 or y0 >= y1:
        return None
    yy, xx = np.mgrid[y0:y1, x0:x1].astype(np.float32)
    dc = np.stack([(xx + 0.5 - RW / 2) / f, -(yy + 0.5 - RH / 2) / f, np.ones_like(xx)], -1)
    dw = dc @ fr.cam.R.astype(np.float32)
    nrm = np.asarray(nrm, np.float32)
    denom = dw @ nrm
    denom = np.where(np.abs(denom) < 1e-5, 1e-5, denom)
    s = ((np.asarray(center, np.float32) - fr.cam.eye.astype(np.float32)) @ nrm) / denom
    rel = fr.cam.eye.astype(np.float32) + s[..., None] * dw - np.asarray(center, np.float32)
    return (slice(y0, y1), slice(x0, x1)), s, rel, dw


RING_N = np.array([0.18, 0.96, 0.21]) / np.linalg.norm([0.18, 0.96, 0.21])
DISK_N = np.array([0.0, 1.0, 0.12]) / np.linalg.norm([0.0, 1.0, 0.12])


def giant_rings(fr, b, z_center, front, Lw, alpha):
    r_in, r_out = 1.24, 2.27
    hits = plane_hits(fr, b["p"], RING_N, b["r"] * r_out, z_center)
    if hits is None:
        return
    sl, s, rel, _ = hits
    rr = np.linalg.norm(rel, axis=-1) / b["r"]
    side = (s < z_center) if front else (s >= z_center)
    ring_uv = (rr - r_in) / (r_out - r_in)
    row = TEX["saturn_ring"][TEX["saturn_ring"].shape[0] // 2 : TEX["saturn_ring"].shape[0] // 2 + 1]
    texel = sample(row, np.clip(ring_uv, 0, 0.999), np.full_like(rr, 0.5))
    band = ((ring_uv > 0) & (ring_uv < 1)).astype(np.float32)
    dens = texel[..., 3] / 255.0 * 1.15
    tone = texel[..., :3] * 1.05
    # planet shadow on the rings
    Lw = np.asarray(Lw, np.float32)
    along = rel @ Lw
    perp = np.linalg.norm(rel - along[..., None] * Lw, axis=-1)
    lit = np.where((along < 0) & (perp < b["r"]), 0.22, 1.0)
    a = np.clip(band * dens * 0.85 * alpha, 0, 1) * side * (s > 0.05)
    rgb = tone * (0.35 + 0.65 * lit)[..., None]
    a = a[..., None]
    fr.c[sl] = fr.c[sl] * (1 - a) + rgb * a


def accretion(fr, b, z_center, front, alpha):
    r_in, r_out = 1.45, 4.4
    hits = plane_hits(fr, b["p"], DISK_N, b["r"] * r_out, z_center)
    if hits is None:
        return
    sl, s, rel, dw = hits
    rr = np.linalg.norm(rel, axis=-1) / b["r"]
    side = (s < z_center) if front else (s >= z_center)
    e1 = np.cross(DISK_N, [1.0, 0, 0])
    e1 /= np.linalg.norm(e1)
    e2 = np.cross(DISK_N, e1)
    th = np.arctan2(rel @ e2.astype(np.float32), rel @ e1.astype(np.float32))
    th2 = th + FRAME_T * 2.2 * np.maximum(rr, 1.0) ** -1.5
    p = np.stack([np.cos(th2) * 1.6, np.sin(th2) * 1.6, rr * 7.0], -1)
    tex = np.clip(0.5 + 1.5 * (fbm(p, 4) - 0.5), 0.1, 1.4)
    band = sstep(r_in, r_in + 0.12, rr) * (1 - sstep(r_out - 0.9, r_out, rr))
    emis = band * (r_in / np.maximum(rr, r_in)) ** 1.6 * tex
    vdir = np.cross(DISK_N, rel)
    vdir /= np.maximum(np.linalg.norm(vdir, axis=-1, keepdims=True), 1e-6)
    view = dw / np.linalg.norm(dw, axis=-1, keepdims=True)
    dop = np.clip(1 + 0.55 * np.sum(vdir * -view, -1), 0.35, 1.7) ** 2.2
    hot = mixc(np.array([255, 92, 24], np.float32), np.array([255, 236, 190], np.float32), np.clip((3.0 - rr) / 1.5, 0, 1) ** 1.5)
    k = (emis * dop * side * (s > 0.05) * 2.4 * alpha)[..., None]
    fr.c[sl] += hot * k


def hole_lensing(fr, x, y, rp, alpha):
    """Lensed image of the far side of the disk arching over and under the shadow + photon ring."""
    R = rp * 2.0
    x0, x1 = max(0, int(x - R)), min(RW, int(x + R) + 1)
    y0, y1 = max(0, int(y - R)), min(RH, int(y + R) + 1)
    if x0 >= x1 or y0 >= y1:
        return
    yy, xx = np.mgrid[y0:y1, x0:x1].astype(np.float32)
    dx, dy = (xx - x) / rp, (yy - y) / rp
    d = np.sqrt(dx * dx + dy * dy)
    ang = np.arctan2(dy, dx)
    p = np.stack([np.cos(ang - FRAME_T * 0.8) * 2.5, np.sin(ang - FRAME_T * 0.8) * 2.5, d * 4], -1)
    tex = 0.6 + 0.8 * (fbm(p, 3) - 0.5)
    arch = np.exp(-(((d - 1.22) / 0.16) ** 2)) * (0.35 + 0.65 * np.abs(np.sin(ang)) ** 1.5) * tex
    ring = np.exp(-(((d - 1.04) / 0.025) ** 2)) * 1.1
    I = (arch * 0.9 + ring) * alpha
    hot = mixc(np.array([255, 150, 70], np.float32), np.array([255, 240, 215], np.float32), np.clip(ring, 0, 1))
    fr.c[y0:y1, x0:x1] += I[..., None] * hot


def paste_pt(fr, b, x, y, rp, z, alpha):
    """Composite the path-traced body (and its rings, in open space) over trails and orbit lines."""
    fr.flush()
    if b["kind"] == "giant" and ROOM_LIGHT < 0.5:
        R = rp * RING_OUT_PX
        x0, x1 = max(0, int(x - R)), min(RW, int(x + R) + 2)
        y0, y1 = max(0, int(y - R)), min(RH, int(y + R) + 2)
        if x0 < x1 and y0 < y1:
            a = PT_A[y0:y1, x0:x1] * alpha
            fr.c[y0:y1, x0:x1] = fr.c[y0:y1, x0:x1] * (1 - a) + PT_RGB[y0:y1, x0:x1] * (a * BODY_EXPOSURE)
        return
    px = sphere_pixels(fr, x, y, rp)
    if px is None:
        return
    sl, nx, ny, nz, a = px
    a = (a * alpha)[..., None]
    fr.c[sl] = fr.c[sl] * (1 - a) + PT_RGB[sl] * (a * BODY_EXPOSURE)
    if b["kind"] == "planet":
        atm = {"earth": (110, 165, 255), "uranus": (150, 205, 255), "neptune": (90, 130, 255)}.get(body_texture(b))
        if atm:
            add_annulus(fr, x, y, rp * 1.02, max(1.0, rp * 0.05), atm, 0.28 * alpha)


RING_OUT_PX = 2.4
BODY_EXPOSURE = 0.74  # keeps sunlit planets below the bloom threshold so only stars glow


def draw_bodies(fr, bodies, alpha=1.0):
    stars = [b for b in bodies if b["kind"] == "star"]
    items = []
    for b in bodies:
        x, y, z = fr.cam.project(b["p"])
        if z > 0.05:
            items.append((float(z), b, float(x), float(y)))
    if PT_RGB is not None:
        # Path-traced planets go over the stars' painted glow, except where a star's disc truly hides them.
        def hidden(z, b, x, y):
            for z2, s2, x2, y2 in items:
                if s2["kind"] == "star" and z2 < z and math.hypot(x - x2, y - y2) < fr.cam.f * s2["r"] / z2:
                    return True
            return False
        items.sort(key=lambda t: (0 if t[1]["kind"] == "star" or hidden(*t) else 1, -t[0]))
    else:
        items.sort(key=lambda t: -t[0])
    for z, b, x, y in items:
        rp = fr.cam.f * b["r"] / z
        if PT_RGB is not None and b["kind"] in PT_KINDS and b["kind"] != "hole" and rp >= 2.5 * SS:
            paste_pt(fr, b, x, y, rp, z, alpha)
            continue
        if b["kind"] in BODY_BOOST and 1.3 <= rp < 4.5 * SS:
            rp = 4.5 * SS  # keep every planet readable as a sphere
        col = tuple(int(c * alpha) for c in b["color"]) if alpha < 1 else b["color"]
        kind = b["kind"]
        if kind == "hole":
            fr.flush()
            add_glow(fr, x, y, rp * 3.6, (255, 110, 50), 0.2 * alpha)
            accretion(fr, b, z, False, alpha)
            hole_lensing(fr, x, y, rp, alpha)
            px = sphere_pixels(fr, x, y, rp)
            if px is not None:
                sl, _, _, _, a = px
                fr.c[sl] = fr.c[sl] * (1 - a[..., None] * alpha)
            accretion(fr, b, z, True, alpha)
            continue
        if rp < 1.3:
            add_glow(fr, x, y, 2.2 * SS, col, 0.9 * alpha)
            continue
        if stars:
            s = min(stars, key=lambda s: np.linalg.norm(s["p"] - b["p"]) if s is not b else 1e9)
            Lw = s["p"] - b["p"]
            Lw = Lw / max(1e-9, np.linalg.norm(Lw))
        else:
            Lw = np.array([0.4, 0.6, 0.7])
        L = fr.cam.R @ Lw
        if kind == "giant":
            fr.flush()
            giant_rings(fr, b, z, False, Lw, alpha)
        if kind == "star":
            fr.flush()
            add_glow(fr, x, y, rp * 3.4, (255, 190, 90), 0.42 * alpha)
            star_corona(fr, x, y, rp, col, 0.55 * alpha)
            shade_star(fr, b, x, y, rp, col, alpha)
            add_glow(fr, x, y, rp * 1.15, (255, 240, 200), 0.18 * alpha)
        elif b["emissive"]:
            glow_col = col
            add_glow(fr, x, y, rp * 2.4, glow_col, 0.5 * alpha)
            blit_sphere(fr, x, y, rp, col, None, "emissive")
            add_glow(fr, x, y, rp * 1.2, (255, 240, 200), 0.15 * alpha)
            if kind == "beacon":
                add_annulus(fr, x, y, rp * 1.9, rp * 0.12, PINK, 0.6 * alpha)
            if kind == "probe" and rp > 3:
                probe_wings(fr, b, rp, alpha)
        else:
            fr.flush()
            shade_body(fr, b, x, y, rp, col, L, alpha)
        if kind == "giant":
            fr.flush()
            giant_rings(fr, b, z, True, Lw, alpha)
        if b.get("hl"):
            d = fr.over()
            rr = rp * 1.7 + 6 * SS
            d.ellipse([x - rr, y - rr, x + rr, y + rr], outline=(*ACCENT, 230), width=int(2.5 * SS))


def probe_wings(fr, b, rp, alpha):
    """Two solar-panel wings so probes read as spacecraft when they are close to the camera."""
    p = np.asarray(b["p"], float)
    span = b["r"] * 2.6
    ax = np.array([math.cos(FRAME_T * 1.5), 0.0, math.sin(FRAME_T * 1.5)])
    d = fr.over()
    for sgn in (-1, 1):
        c = p + ax * sgn * (b["r"] * 1.1 + span / 2)
        corners = [c + ax * span / 2 * u + UP * b["r"] * 0.7 * v for u, v in ((-1, -1), (1, -1), (1, 1), (-1, 1))]
        pts = [tuple(float(q) for q in fr.cam.project(cn)[:2]) for cn in corners]
        d.polygon(pts, fill=(40, 70, 140, int(235 * alpha)), outline=(150, 200, 255, int(255 * alpha)))


def persp_coeffs(dst, src):
    A, B = [], []
    for (x, y), (X, Y) in zip(dst, src):
        A.append([x, y, 1, 0, 0, 0, -X * x, -X * y])
        B.append(X)
        A.append([0, 0, 0, x, y, 1, -Y * x, -Y * y])
        B.append(Y)
    return np.linalg.solve(np.array(A, float), np.array(B, float)).tolist()


def panel3d(fr, img, C, right, up, w, h, alpha=1.0):
    C, right, up = np.asarray(C, float), np.asarray(right, float), np.asarray(up, float)
    cw = np.array([C - right * w / 2 + up * h / 2, C + right * w / 2 + up * h / 2, C + right * w / 2 - up * h / 2, C - right * w / 2 - up * h / 2])
    x, y, z = fr.cam.project(cw)
    if (z < 0.05).any() or alpha <= 0.01:
        return
    x0, y0 = max(0, int(math.floor(x.min()))), max(0, int(math.floor(y.min())))
    x1, y1 = min(RW, int(math.ceil(x.max()))), min(RH, int(math.ceil(y.max())))
    if x1 - x0 < 2 or y1 - y0 < 2:
        return
    iw, ih = img.size
    coeffs = persp_coeffs([(x[i] - x0, y[i] - y0) for i in range(4)], [(0, 0), (iw, 0), (iw, ih), (0, ih)])
    warped = img.transform((x1 - x0, y1 - y0), Image.PERSPECTIVE, coeffs, Image.BICUBIC)
    if alpha < 1:
        r, g, b, a = warped.split()
        warped = Image.merge("RGBA", (r, g, b, a.point(lambda v: int(v * alpha))))
    fr.over_img().alpha_composite(warped, (x0, y0))


# ------------------------------------------------------------------------------------------------
# UI panels (rendered as images, used in 3D or screen space)
# ------------------------------------------------------------------------------------------------
def draw_star(d, cx, cy, r, fill):
    pts = []
    for k in range(10):
        ang = -math.pi / 2 + k * math.pi / 5
        rr = r if k % 2 == 0 else r * 0.45
        pts.append((cx + rr * math.cos(ang), cy + rr * math.sin(ang)))
    d.polygon(pts, fill=fill)


def tsize(d, text, f):
    b = d.textbbox((0, 0), text, font=f)
    return b[2] - b[0], b[3] - b[1]


def spaced(d, xy, text, f, fill, spacing, anchor_center=False):
    widths = [tsize(d, ch, f)[0] if ch != " " else f.size * 0.3 for ch in text]
    total = sum(widths) + spacing * (len(text) - 1)
    x, y = xy
    if anchor_center:
        x -= total / 2
    for ch, wd in zip(text, widths):
        d.text((x, y), ch, font=f, fill=fill)
        x += wd + spacing
    return total


_panel_cache = {}


def panel(key, *args):
    k = (key,) + args
    if k not in _panel_cache:
        _panel_cache[k] = PANELS[key](*args)
    return _panel_cache[k]


def _card(w, h, outline=ACCENT, alpha=225):
    s = SS * 2  # panels are drawn at 2x for crisp warping
    im = Image.new("RGBA", (int(w * s), int(h * s)), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    d.rounded_rectangle([0, 0, im.width - 1, im.height - 1], radius=int(22 * s), fill=(*PANEL, alpha), outline=(*outline, 110), width=int(2 * s))
    return im, d, s


def p_hud(num, title, objective, progress, status, done):
    im, d, s = _card(560, 150, GOLD if done else ACCENT)
    pad = 24 * s
    d.text((pad, 16 * s), f"MISSION {num}", font=font(15 * s / SS, "demi"), fill=ACCENT)
    d.text((pad, 38 * s), title, font=font(30 * s / SS, "demi"), fill=WHITE)
    d.text((pad, 80 * s), objective, font=font(16 * s / SS, "medium"), fill=MUTED)
    by = 118 * s
    d.rounded_rectangle([pad, by, im.width - pad, by + 10 * s], radius=int(5 * s), fill=(255, 255, 255, 40))
    if progress > 0:
        d.rounded_rectangle([pad, by, pad + (im.width - 2 * pad) * min(1, progress), by + 10 * s], radius=int(5 * s), fill=(*(GOLD if done else SUCCESS), 255))
    if status:
        f = font(15 * s / SS, "demi")
        tw, _ = tsize(d, status, f)
        d.text((im.width - pad - tw, 20 * s), status, font=f, fill=GOLD if done else SUCCESS)
    if done:
        for i in range(3):
            draw_star(d, im.width - pad - 14 * s - i * 34 * s, 62 * s, 13 * s, (*GOLD, 255))
    return im


def p_aim(speed, state):
    im, d, s = _card(330, 118, DANGER if state == "collide" else ACCENT)
    pad = 22 * s
    d.text((pad, 14 * s), "AIMING", font=font(14 * s / SS, "demi"), fill=ACCENT)
    d.text((pad, 36 * s), f"Launch speed {speed:.2f}", font=font(24 * s / SS, "demi"), fill=WHITE)
    col, txt = {"bound": (SUCCESS, "Bound orbit"), "collide": (DANGER, "Collision course"), "escape": (GOLD, "Escape trajectory")}[state]
    d.ellipse([pad, 84 * s, pad + 12 * s, 96 * s], fill=(*col, 255))
    d.text((pad + 22 * s, 77 * s), txt, font=font(18 * s / SS, "demi"), fill=col)
    return im


def p_toast(text, tone):
    col = {"success": GOLD, "danger": DANGER, "info": ACCENT, "pink": PINK}[tone]
    s = SS * 2
    f = font(20 * 2, "demi")
    tmp = ImageDraw.Draw(Image.new("RGBA", (10, 10)))
    tw, th = tsize(tmp, text, f)
    im = Image.new("RGBA", (int(tw + 64 * s), int(54 * s)), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    d.rounded_rectangle([0, 0, im.width - 1, im.height - 1], radius=int(27 * s), fill=(*PANEL, 235), outline=(*col, 200), width=int(2 * s))
    d.text((32 * s, (im.height - th) / 2 - 6 * s), text, font=f, fill=col)
    return im


MISSIONS = [
    ("First Orbit", 3), ("Goldilocks", 3), ("Moonshot", 2), ("Gravity Assist", 2), ("Binary Ballet", 1), ("Event Horizon", 0), ("Sandbox", -1)
]


def p_mission_control(press):
    im, d, s = _card(760, 520, ACCENT, 235)
    pad = 30 * s
    spaced(d, (pad, 22 * s), "ORBITARIUM", font(14 * s / SS, "demi"), ACCENT, 4 * s)
    d.text((pad, 44 * s), "Mission Control", font=font(32 * s / SS, "demi"), fill=WHITE)
    d.text((pad + 300 * s, 58 * s), "11 / 18", font=font(17 * s / SS, "demi"), fill=GOLD)
    draw_star(d, pad + 370 * s, 70 * s, 9 * s, (*GOLD, 255))
    # mission list
    ly = 112 * s
    for i, (name, stars) in enumerate(MISSIONS):
        y = ly + i * 54 * s
        sel = i == 0
        d.rounded_rectangle([pad, y, pad + 330 * s, y + 46 * s], radius=int(12 * s), fill=(255, 255, 255, 34 if sel else 14))
        d.text((pad + 16 * s, y + 9 * s), f"{i + 1}", font=font(18 * s / SS, "demi"), fill=ACCENT)
        d.text((pad + 46 * s, y + 9 * s), name, font=font(18 * s / SS, "medium"), fill=WHITE)
        for k in range(3 if stars >= 0 else 0):
            draw_star(d, pad + 300 * s - k * 22 * s, y + 23 * s, 8 * s, (*(GOLD if k < stars else (90, 96, 120)), 255))
    # right column
    rx = pad + 360 * s
    d.text((rx, 112 * s), "Simulation", font=font(19 * s / SS, "demi"), fill=WHITE)
    d.text((rx, 148 * s), "Time warp", font=font(15 * s / SS, "medium"), fill=MUTED)
    d.rounded_rectangle([rx + 110 * s, 158 * s, rx + 330 * s, 164 * s], radius=int(3 * s), fill=(255, 255, 255, 50))
    d.rounded_rectangle([rx + 110 * s, 158 * s, rx + 200 * s, 164 * s], radius=int(3 * s), fill=(*ACCENT, 255))
    d.ellipse([rx + 190 * s, 151 * s, rx + 210 * s, 171 * s], fill=(255, 255, 255, 255))
    for j, (lab, on) in enumerate([("Orbit trails", True), ("Trajectory prediction", True), ("Spatial sound", True)]):
        y = 190 * s + j * 40 * s
        d.text((rx, y), lab, font=font(15 * s / SS, "medium"), fill=MUTED)
        d.rounded_rectangle([rx + 280 * s, y + 2 * s, rx + 330 * s, y + 26 * s], radius=int(12 * s), fill=(*(SUCCESS if on else (80, 80, 90)), 255))
        d.ellipse([rx + 306 * s, y + 4 * s, rx + 326 * s, y + 24 * s], fill=(255, 255, 255, 255))
    d.text((rx, 330 * s), "Immersion", font=font(19 * s / SS, "demi"), fill=WHITE)
    for j, lab in enumerate(["In my room", "Deep space"]):
        x = rx + j * 170 * s
        hot = press == j
        d.rounded_rectangle([x, 370 * s, x + 158 * s, 418 * s], radius=int(24 * s), fill=(*((ACCENT if hot else (60, 70, 100))), 255 if hot else 200))
        f = font(17 * s / SS, "demi")
        tw, th = tsize(d, lab, f)
        d.text((x + (158 * s - tw) / 2, 381 * s), lab, font=f, fill=(10, 14, 28) if hot else WHITE)
    d.rounded_rectangle([rx, 436 * s, rx + 328 * s, 484 * s], radius=int(24 * s), fill=(60, 70, 100, 200))
    f = font(17 * s / SS, "demi")
    tw, _ = tsize(d, "Show orrery", f)
    d.text((rx + (328 * s - tw) / 2, 447 * s), "Show orrery", font=f, fill=WHITE)
    return im


# panel-local (u, v) of the "Deep space" button centre, for aiming the controller ray at it
MC_DEEP_SPACE_UV = ((30 + 360 + 170 + 79) / 760, (394) / 520)

COPILOT_TOOLS = [
    "describe_system", "describe_current_view", "inspect_body", "simulate_launch", "search_launch_solutions",
    "propose_launch", "withdraw_proposal", "focus_body", "set_time_scale", "load_mission",
]


def p_copilot(held, states, items, log):
    """Mission Copilot panel: tool rail (lit = available, gold = running), transcript, shared log."""
    im, d, s = _card(400, 486, GOLD if any(st == 2 for st in states) else ACCENT, 250)
    pad = 18 * s
    d.text((pad, 14 * s), "Mission Copilot", font=font(22 * s / SS, "demi"), fill=WHITE)
    f = font(12 * s / SS, "medium")
    tw = tsize(d, "on-device planner", f)[0]
    d.text((im.width - pad - tw, 22 * s), "on-device planner", font=f, fill=MUTED)
    y = 48 * s
    if held:
        txt = "TIME HELD FOR THE COPILOT"
        ft = font(11 * s / SS, "demi")
        tw = tsize(d, txt, ft)[0]
        d.rounded_rectangle([pad, y, pad + tw + 22 * s, y + 20 * s], radius=int(10 * s), fill=(*ACCENT, 40))
        d.text((pad + 11 * s, y + 3 * s), txt, font=ft, fill=ACCENT)
    y = 76 * s
    d.text((pad, y), "TOOLS", font=font(10 * s / SS, "demi"), fill=MUTED)
    y += 16 * s
    cw = (im.width - 2 * pad - 6 * s) / 2
    fm = font(11 * s / SS, "medium")
    for k, (name, st) in enumerate(zip(COPILOT_TOOLS, states)):
        cx, cy = pad + (k % 2) * (cw + 6 * s), y + (k // 2) * 23 * s
        col = GOLD if st == 2 else (ACCENT if st == 1 else (90, 96, 120))
        d.rounded_rectangle([cx, cy, cx + cw, cy + 19 * s], radius=int(7 * s), fill=(*col, 70 if st == 2 else 20), outline=(*col, 230 if st == 2 else 90), width=int(1.5 * s))
        d.ellipse([cx + 7 * s, cy + 7 * s, cx + 12 * s, cy + 12 * s], fill=(*col, 255))
        d.text((cx + 17 * s, cy + 2 * s), name, font=fm, fill=(*col, 255 if st else 170))
    y += 5 * 23 * s + 8 * s
    d.line([(pad, y), (im.width - pad, y)], fill=(255, 255, 255, 30), width=int(1 * s))
    # transcript: newest at the bottom of its box
    top, bottom = y + 8 * s, 392 * s
    blocks = []
    for kind, text, extra in items:
        if kind == "user":
            fnt = font(14 * s / SS, "medium")
            lines = wrap(d, text, fnt, 250 * s)
            blocks.append(("user", lines, fnt, None))
        elif kind == "agent":
            fnt = font(13.5 * s / SS, "medium")
            lines = wrap(d, text, fnt, 330 * s)
            blocks.append(("agent", lines, fnt, None))
        else:
            fnt = font(11 * s / SS, "medium")
            head = text
            lines = [head] + (wrap(d, extra, fnt, 340 * s) if extra else [])
            blocks.append(("tool", lines, fnt, extra))
    hts = []
    for kind, lines, fnt, extra in blocks:
        lh = fnt.size * 1.32
        hts.append(lh * len(lines) + (14 * s if kind != "tool" else 4 * s))
    yy = bottom
    placed = []
    for blk, h in zip(reversed(blocks), reversed(hts)):
        yy -= h + 6 * s
        if yy < top:
            break
        placed.append((yy, blk, h))
    for yy, (kind, lines, fnt, extra), h in placed:
        lh = fnt.size * 1.32
        if kind == "user":
            wmax = max(tsize(d, l, fnt)[0] for l in lines)
            x0 = im.width - pad - wmax - 20 * s
            d.rounded_rectangle([x0, yy, im.width - pad, yy + h], radius=int(12 * s), fill=(255, 255, 255, 34))
            for i, l in enumerate(lines):
                d.text((x0 + 10 * s, yy + 5 * s + i * lh), l, font=fnt, fill=WHITE)
        elif kind == "agent":
            d.rounded_rectangle([pad, yy, im.width - pad, yy + h], radius=int(12 * s), fill=(*ACCENT, 34))
            for i, l in enumerate(lines):
                d.text((pad + 10 * s, yy + 5 * s + i * lh), l, font=fnt, fill=WHITE)
        else:
            run = extra is None
            dc = GOLD if run else SUCCESS
            d.ellipse([pad + 2 * s, yy + 5 * s, pad + 9 * s, yy + 12 * s], fill=(*dc, 255) if run else None, outline=(*dc, 255), width=int(1.5 * s))
            for i, l in enumerate(lines):
                col = GOLD if (i == 0 and run) else (MUTED if i else (200, 210, 230))
                d.text((pad + 15 * s, yy + i * lh), l, font=fnt, fill=col)
    # shared activity log
    y = 400 * s
    d.line([(pad, y - 4 * s), (im.width - pad, y - 4 * s)], fill=(255, 255, 255, 30), width=int(1 * s))
    d.text((pad, y), "ACTIVITY", font=font(10 * s / SS, "demi"), fill=MUTED)
    for k, (actor, text) in enumerate(log[-3:]):
        ly = y + 16 * s + k * 21 * s
        col = GOLD if actor == "Copilot" else ACCENT
        d.rounded_rectangle([pad, ly, pad + 62 * s, ly + 17 * s], radius=int(6 * s), fill=(*col, 50))
        ft = font(11 * s / SS, "demi")
        tw = tsize(d, actor, ft)[0]
        d.text((pad + 31 * s - tw / 2, ly + 1 * s), actor, font=ft, fill=col)
        d.text((pad + 70 * s, ly + 1 * s), text, font=font(12 * s / SS, "medium"), fill=WHITE)
    return im


def p_plan(desc, verdict, press):
    im, d, s = _card(350, 166, GOLD, 238)
    pad = 18 * s
    d.text((pad, 14 * s), "PLAN #1  ·  DOTTED GOLD PATH", font=font(12 * s / SS, "demi"), fill=GOLD)
    d.text((pad, 34 * s), desc, font=font(15 * s / SS, "medium"), fill=WHITE)
    d.text((pad, 58 * s), verdict, font=font(14 * s / SS, "demi"), fill=SUCCESS)
    d.text((pad, 80 * s), "Waiting for you. The Copilot can't launch.", font=font(12 * s / SS, "medium"), fill=MUTED)
    for j, lab in enumerate(["Accept", "Reject"]):
        x = pad + j * 160 * s
        hot = press and j == 0
        col = SUCCESS if j == 0 else (60, 70, 100)
        d.rounded_rectangle([x, 112 * s, x + 148 * s, 150 * s], radius=int(19 * s), fill=(*(SUCCESS if hot else col), 255 if hot else (90 if j == 0 else 200)), outline=(*col, 255), width=int(2 * s))
        f = font(16 * s / SS, "demi")
        tw = tsize(d, lab, f)[0]
        d.text((x + (148 * s - tw) / 2, 120 * s), lab, font=f, fill=(10, 14, 28) if hot else WHITE)
    return im


def p_counter(n, wins):
    im, d, s = _card(300, 84, GOLD, 230)
    pad = 18 * s
    d.text((pad, 12 * s), "SEARCHING REAL N-BODY ROLLOUTS", font=font(11 * s / SS, "demi"), fill=GOLD)
    d.text((pad, 30 * s), f"{n:,} launches simulated", font=font(19 * s / SS, "demi"), fill=WHITE)
    d.ellipse([pad, 64 * s, pad + 9 * s, 73 * s], fill=(*DANGER, 255))
    d.text((pad + 14 * s, 59 * s), "hits a body", font=font(12 * s / SS, "medium"), fill=MUTED)
    d.ellipse([pad + 100 * s, 64 * s, pad + 109 * s, 73 * s], fill=(150, 155, 175, 255))
    d.text((pad + 114 * s, 59 * s), "escapes / misses", font=font(12 * s / SS, "medium"), fill=MUTED)
    if wins:
        d.text((im.width - pad - 70 * s, 59 * s), f"{wins} wins", font=font(12 * s / SS, "demi"), fill=SUCCESS)
    return im


PANELS = {"hud": p_hud, "aim": p_aim, "toast": p_toast, "mc": p_mission_control, "copilot": p_copilot, "plan": p_plan, "counter": p_counter}


# ------------------------------------------------------------------------------------------------
# 2D overlay helpers
# ------------------------------------------------------------------------------------------------
def label(fr, p, text, dx, dy, alpha=1.0, color=WHITE):
    if alpha <= 0.01:
        return
    x, y, z = fr.cam.project(p)
    if z < 0.05:
        return
    d = fr.over()
    lx, ly = x + dx * SS, y + dy * SS
    a = int(255 * alpha)
    d.line([(x, y), (lx, ly)], fill=(255, 255, 255, int(160 * alpha)), width=int(1.5 * SS))
    d.ellipse([x - 4 * SS, y - 4 * SS, x + 4 * SS, y + 4 * SS], fill=(*ACCENT, a))
    f = font(19, "demi")
    tw, th = tsize(d, text, f)
    bx0 = lx if dx >= 0 else lx - tw - 28 * SS
    d.rounded_rectangle([bx0, ly - 20 * SS, bx0 + tw + 28 * SS, ly + 18 * SS], radius=int(19 * SS), fill=(*PANEL, int(215 * alpha)), outline=(*color, int(140 * alpha)), width=int(1.5 * SS))
    d.text((bx0 + 14 * SS, ly - 14 * SS), text, font=f, fill=(*color, a))


def screen_img(fr, img, x, y, alpha=1.0, scale=None):
    """Paste a panel image in screen space; (x, y) in final-output pixels (top-left)."""
    if alpha <= 0.01:
        return
    s = scale or (1 / 2)
    im = img.resize((max(1, int(img.width * s)), max(1, int(img.height * s))), Image.LANCZOS)
    if alpha < 1:
        r, g, b, a = im.split()
        im = Image.merge("RGBA", (r, g, b, a.point(lambda v: int(v * alpha))))
    X, Y = int(x * SS), int(y * SS)
    if X < 0 or Y < 0 or X + im.width > RW or Y + im.height > RH:
        return
    fr.over_img().alpha_composite(im, (X, Y))


def ray(fr, target, alpha, pinch=False):
    if alpha <= 0.01:
        return
    x, y, z = fr.cam.project(target)
    if z < 0.05:
        return
    sx, sy = RW * 0.875, RH * 0.80
    d, g = fr.over(), fr.add()
    n = 24
    for i in range(n):
        t0, t1 = i / n, (i + 1) / n
        p0 = (lerp(sx, x, t0), lerp(sy, y, t0))
        p1 = (lerp(sx, x, t1), lerp(sy, y, t1))
        a = alpha * (0.15 + 0.85 * t1)
        d.line([p0, p1], fill=(230, 250, 255, int(200 * a)), width=int(3 * SS))
        g.line([p0, p1], fill=tuple(int(c * a * 0.25) for c in ACCENT), width=int(12 * SS))
    rr = (7 if pinch else 10) * SS
    d.ellipse([x - rr, y - rr, x + rr, y + rr], outline=(255, 255, 255, int(255 * alpha)), width=int(3 * SS))
    d.ellipse([x - 3 * SS, y - 3 * SS, x + 3 * SS, y + 3 * SS], fill=(255, 255, 255, int(255 * alpha)))
    controller(fr, sx, sy, x, y, alpha, pinch)


def controller(fr, sx, sy, tx, ty, alpha, pinch):
    """Stylised 6DoF controller: graphite grip, tracking ring, trigger LED; the ray leaves its tip."""
    fr.flush()
    ux, uy = tx - sx, ty - sy
    n = math.hypot(ux, uy) or 1.0
    ux, uy = ux / n, uy / n
    vx, vy = -uy, ux
    k = SS
    L, Wd = 150 * k, 30 * k
    d = fr.over()

    def cap(ox, oy, length, w0, w1, steps=18):
        pts = []
        for i in range(steps + 1):
            t = i / steps
            w = lerp(w0, w1, t)
            pts.append((ox - ux * length * t + vx * w, oy - uy * length * t + vy * w))
        for i in range(steps, -1, -1):
            t = i / steps
            w = lerp(w0, w1, t)
            pts.append((ox - ux * length * t - vx * w, oy - uy * length * t - vy * w))
        return pts

    A = int(255 * alpha)
    tipx, tipy = sx + ux * 6 * k, sy + uy * 6 * k
    # grip body with a lit edge
    d.polygon(cap(tipx, tipy, L, Wd * 0.75, Wd), fill=(30, 33, 42, A))
    d.polygon(cap(tipx + vx * 4 * k, tipy + vy * 4 * k, L * 0.95, Wd * 0.38, Wd * 0.52), fill=(52, 57, 70, A))
    d.line([(tipx + vx * Wd * 0.7, tipy + vy * Wd * 0.7), (tipx - ux * L + vx * Wd * 0.95, tipy - uy * L + vy * Wd * 0.95)],
           fill=(120, 130, 150, int(180 * alpha)), width=int(2 * k))
    # tracking ring around the head
    cx, cy = sx - ux * 22 * k, sy - uy * 22 * k
    rx, ry = 58 * k, 30 * k
    ang = math.atan2(uy, ux)
    ring = [(cx + math.cos(a) * rx * math.cos(ang + math.pi / 2) - math.sin(a) * ry * math.sin(ang + math.pi / 2),
             cy + math.cos(a) * rx * math.sin(ang + math.pi / 2) + math.sin(a) * ry * math.cos(ang + math.pi / 2))
            for a in np.linspace(0, 2 * math.pi, 64)]
    d.line(ring, fill=(26, 28, 36, A), width=int(11 * k), joint="curve")
    d.line(ring[8:30], fill=(98, 108, 128, int(220 * alpha)), width=int(4 * k), joint="curve")
    glow = ACCENT if pinch else (90, 110, 140)
    d.line(ring[34:58], fill=(*glow, int((230 if pinch else 120) * alpha)), width=int(3 * k), joint="curve")
    # emitter tip / trigger LED
    d.ellipse([tipx - 6 * k, tipy - 6 * k, tipx + 6 * k, tipy + 6 * k], fill=(*ACCENT, A))
    fr.flush()
    add_glow(fr, tipx, tipy, 18 * k, ACCENT, (0.7 if pinch else 0.4) * alpha)


def arrow(fr, p, vec, color, alpha=1.0, width=3.0):
    x0, y0, z0 = fr.cam.project(p)
    x1, y1, z1 = fr.cam.project(np.asarray(p) + np.asarray(vec))
    if z0 < 0.05 or z1 < 0.05:
        return
    d = fr.over()
    a = int(255 * alpha)
    d.line([(x0, y0), (x1, y1)], fill=(*color, a), width=int(width * SS))
    ang = math.atan2(y1 - y0, x1 - x0)
    hl = 14 * SS
    for s in (2.6, -2.6):
        d.line([(x1, y1), (x1 + hl * math.cos(ang + s), y1 + hl * math.sin(ang + s))], fill=(*color, a), width=int(width * SS))


def wrap(d, text, f, maxw):
    words, lines, cur = text.split(), [], ""
    for w_ in words:
        t = (cur + " " + w_).strip()
        if tsize(d, t, f)[0] > maxw and cur:
            lines.append(cur)
            cur = w_
        else:
            cur = t
    if cur:
        lines.append(cur)
    return lines


def caption(fr, text, alpha):
    if not text or alpha <= 0.01:
        return
    d = fr.over()
    f = font(25, "medium")
    lines = wrap(d, text, f, 1040 * SS)
    lh = 36 * SS
    tw = max(tsize(d, l, f)[0] for l in lines)
    bh = lh * len(lines) + 22 * SS
    cx, by = RW / 2, RH - 34 * SS - bh
    d.rounded_rectangle([cx - tw / 2 - 26 * SS, by, cx + tw / 2 + 26 * SS, by + bh], radius=int(20 * SS), fill=(6, 8, 18, int(190 * alpha)))
    for i, l in enumerate(lines):
        lw = tsize(d, l, f)[0]
        d.text((cx - lw / 2, by + 8 * SS + i * lh), l, font=f, fill=(255, 255, 255, int(255 * alpha)))


def header(fr, text, alpha, sub=None, sub2=None):
    if alpha <= 0.01:
        return
    d = fr.over()
    a = int(255 * alpha)
    spaced(d, (48 * SS, 36 * SS), text, font(15, "demi"), (*ACCENT, a), 3.5 * SS)
    d.line([(48 * SS, 64 * SS), (100 * SS, 64 * SS)], fill=(*ACCENT, a), width=int(2 * SS))
    if sub:
        d.text((48 * SS, 74 * SS), sub, font=font(34, "demi"), fill=(255, 255, 255, a))
    if sub2:
        d.text((48 * SS, 124 * SS), sub2, font=font(19, "medium"), fill=(*MUTED, a))


def title_block(fr, title, sub, small, alpha_t, alpha_s, alpha_small, y=210):
    d = fr.over()
    if alpha_t > 0:
        spaced(d, (RW / 2, y * SS), title, font(92, "heavy"), (255, 255, 255, int(255 * alpha_t)), 14 * SS, anchor_center=True)
    if alpha_s > 0:
        f = font(30, "medium")
        tw = tsize(d, sub, f)[0]
        d.text((RW / 2 - tw / 2, (y + 128) * SS), sub, font=f, fill=(*MUTED, int(255 * alpha_s)))
    if alpha_small > 0:
        spaced(d, (RW / 2, (y + 180) * SS), small, font(15, "demi"), (*ACCENT, int(255 * alpha_small)), 3 * SS, anchor_center=True)


def room(fr, alpha=1.0):
    """Passthrough-style room: floor grid + table."""
    if alpha <= 0.01:
        return
    top = 0.75
    x0, x1, z0, z1 = -0.95, 0.95, -0.62, 0.62
    def P(x, y, z):
        px, py, pz = fr.cam.project(np.array([x, y, z]))
        return (float(px), float(py))
    fr.flush()
    d = fr.over()
    a = int(255 * alpha)
    for lx in (x0 + 0.06, x1 - 0.1):
        for lz in (z0 + 0.06, z1 - 0.1):
            for (ax, az), shade in (((0, 0), 26), ((0.04, 0), 20)):
                d.polygon([P(lx + ax, 0, lz + az), P(lx + ax + (0.04 if ax == 0 else 0), 0, lz + 0.04), P(lx + ax + (0.04 if ax == 0 else 0), top - 0.05, lz + 0.04), P(lx + ax, top - 0.05, lz + az)], fill=(shade + 8, shade, shade - 4, a))
    d.polygon([P(x0, top - 0.05, z1), P(x1, top - 0.05, z1), P(x1, top, z1), P(x0, top, z1)], fill=(38, 30, 26, a))
    d.polygon([P(x1, top - 0.05, z0), P(x1, top - 0.05, z1), P(x1, top, z1), P(x1, top, z0)], fill=(30, 24, 21, a))
    d.polygon([P(x0, top - 0.05, z0), P(x0, top - 0.05, z1), P(x0, top, z1), P(x0, top, z0)], fill=(30, 24, 21, a))
    fr.flush()
    table_top(fr, top, x0, x1, z0, z1, alpha)
    d = fr.over()
    d.line([P(x0, top, z1), P(x1, top, z1)], fill=(150, 120, 96, a), width=int(2 * SS))
    fr.flush()


def table_top(fr, top, x0, x1, z0, z1, alpha):
    """Per-pixel walnut table top: planks, grain, a soft room light and the orrery's warm glow."""
    corners = np.array([[x, top, z] for x in (x0, x1) for z in (z0, z1)])
    px, py, pz = fr.cam.project(corners)
    if np.any(pz < 0.05):
        return
    gx0, gx1 = max(0, int(px.min())), min(RW, int(px.max()) + 2)
    gy0, gy1 = max(0, int(py.min())), min(RH, int(py.max()) + 2)
    if gx0 >= gx1 or gy0 >= gy1:
        return
    f = fr.cam.f
    yy, xx = np.mgrid[gy0:gy1, gx0:gx1].astype(np.float32)
    dc = np.stack([(xx + 0.5 - RW / 2) / f, -(yy + 0.5 - RH / 2) / f, np.ones_like(xx)], -1)
    dw = dc @ fr.cam.R.astype(np.float32)
    dy = np.where(np.abs(dw[..., 1]) < 1e-5, -1e-5, dw[..., 1])
    s = (top - fr.cam.eye[1]) / dy
    hx = fr.cam.eye[0] + s * dw[..., 0]
    hz = fr.cam.eye[2] + s * dw[..., 2]
    inside = (s > 0.05) & (hx >= x0) & (hx <= x1) & (hz >= z0) & (hz <= z1)
    if not inside.any():
        return
    plank = np.floor((hz - z0) / 0.155)
    warp = vnoise(np.stack([hx * 2.5, hz * 22.0, plank * 3.1], -1))
    grain = 0.5 + 0.5 * np.sin(hz * 260.0 + warp * 9.0 + plank * 2.0)
    fine = vnoise(np.stack([hx * 40.0, hz * 400.0, plank], -1))
    base = np.array([88, 62, 44], np.float32) * (0.9 + 0.1 * np.sin(plank * 1.7))[..., None]
    wood = base * (0.78 + 0.16 * grain + 0.1 * fine)[..., None]
    seam = np.exp(-((((hz - z0) / 0.155 - plank) * 0.155 - 0.0) / 0.0025) ** 2)
    wood = wood * (1 - 0.45 * seam)[..., None]
    room_l = 0.8 + 0.35 * np.exp(-((hx + 0.3) ** 2 + (hz + 0.2) ** 2) / 0.6)
    warm = np.exp(-(hx**2 + hz**2) / 0.06) * 0.55
    rgb = wood * room_l[..., None] + np.array([255, 190, 110], np.float32) * warm[..., None] * 0.5
    edge = np.minimum.reduce([hx - x0, x1 - hx, hz - z0, z1 - hz])
    a = (inside * np.clip(edge / 0.004, 0, 1) * alpha)[..., None]
    fr.c[gy0:gy1, gx0:gx1] = fr.c[gy0:gy1, gx0:gx1] * (1 - a) + rgb * a


def volume_box(fr, c, half, alpha):
    if alpha <= 0.01:
        return
    c, h = np.asarray(c, float), np.asarray(half, float)
    corners = [c + h * np.array([sx, sy, sz]) for sx in (-1, 1) for sy in (-1, 1) for sz in (-1, 1)]
    edges = [(a, b) for a in range(8) for b in range(a + 1, 8) if bin(a ^ b).count("1") == 1]
    for a, b in edges:
        polyline(fr, [corners[a], corners[b]], (200, 240, 255), 1.4, 0.22 * alpha)
    for i, p in enumerate(corners):
        for axis in range(3):
            q = p.copy()
            q[axis] -= np.sign(p[axis] - c[axis]) * min(0.07, h[axis] * 0.3)
            polyline(fr, [p, q], ACCENT, 3.2, 0.95 * alpha)
    polyline(fr, ring_pts((c[0], c[1] - h[1] + 0.002, c[2]), min(h[0], h[2]) * 0.92, 120), ACCENT, 2.0, 0.25 * alpha, glow=True)


# ------------------------------------------------------------------------------------------------
# Frame spec rendering (runs in worker processes)
# ------------------------------------------------------------------------------------------------
SPECS = []


_GRAIN = np.random.default_rng(3).normal(0, 1, (RH, RW)).astype(np.float32)
_yy, _xx = np.mgrid[0:RH, 0:RW].astype(np.float32)
_VIGN = (1 - 0.28 * (((_xx - RW / 2) / (RW / 2)) ** 2 + ((_yy - RH / 2) / (RH / 2)) ** 2) ** 1.4)[..., None]
del _yy, _xx


def _blur(img, factor, radius):
    from PIL import ImageFilter

    h, w = img.shape[:2]
    small = Image.fromarray(np.clip(img, 0, 255).astype(np.uint8)).resize((w // factor, h // factor), Image.BILINEAR)
    small = small.filter(ImageFilter.GaussianBlur(radius))
    return np.asarray(small.resize((w, h), Image.BILINEAR), np.float32)


def film(c, space):
    """Camera response for the 3D layer: HDR bloom, highlight roll-off, vignette, fine grain."""
    bright = np.maximum(c - 170.0, 0) * 1.6
    if bright.max() > 1:
        c = c + _blur(bright, 4, 3) * 0.55 + _blur(bright, 8, 8) * 0.45
    knee = 205.0
    c = np.where(c > knee, knee + 50.0 * (1 - np.exp(-(c - knee) / 50.0)), c)
    c = c * _VIGN
    shift = int(FRAME_T * 977) % 97
    c = c + np.roll(_GRAIN, shift * 7, axis=1)[..., None] * (1.6 + 1.2 * space)
    return c


def frame_cam(i, sp):
    eye, tgt, fov = sp["cam"]
    ra = sp.get("room", 0.0)
    if ra > 0:  # head-mounted camera: a little natural sway in passthrough shots
        t = i / FPS
        eye = np.asarray(eye, float) + ra * np.array([0.006 * math.sin(t * 0.9) + 0.003 * math.sin(t * 2.3), 0.004 * math.sin(t * 1.3 + 1), 0.004 * math.sin(t * 0.7 + 2)])
    return np.asarray(eye, float), np.asarray(tgt, float), float(fov)


# ------------------------------------------------------------------------------------------------
# Path-traced layer (Mitsuba 3, see pathtrace.py): table, planets, rings, shadows, light pools
# ------------------------------------------------------------------------------------------------
PT_DIR = os.path.join(TMP, "orbitarium_pt")
PT_SPP = 32
PT_ON = False
PT_VERSION = 3  # bump when pathtrace.py changes so cached frames are re-traced
PT_RGB, PT_A = None, None
PT_KINDS = ("planet", "giant", "moon", "asteroid", "hole")


def pt_key(i, sp):
    if not PT_ON:
        return None
    table = sp.get("table", 0.0)
    if table <= 0.01 and not any(b["kind"] in PT_KINDS for b in sp["bodies"]):
        return None
    import hashlib
    eye, tgt, fov = frame_cam(i, sp)
    h = hashlib.sha1(np.asarray([*eye, *tgt, fov, table, sp.get("room", 0.0), round(i / FPS, 3), PT_SPP, PT_VERSION], np.float64).tobytes())
    for b in sp["bodies"]:
        h.update(b["kind"].encode())
        h.update(np.asarray([*b["p"], b["r"], *b["color"]], np.float64).tobytes())
    return h.hexdigest()[:20]


def pathtrace_frames(idx):
    """Path-trace every frame in idx that needs it (cached by content hash)."""
    from pathtrace import PathTracer
    load_textures()
    os.makedirs(PT_DIR, exist_ok=True)
    todo = []
    for i in idx:
        k = pt_key(i, SPECS[i])
        if k and not os.path.exists(os.path.join(PT_DIR, k + ".png")):
            todo.append((i, k))
    if not todo:
        return
    pt = PathTracer(ASSETS, os.path.join(PT_DIR, "assets"), W, H, ROOM_U_OFF, SPACE_U_OFF, RING_N)
    print(f"Path tracing {len(todo)} frames at {PT_SPP} spp…", flush=True)
    for n, (i, k) in enumerate(todo):
        sp = SPECS[i]
        eye, tgt, fov = frame_cam(i, sp)
        img = pt.render(eye, tgt, fov, sp["bodies"], sp.get("table", 0.0), sp.get("room", 0.0), i / FPS, PT_SPP, body_texture)
        Image.fromarray(img, "RGBA").save(os.path.join(PT_DIR, k + ".png"), compress_level=1)
        if (n + 1) % 100 == 0:
            print(f"  traced {n + 1}/{len(todo)}", flush=True)


def load_pt(i, sp):
    global PT_RGB, PT_A
    PT_RGB = PT_A = None
    k = pt_key(i, sp)
    if not k or not os.path.exists(os.path.join(PT_DIR, k + ".png")):
        return False
    im = Image.open(os.path.join(PT_DIR, k + ".png")).resize((RW, RH), Image.BICUBIC)
    arr = np.asarray(im, np.float32)
    PT_RGB, PT_A = arr[..., :3], arr[..., 3:4] / 255.0
    return True


def render(i):
    global FRAME_T, ROOM_LIGHT
    FRAME_T = i / FPS
    backgrounds()
    sp = SPECS[i]
    sa, ra = sp.get("space", 0.0), sp.get("room", 0.0)
    ROOM_LIGHT = float(ra)
    eye, tgt, fov = frame_cam(i, sp)
    fr = Frame(Cam(eye, tgt, fov))
    have_pt = load_pt(i, sp)
    if ra > 0:
        fr.c += room_backdrop(fr) * ra
    if sa > 0:
        fr.c += space_backdrop(fr) * sa
        draw_starfield(fr, sa * 0.45)
    if have_pt and sp.get("table", 0) > 0.01:
        a = PT_A * sp["table"]
        fr.c = fr.c * (1 - a) + PT_RGB * a
    elif sp.get("table", 0) > 0:
        room(fr, sp["table"])
    if sp.get("volume"):
        volume_box(fr, *sp["volume"])
    for r in sp["rings"]:
        polyline(fr, ring_pts(r["c"], r["r"], 160), r["color"], r.get("width", 2), r["alpha"], glow=r.get("glow", False), dash=r.get("dash", False))
    for l in sp["lines"]:
        polyline(fr, l["pts"], l["color"], l.get("width", 2), l.get("alpha", 1), fade=l.get("fade", False), glow=l.get("glow", False), dash=l.get("dash", False))
    fr.flush()
    draw_bodies(fr, sp["bodies"])
    for fx in sp["flashes"]:
        x, y, z = fr.cam.project(fx["p"])
        if z > 0.05:
            rad = fr.cam.f * fx["r"] / z
            add_glow(fr, x, y, rad, fx.get("color", (255, 230, 180)), fx["a"] * 1.3)
            add_annulus(fr, x, y, rad * 1.6, rad * 0.12, fx.get("color", (255, 230, 180)), fx["a"] * 0.8)
    fr.flush()
    fr.c = film(fr.c, sa)
    for a in sp["arrows"]:
        arrow(fr, a["p"], a["v"], a["color"], a.get("alpha", 1))
    for pn in sp["panels"]:
        panel3d(fr, panel(*pn["img"]), pn["c"], pn["right"], pn["up"], pn["w"], pn["h"], pn.get("alpha", 1))
    for lb in sp["labels"]:
        label(fr, lb["p"], lb["text"], lb["dx"], lb["dy"], lb["alpha"], lb.get("color", WHITE))
    if sp.get("ray"):
        ray(fr, sp["ray"]["p"], sp["ray"]["alpha"], sp["ray"].get("pinch", False))
    for s2 in sp["screen"]:
        screen_img(fr, panel(*s2["img"]), s2["x"], s2["y"], s2.get("alpha", 1))
    if sp.get("diagram") is not None:
        diagram(fr, sp["diagram"])
    if sp.get("bullets"):
        bullets(fr, *sp["bullets"])
    if sp.get("title"):
        title_block(fr, *sp["title"])
    if sp.get("header"):
        header(fr, *sp["header"])
    if sp.get("credit"):
        text, a = sp["credit"]
        if a > 0.01:
            d = fr.over()
            f = font(14, "medium")
            tw = tsize(d, text, f)[0]
            d.text((RW / 2 - tw / 2, RH - 40 * SS), text, font=f, fill=(*MUTED, int(200 * a)))
    caption(fr, *sp.get("caption", ("", 0)))
    fr.flush()
    fr.c *= sp.get("fade", 1.0)
    img = Image.fromarray(np.clip(fr.c, 0, 255).astype(np.uint8)).resize((W, H), Image.LANCZOS)
    img.save(os.path.join(FRAMES, f"f{i:05d}.png"), compress_level=1)
    return i


def bullets(fr, items, x, y, extra=None):
    d = fr.over()
    for k, (text, a) in enumerate(items):
        if a <= 0.01:
            continue
        yy = (y + k * 64) * SS
        xx = (x - 24 * (1 - a)) * SS
        d.ellipse([xx, yy + 10 * SS, xx + 12 * SS, yy + 22 * SS], fill=(*ACCENT, int(255 * a)))
        d.text((xx + 26 * SS, yy), text, font=font(23, "medium"), fill=(255, 255, 255, int(255 * a)))
    if extra:
        text, a = extra
        if a > 0.01:
            d.text((x * SS, (y + len(items) * 64 + 14) * SS), text, font=font(18, "demi"), fill=(*SUCCESS, int(255 * a)))


DIAG_BOXES = [
    ("NBodySimulator", "Leapfrog · 240 Hz · merges", (250, 268), 0.4),
    ("OrbitEngine", "Rules · proposals · activity log", (640, 268), 1.2),
    ("OrbitTickSystem", "ECS · once per frame", (1030, 268), 2.0),
    ("Orrery", "Volumetric window", (250, 462), 3.2),
    ("Mission Control", "Planar window · Copilot panel", (640, 462), 3.5),
    ("Cosmos", "Immersive Stage", (1030, 462), 3.8),
    ("Mission Copilot", "App-registered tools only", (640, 128), 4.6),
]
DIAG_LINKS = [(0, 1, 0.9), (1, 2, 1.7), (2, 3, 2.9), (2, 4, 2.9), (2, 5, 2.9), (6, 1, 5.1)]
DIAG_CHIPS = [("48 unit tests", 6.9), ("Copilot plans verified in-engine", 7.4), ("100% procedural 3D + audio", 7.9), ("PICO Spatial SDK 6.3.4 · Kotlin", 8.4)]


def diagram(fr, t):
    d, g = fr.over(), fr.add()
    bw, bh = 300, 96
    for a, b, t0 in DIAG_LINKS:
        p = ease((t - t0) / 0.6)
        if p <= 0:
            continue
        (ax, ay), (bx, by) = DIAG_BOXES[a][2], DIAG_BOXES[b][2]
        if ay == by:
            x0, y0, x1, y1 = ax + bw / 2, ay, bx - bw / 2, by
        else:
            x0, y0, x1, y1 = ax, ay + bh / 2, bx, by - bh / 2
        xe, ye = lerp(x0, x1, p), lerp(y0, y1, p)
        d.line([(x0 * SS, y0 * SS), (xe * SS, ye * SS)], fill=(*ACCENT, 230), width=int(3 * SS))
        g.line([(x0 * SS, y0 * SS), (xe * SS, ye * SS)], fill=(25, 50, 55), width=int(12 * SS))
        # travelling pulse
        if p >= 1:
            q = ((t - t0) * 0.7) % 1.0
            px, py = lerp(x0, x1, q) * SS, lerp(y0, y1, q) * SS
            d.ellipse([px - 6 * SS, py - 6 * SS, px + 6 * SS, py + 6 * SS], fill=(255, 255, 255, 255))
    for name, sub, (cx, cy), t0 in DIAG_BOXES:
        a = ease((t - t0) / 0.5)
        if a <= 0:
            continue
        s = 0.9 + 0.1 * a
        x0, y0 = (cx - bw / 2 * s) * SS, (cy - bh / 2 * s) * SS
        x1, y1 = (cx + bw / 2 * s) * SS, (cy + bh / 2 * s) * SS
        d.rounded_rectangle([x0, y0, x1, y1], radius=int(20 * SS), fill=(*PANEL, int(235 * a)), outline=(*ACCENT, int(170 * a)), width=int(2 * SS))
        f1, f2 = font(25, "demi"), font(16, "medium")
        w1, w2 = tsize(d, name, f1)[0], tsize(d, sub, f2)[0]
        d.text((cx * SS - w1 / 2, (cy - 32) * SS), name, font=f1, fill=(255, 255, 255, int(255 * a)))
        d.text((cx * SS - w2 / 2, (cy + 8) * SS), sub, font=f2, fill=(*MUTED, int(255 * a)))
    x = 640 - (sum(tsize(d, c, font(17, "demi"))[0] / SS + 50 for c, _ in DIAG_CHIPS) + 16 * 3) / 2
    for text, t0 in DIAG_CHIPS:
        a = ease((t - t0) / 0.4)
        f = font(17, "demi")
        tw = tsize(d, text, f)[0] / SS
        if a > 0:
            d.rounded_rectangle([x * SS, 540 * SS, (x + tw + 50) * SS, 582 * SS], radius=int(21 * SS), fill=(*SUCCESS, int(40 * a)), outline=(*SUCCESS, int(220 * a)), width=int(2 * SS))
            d.text(((x + 25) * SS, 547 * SS), text, font=f, fill=(*SUCCESS, int(255 * a)))
        x += tw + 50 + 16


# ------------------------------------------------------------------------------------------------
# Timeline
# ------------------------------------------------------------------------------------------------
NARR = []  # (abs_time, text)
SFX = []  # (abs_time, name, gain)


def base_spec(lt, dur):
    return dict(lt=lt, dur=dur, rings=[], lines=[], bodies=[], flashes=[], panels=[], labels=[], screen=[], arrows=[])


class Flashes:
    def __init__(self):
        self.items = []

    def add(self, p, t, color=(255, 230, 180), size=0.12):
        self.items.append((np.array(p), t, color, size))

    def emit(self, spec, t, view):
        for p, t0, col, size in self.items:
            age = t - t0
            if 0 <= age < 0.8:
                spec["flashes"].append(dict(p=view.w(p), r=(size * (0.5 + age)) * view.scale, a=(1 - age / 0.8) ** 1.5, color=col))


def orbit_cam(center, radius, height, ang, fov=50, tgt_off=(0, 0, 0)):
    c = np.asarray(center, float)
    eye = c + np.array([math.sin(ang) * radius, height, math.cos(ang) * radius])
    return (eye, c + np.asarray(tgt_off, float), fov)


def solar(sim, moon=True):
    sol = sim.add("star", (0, 0, 0), fixed=True)
    out = [sol]
    for i, (r, k) in enumerate([(0.32, "planet"), (0.55, "planet"), (0.92, "giant")]):
        a = i * 2.3
        pos = (math.cos(a) * r, 0.0, math.sin(a) * r)
        out.append(sim.add(k, pos, sim.circ(pos, sol), color=[0x7FD1FF, 0x4D9BFF, 0xE0A46B][i]))
    if moon:
        g = out[-1]
        mp_ = g.p + np.array([0.11, 0, 0])
        rel_v = np.cross(UP, mp_ - g.p)
        rel_v = rel_v / np.linalg.norm(rel_v) * math.sqrt(g.mass / 0.11)
        sim.add("moon", mp_, g.v + rel_v)
    return out


# --- Scene 1: title ---------------------------------------------------------------------------
def s_title(t0, dur, outro=False):
    sim = Sim()
    solar(sim)
    prewarm(sim, 3.0, 0.8)
    view = View((0, 0, 0), 1.0, 1.4)
    specs = []
    if not outro:
        NARR.append((t0 + 1.6, "This is Orbitarium: a solar system you can hold in your hands, built natively for PICO mixed reality."))
    else:
        NARR.append((t0 + 1.0, "Orbitarium. Gravity, in your hands."))
    for i in range(int(dur * FPS)):
        lt = i / FPS
        sim.advance(0.8 / FPS)
        record(sim)
        sp = base_spec(lt, dur)
        sp["space"] = 1.0
        sp["cam"] = orbit_cam((0, 0, 0), 2.9, 1.05, 0.5 + lt * 0.09, 46, (0, 0.42, 0))
        universe(sp, snapshot(sim), view)
        if outro:
            sp["title"] = ("ORBITARIUM", "Gravity, in your hands.", "NATIVE SPATIAL SDK TRACK  ·  BUILD WITH AI: PICO SPACE PROGRAM", ease(lt - 0.3), ease(lt - 1.2), ease(lt - 2.0), 150)
            sp["credit"] = ("Video planet and Milky Way maps: Solar System Scope (CC BY 4.0), based on NASA imagery  ·  Room: Poly Haven (CC0)", ease(lt - 2.4))
        else:
            sp["title"] = ("ORBITARIUM", "A gravity sandbox you can hold in your hands", "PICO SPATIAL SDK  ·  NATIVE KOTLIN  ·  MIXED REALITY", ease(lt - 0.6), ease(lt - 1.4), ease(lt - 2.2), 150)
        specs.append(sp)
    return specs


# --- Scenes 2-4: tabletop ----------------------------------------------------------------------
TABLE = 0.75
VOL_C = np.array([0, TABLE + 0.30, 0])
VOL_H = np.array([0.42, 0.30, 0.42])
ORRERY = View((0, TABLE + 0.14, 0), 0.25, 2.3)
PAD = np.array([0, 0, 0.85])


def hud_panel(sp, num, title, obj, prog, status, done, alpha=1.0):
    sp["panels"].append(dict(img=("hud", num, title, obj, round(prog, 2), status, done), c=(0, TABLE + 0.5, -0.33), right=(1, 0, 0), up=(0, 1, 0), w=0.58, h=0.155, alpha=alpha))


def pad_ring(sp, view, alpha=0.8):
    sp["rings"].append(dict(c=view.w(PAD), r=0.075 * view.scale, color=ACCENT, alpha=alpha, width=2.5, glow=True))


def s_orrery(t0, dur):
    sim = Sim()
    sol = sim.add("star", (0, 0, 0), fixed=True)
    for r, col, k in [(0.38, 0x7FD1FF, "planet"), (0.62, 0x9B7BFF, "planet")]:
        a = r * 9
        pos = (math.cos(a) * r, 0, math.sin(a) * r)
        sim.add(k, pos, sim.circ(pos, sol), color=col)
    padb = sim.add("planet", PAD)
    padb.held = True
    prewarm(sim, 2.5)
    NARR.append((t0 + 0.4, "It starts as a volumetric orrery sitting on your table. Every star and planet is a real 3D object, moved by real Newtonian gravity."))
    specs = []
    for i in range(int(dur * FPS)):
        lt = i / FPS
        sim.advance(1.0 / FPS)
        record(sim)
        sp = base_spec(lt, dur)
        sp["room"], sp["table"] = 1.0, 1.0
        sp["volume"] = (VOL_C, VOL_H, 1.0)
        ang = lerp(-0.55, 0.3, lt / dur)
        sp["cam"] = orbit_cam((0, TABLE + 0.2, 0), 1.35, 0.62, ang, 50, (0, 0.0, 0))
        universe(sp, snapshot(sim), ORRERY)
        pad_ring(sp, ORRERY)
        hud_panel(sp, 1, "First Orbit", "Keep a planet in a stable orbit for 10 s", 0.0, "", False, ease(lt - 0.5))
        sp["header"] = ("01  —  THE ORRERY", window(lt, 0.2, dur - 0.2))
        sp["labels"] += [
            dict(p=VOL_C + VOL_H * np.array([1, 1, 1]), text="Volumetric window", dx=40, dy=-50, alpha=window(lt, 1.5, dur - 0.4)),
            dict(p=ORRERY.w(sol.p), text="Real-time N-body gravity", dx=-120, dy=-150, alpha=window(lt, 3.0, dur - 0.4)),
            dict(p=np.array([-0.29, TABLE + 0.5, -0.33]), text="Spatial HUD panel", dx=-90, dy=-60, alpha=window(lt, 5.0, dur - 0.4)),
            dict(p=ORRERY.w(PAD), text="Launch pad", dx=80, dy=40, alpha=window(lt, 6.5, dur - 0.4)),
        ]
        specs.append(sp)
    return specs


def aim_state(path, collides):
    if collides:
        return "collide"
    far = np.linalg.norm(path[-1]) > 1.6
    return "escape" if far else "bound"


def s_slingshot(t0, dur):
    sim = Sim()
    sol = sim.add("star", (0, 0, 0), fixed=True)
    pos = (0.4, 0, -0.1)
    sim.add("planet", pos, sim.circ(pos, sol), color=0x7FD1FF)
    planet = sim.add("planet", PAD)
    planet.held = True
    prewarm(sim, 2.0)
    NARR.append((t0 + 0.5, "Grab a planet and pull it back, like a slingshot. A live prediction line traces its entire future path."))
    NARR.append((t0 + 8.6, "Let go, and it falls into orbit. Hold it steady, and the mission is complete."))
    final_pull = np.array([1.02 / 4.2, 0, 0.0])
    t_release = 7.0
    specs, flashes = [], Flashes()
    launched, done_at = False, None
    path, coll = None, False
    for i in range(int(dur * FPS)):
        lt = i / FPS
        sp = base_spec(lt, dur)
        pull = np.zeros(3)
        if 2.6 <= lt < t_release:
            k = ease((lt - 2.6) / 3.0)
            sway = 0.55 * math.sin((lt - 2.6) * 2.2) * (1 - ease((lt - 2.6) / 3.6))
            c, s = math.cos(sway), math.sin(sway)
            fp = np.array([final_pull[0] * c - final_pull[2] * s, 0, final_pull[0] * s + final_pull[2] * c])
            pull = fp * k
        if lt >= t_release and not launched:
            launched = True
            planet.held = False
            planet.p = PAD.copy()
            planet.v = -final_pull * 4.2
            SFX.append((t0 + lt, "launch", 0.9))
        sim.advance(1.0 / FPS)
        record(sim)
        snap = snapshot(sim)
        if not launched:
            for b in snap:
                if b["id"] == planet.id:
                    b["p"] = PAD + pull * 0.45
        universe(sp, snap, ORRERY, hl=(planet.id,) if 2.4 <= lt < t_release else ())
        sp["room"], sp["table"] = 1.0, 1.0
        sp["volume"] = (VOL_C, VOL_H, 1.0)
        sp["cam"] = (np.array([0.42, TABLE + 0.5, 0.86]) + np.array([-0.08, 0, -0.08]) * ease(lt / dur), np.array([0.0, TABLE + 0.13, 0.12]), 44)
        pad_ring(sp, ORRERY)
        sp["header"] = ("02  —  SLINGSHOT", window(lt, 0.2, dur - 0.2))
        # aim visuals
        if 2.6 <= lt < t_release and np.linalg.norm(pull) > 0.025:
            if i % 2 == 0 or path is None:
                path, coll = sim.predict(PAD, -pull * 4.2, ignore=planet.id)
            col = DANGER if coll else ACCENT
            sp["lines"].append(dict(pts=ORRERY.w(path), color=col, width=3.0, alpha=0.95, glow=True))
            pw = ORRERY.w(PAD + pull * 0.45)
            for side in (-1, 1):
                post = ORRERY.w(PAD + np.array([0, 0, side * 0.075]))
                sp["lines"].append(dict(pts=np.array([post, pw]), color=WHITE, width=1.6, alpha=0.7))
            spd = np.linalg.norm(pull * 4.2)
            sp["screen"].append(dict(img=("aim", round(spd, 2), aim_state(path, coll)), x=W - 40 - 330, y=92, alpha=window(lt, 2.8, t_release + 0.3)))
            sp["labels"].append(dict(p=ORRERY.w(path[min(len(path) - 1, 70)]), text="Live trajectory prediction", dx=-60, dy=-70, alpha=window(lt, 3.8, t_release - 0.2)))
        rp = ORRERY.w(PAD + pull * 0.45) if not launched else ORRERY.w(PAD)
        sp["ray"] = dict(p=rp, alpha=window(lt, 1.6, t_release + 0.5, 0.5), pinch=lt >= 2.6)
        prog = 0.0 if lt < t_release else min(1.0, (lt - t_release - 0.3) / 6.8)
        done = lt >= 14.3
        if done and done_at is None:
            done_at = lt
            SFX.append((t0 + lt, "success", 0.9))
        status = "MISSION COMPLETE" if done else (f"Holding… {max(0, 10 - prog * 10):.0f} s" if launched else "")
        if launched:
            sp["screen"].append(dict(img=("hud", 1, "First Orbit", "Keep a planet in a stable orbit for 10 s", round(prog, 2), status, done), x=48, y=84, alpha=window(lt, t_release + 0.4, dur, 0.4)))
        if done:
            sp["screen"].append(dict(img=("toast", "Mission complete!  3 stars", "success"), x=W / 2 - 150, y=96, alpha=window(lt, done_at, dur, 0.3)))
        specs.append(sp)
    return specs


def s_crash(t0, dur):
    sim = Sim()
    sol = sim.add("star", (0, 0, 0), fixed=True)
    planet = sim.add("planet", PAD, color=0xFF8A5C)
    planet.held = True
    NARR.append((t0 + 0.4, "Aim badly, and the line turns red. The star always wins."))
    specs, flashes = [], Flashes()
    t_release, launched, toast_at = 3.9, False, None
    path, coll = None, False
    for i in range(int(dur * FPS)):
        lt = i / FPS
        sp = base_spec(lt, dur)
        k = ease((lt - 0.6) / 3.0)
        ang = lerp(0.0, 1.35, k)  # rotate from tangential to pointing at the star
        v = np.array([-math.cos(ang), 0, -math.sin(ang)]) * lerp(0.9, 0.75, k)
        pull = -v / 4.2 * min(1.0, (lt - 0.6) / 0.6) if lt >= 0.6 else np.zeros(3)
        if lt >= t_release and not launched:
            launched = True
            planet.held = False
            planet.v = v
            SFX.append((t0 + lt, "launch", 0.8))
        sim.advance(1.0 / FPS)
        record(sim)
        for e in sim.drain():
            if e[0] == "merge":
                flashes.add(e[6], lt, (255, 200, 120), 0.25)
                SFX.append((t0 + lt, "impact", 1.0))
                toast_at = lt
        snap = snapshot(sim)
        if not launched:
            for b in snap:
                if b["id"] == planet.id:
                    b["p"] = PAD + pull * 0.45
        universe(sp, snap, ORRERY, hl=(planet.id,) if 0.5 <= lt < t_release else ())
        flashes.emit(sp, lt, ORRERY)
        sp["room"], sp["table"] = 1.0, 1.0
        sp["volume"] = (VOL_C, VOL_H, 1.0)
        sp["cam"] = (np.array([-0.5, TABLE + 0.52, 0.8]), np.array([0.0, TABLE + 0.13, 0.15]), 44)
        pad_ring(sp, ORRERY)
        sp["header"] = ("02  —  SLINGSHOT", window(lt, 0.2, dur - 0.2))
        if 0.8 <= lt < t_release:
            if i % 2 == 0 or path is None:
                path, coll = sim.predict(PAD, -pull * 4.2, ignore=planet.id)
            sp["lines"].append(dict(pts=ORRERY.w(path), color=DANGER if coll else ACCENT, width=3.0, alpha=0.95, glow=True))
            pw = ORRERY.w(PAD + pull * 0.45)
            perp = np.cross(UP, pull)
            perp = perp / max(1e-9, np.linalg.norm(perp)) * 0.075
            for side in (-1, 1):
                sp["lines"].append(dict(pts=np.array([ORRERY.w(PAD + side * perp), pw]), color=WHITE, width=1.6, alpha=0.7))
            sp["screen"].append(dict(img=("aim", round(float(np.linalg.norm(v)), 2), aim_state(path, coll)), x=W - 40 - 330, y=92, alpha=window(lt, 0.9, t_release + 0.3)))
        rp = ORRERY.w(PAD + pull * 0.45) if not launched else ORRERY.w(PAD)
        sp["ray"] = dict(p=rp, alpha=window(lt, 0.2, t_release + 0.4, 0.4), pinch=lt >= 0.6)
        if toast_at is not None:
            sp["screen"].append(dict(img=("toast", "Planet burned up in the star.", "danger"), x=W / 2 - 165, y=96, alpha=window(lt, toast_at + 0.1, dur, 0.3)))
        specs.append(sp)
    return specs


# --- Scene 5: physics ------------------------------------------------------------------------
def s_physics(t0, dur):
    sim = Sim()
    sim.add("star", (0, 0, 0), fixed=True)
    planet = sim.add("planet", (0, 0, 1.0), (-0.62, 0, 0))
    orbit, _ = sim.predict(planet.p, planet.v, ignore=planet.id, steps=200, st=1 / 60)
    r = np.linalg.norm(orbit, axis=1)
    peri, apo = orbit[np.argmin(r)], orbit[np.argmax(r)]
    e0 = sim.energy()
    NARR.append((t0 + 0.5, "Under the hood is a real N-body engine: a 240 hertz leapfrog integrator that conserves energy, merges colliding bodies, and predicts trajectories through the entire system."))
    view = View((0, 0, 0), 1.0, 1.6)
    items = [
        "Leapfrog (kick-drift-kick) integrator, 240 Hz",
        "Energy conserved to < 1% over 10 orbits",
        "Collisions merge and conserve momentum",
        "Predictions integrate the whole system",
    ]
    starts = [1.2, 3.4, 5.6, 7.8]
    specs = []
    for i in range(int(dur * FPS)):
        lt = i / FPS
        sim.advance(0.75 / FPS)
        record(sim)
        sp = base_spec(lt, dur)
        sp["space"] = 1.0
        sp["cam"] = orbit_cam((0, 0, 0.45), 2.4, 1.6, -0.35 + lt * 0.02, 46, (0.85, -0.3, 0))
        universe(sp, snapshot(sim), view, trail_alpha=0.75)
        sp["lines"].append(dict(pts=orbit, color=WHITE, width=1.3, alpha=0.22, dash=True))
        b = sim.find(planet.id)
        sp["arrows"].append(dict(p=b.p, v=b.v * 0.32, color=SUCCESS, alpha=window(lt, 0.8, dur)))
        g = -b.p / np.linalg.norm(b.p) * 0.12 / max(0.25, np.dot(b.p, b.p))
        sp["arrows"].append(dict(p=b.p, v=g, color=GOLD, alpha=window(lt, 0.8, dur)))
        sp["labels"] += [
            dict(p=peri, text="Periapsis: fastest", dx=-70, dy=-80, alpha=window(lt, 2.0, dur - 0.3)),
            dict(p=apo, text="Apoapsis: slowest", dx=-60, dy=70, alpha=window(lt, 2.6, dur - 0.3)),
        ]
        drift = abs((sim.energy() - e0) / e0) * 100
        sp["bullets"] = ([(t, ease((lt - s) / 0.5)) for t, s in zip(items, starts)], 700, 240, (f"Live: total energy {sim.energy():.4f}  ·  drift {drift:.3f}%", ease((lt - 9.5) / 0.5)))
        sp["header"] = ("03  —  REAL PHYSICS", window(lt, 0.2, dur - 0.2), "Velocity", None)
        sp["header"] = ("03  —  REAL PHYSICS", window(lt, 0.2, dur - 0.2))
        specs.append(sp)
    return specs


# --- Scene 6: missions -------------------------------------------------------------------------
def m_goldilocks(sim):
    sol = sim.add("star", (0, 0, 0), fixed=True)
    pos = (0, 0, 0.57)
    sim.add("planet", pos, sim.circ(pos, sol), color=0x5CC8FF)
    prewarm(sim, 2.5)
    return dict(zone=(0.42, 0.72, SUCCESS))


def m_moonshot(sim):
    jove = sim.add("giant", (0, 0, 0), mass=0.3, fixed=True)
    sim.add("star", (1.15, 0.35, -1.0), mass=0.2, fixed=True)
    pos = (0, 0, 0.55)
    sim.add("moon", pos, sim.circ(pos, jove))
    prewarm(sim, 1.5)
    return {}


def m_binary(sim):
    m, sep = 0.5, 0.26
    v = math.sqrt(m / (2 * sep))
    sim.add("star", (sep / 2, 0, 0), (0, 0, -v), mass=m, color=0xFFD27A)
    sim.add("star", (-sep / 2, 0, 0), (0, 0, v), mass=m, color=0xFFB36B)
    pos = (0, 0, 0.9)
    sim.add("planet", pos, (-math.sqrt(1.0 / 0.9), 0, 0), color=0x7BE0C8)
    prewarm(sim, 2.5)
    return {}


GA_SHOT = None


def ga_setup(sim):
    sol = sim.add("star", (0, 0, 0), fixed=True)
    pos = (0, 0, -0.6)
    sim.add("giant", pos, sim.circ(pos, sol), mass=0.06)
    return sim.add("beacon", (-1.25, 0.25, -0.9))


def ga_dir(yaw, pitch):
    y, p = math.radians(yaw), math.radians(pitch)
    return np.array([math.sin(y) * math.cos(p), math.sin(p), -math.cos(y) * math.cos(p)])


def find_ga_shot():
    """Batch-integrates thousands of massless probes (same KDK scheme as the app) over a grid of
    launch delays/yaws/pitches/speeds and returns the cleanest gravity-assist solution."""
    sim = Sim()
    ga_setup(sim)
    giant = sim.bodies[1]
    h, steps = Sim.H, int(32 / Sim.H)
    G = np.zeros((steps + 1, 3))
    G[0] = giant.p
    for k in range(steps):
        sim.step()
        G[k + 1] = giant.p
    delays = sorted(set(np.round(np.arange(0, 6.0, 0.25), 4)) | {2.3375})
    grid = [(d, y, p, sp) for d in delays for y in range(0, 360, 6) for p in (0, 6, 12, 18) for sp in (0.8, 0.875, 0.95, 0.9104166666666665)]
    D = np.array([int(round(g[0] / h)) for g in grid])
    V = np.array([ga_dir(g[1], g[2]) * g[3] for g in grid])
    P = np.tile(PAD, (len(grid), 1)).astype(float)
    alive = np.ones(len(grid), bool)
    hit = np.full(len(grid), -1)
    beacon, eps2 = np.array([-1.25, 0.25, -0.9]), Sim.EPS2
    rg = giant.r

    def acc(P, g):
        a = np.zeros_like(P)
        for src, m in ((np.zeros(3), 1.0), (g, 0.06)):
            d = src - P
            r2 = (d * d).sum(1) + eps2
            a += (m / (r2 * np.sqrt(r2)))[:, None] * d
        return a

    for k in range(steps):
        act = alive & (D <= k) & (hit < 0)
        if not act.any():
            if (D > k).any():
                continue
            break
        Pa, Va = P[act], V[act]
        Va = Va + acc(Pa, G[k]) * h * 0.5
        Pa = Pa + Va * h
        Va = Va + acc(Pa, G[k + 1]) * h * 0.5
        P[act], V[act] = Pa, Va
        dead = (np.linalg.norm(Pa, axis=1) < (0.085 + 0.012) * 0.85) | (np.linalg.norm(Pa - G[k + 1], axis=1) < (rg + 0.012) * 0.85) | ((Pa * Pa).sum(1) > 2.6**2)
        reached = np.linalg.norm(Pa - beacon, axis=1) < (0.03 + 0.012) * 0.85
        idx = np.where(act)[0]
        hit[idx[reached]] = k + 1
        alive[idx[dead & ~reached]] = False
    ok = np.where(hit > 0)[0]
    if len(ok) == 0:
        raise SystemExit("no gravity-assist trajectory found")
    # Prefer short flights that pass close to the giant (a real assist), then early launches.
    def score(i):
        return (hit[i] - D[i]) * h + 0.3 * grid[i][0]
    best = min(ok, key=score)
    d, y, p, sp = grid[best]
    return (y, p, sp, int(D[best])), (hit[best] - D[best]) * h


def m_gravity(sim):
    global GA_SHOT
    if GA_SHOT is None:
        GA_SHOT = find_ga_shot()
        print("gravity assist:", GA_SHOT, flush=True)
    beacon = ga_setup(sim)
    for _ in range(GA_SHOT[0][3]):
        sim.step()
    record(sim)
    return dict(beacon=beacon)


def m_horizon(sim):
    hole = sim.add("hole", (0, 0, 0), fixed=True)
    for i in range(3):
        a = i * 2.0944
        r = 0.45 + i * 0.18
        pos = (math.cos(a) * r, 0, math.sin(a) * r)
        sim.add("asteroid", pos, sim.circ(pos, hole))
    prewarm(sim, 1.5)
    return {}


def m_sandbox(sim):
    solar(sim)
    prewarm(sim, 2.0)
    return {}


MISSION_CLIPS = [
    (2, "Goldilocks", "Orbit fully inside the habitable zone", m_goldilocks, "capturing a moon," if False else None),
    (3, "Moonshot", "Keep a moon orbiting the gas giant", m_moonshot, None),
    (4, "Gravity Assist", "Reach the beacon with a probe", m_gravity, None),
    (5, "Binary Ballet", "Circle both stars for 15 s", m_binary, None),
    (6, "Event Horizon", "Feed the black hole three times", m_horizon, None),
    (7, "Sandbox", "Your universe, your rules", m_sandbox, None),
]
MISSION_LINES = [
    "Six missions teach real orbital mechanics: the habitable zone,",
    "capturing a moon,",
    "gravity assists,",
    "orbits around two suns,",
    "and feeding a black hole.",
    "Or skip the rules entirely, in the sandbox.",
]


def s_missions(t0, dur):
    global GA_SHOT
    clip = dur / len(MISSION_CLIPS)
    specs = []
    for ci, (num, title, obj, setup, _) in enumerate(MISSION_CLIPS):
        sim = Sim()
        extra = setup(sim) or {}
        NARR.append((t0 + ci * clip + 0.25, MISSION_LINES[ci]))
        view = View((0, 0, 0), 1.0, 1.9 if title == "Event Horizon" else 1.35)
        flashes = Flashes()
        rate = 1.0
        launches = []
        if title == "Gravity Assist":
            (yaw, pitch, speed, _), t_reach = GA_SHOT
            rate = t_reach / (clip - 1.2)
            launches = [(0.0, "probe", ga_dir(yaw, pitch) * speed)]
        elif title == "Event Horizon":
            launches = [(0.5, "planet", np.array([-0.5, 0, 0])), (1.9, "planet", np.array([-0.62, 0, -0.08])), (2.9, "giant", np.array([-0.55, 0, 0.05]))]
        elif title == "Sandbox":
            launches = [(0.6, "hole", None)]
        pad_body = None
        done = False
        cam_c = {"Moonshot": (0.35, 0, -0.3), "Gravity Assist": (-0.4, 0, -0.2)}.get(title, (0, 0, 0))
        for i in range(int(clip * FPS)):
            lt = i / FPS
            gt = ci * clip + lt
            for (tl, kind, v) in list(launches):
                if lt >= tl:
                    launches.remove((tl, kind, v))
                    if kind == "hole":
                        sim.add("hole", (1.5, 0.05, 0.95), (-0.85, 0, -0.5), mass=0.6, fixed=False)
                        SFX.append((t0 + gt, "spawn", 0.8))
                    else:
                        sim.add(kind, PAD, v)
                        SFX.append((t0 + gt, "launch", 0.7))
            spf = 4 if title == "Gravity Assist" else 1
            for _ in range(spf):
                sim.advance(rate / FPS / spf)
                record(sim)
            for e in sim.drain():
                if e[0] == "merge":
                    col = (255, 160, 90) if e[5] == "hole" else (255, 230, 180)
                    flashes.add(e[6], lt, col, 0.18)
                    SFX.append((t0 + gt, "absorb" if e[5] == "hole" else "impact", 0.8))
                if e[0] == "beacon" and not done:
                    done = True
                    flashes.add(e[3], lt, PINK, 0.2)
                    SFX.append((t0 + gt, "success", 0.8))
            sp = base_spec(gt, dur)
            sp["space"] = 1.0
            dist = {"Gravity Assist": 3.1, "Moonshot": 2.9, "Sandbox": 3.0, "Event Horizon": 1.9}.get(title, 2.5)
            push = 1.0 if title == "Event Horizon" else 0.84 - 0.06 * ease(min(1.0, lt / 4.0))  # closer, slow dolly-in
            sp["cam"] = orbit_cam(cam_c, dist * push, 1.25 * push * 0.85, 0.35 + ci * 0.9 + lt * 0.07 + (0.9 if title == "Gravity Assist" else 0.0), 46, (0, -0.05, 0))
            trail = {"Gravity Assist": 1700, "Binary Ballet": 140}.get(title, TRAIL)
            universe(sp, snapshot(sim, trail), view)
            flashes.emit(sp, lt, view)
            if "zone" in extra:
                lo, hi, col = extra["zone"]
                for k in range(9):
                    sp["rings"].append(dict(c=(0, 0, 0), r=lerp(lo, hi, k / 8), color=col, alpha=0.1, width=2.5))
                sp["rings"] += [dict(c=(0, 0, 0), r=lo, color=col, alpha=0.75, width=2.5, glow=True), dict(c=(0, 0, 0), r=hi, color=col, alpha=0.75, width=2.5, glow=True)]
                sp["labels"].append(dict(p=np.array([0, 0, hi]), text="Habitable zone", dx=70, dy=40, alpha=window(lt, 0.8, clip - 0.3), color=SUCCESS))
            if title == "Gravity Assist":
                pad_ring(sp, view, 0.6)
                sp["labels"].append(dict(p=np.array([-1.25, 0.25, -0.9]), text="Beacon", dx=-40, dy=-60, alpha=window(lt, 0.4, clip - 0.3), color=PINK))
                if done:
                    sp["screen"].append(dict(img=("toast", "Beacon reached!", "pink"), x=W / 2 - 100, y=96, alpha=window(lt, lt if False else 0, clip, 0.2)))
            if title == "Moonshot":
                sp["labels"].append(dict(p=np.array([0, 0.33, 0]), text="Jove", dx=60, dy=-40, alpha=window(lt, 0.4, clip - 0.3)))
            if title == "Event Horizon":
                sp["labels"].append(dict(p=np.array([0, 0.08, 0]), text="Black hole", dx=80, dy=-70, alpha=window(lt, 0.3, clip - 0.3)))
            sp["header"] = ("04  —  SIX MISSIONS", window(gt, 0.2, dur - 0.2), f"Mission {num}  ·  {title}", obj)
            sp["clipfade"] = (lt, clip)
            specs.append(sp)
    return specs


# --- Scene 7: three surfaces ---------------------------------------------------------------------
MC_C = np.array([0.8, TABLE + 0.55, 0.02])
_a = math.radians(-29)
MC_N = np.array([math.sin(_a), 0, math.cos(_a)])
MC_R = np.array([math.cos(_a), 0, -math.sin(_a)])
MC_W, MC_H = 0.95, 0.65


def s_surfaces(t0, dur):
    sim = Sim()
    solar(sim)
    prewarm(sim, 3.0)
    NARR.append((t0 + 0.5, "Mission Control floats beside it in its own window, and drives the simulation live."))
    NARR.append((t0 + 7.2, "With one tap, the same universe expands into an immersive stage that fills your room."))
    NARR.append((t0 + 13.3, "Planets drift past at arm's length, close enough to grab."))
    SFX.append((t0 + 6.9, "whoosh", 0.9))
    SFX.append((t0 + 6.2, "select", 0.8))
    eyeA, tgtA = np.array([-0.15, TABLE + 0.75, 2.0]), np.array([0.36, TABLE + 0.3, 0])
    stage_c = np.array([0, 1.25, -1.1])
    specs = []
    for i in range(int(dur * FPS)):
        lt = i / FPS
        sim.advance(0.9 / FPS)
        record(sim)
        sp = base_spec(lt, dur)
        s = ease((lt - 7.0) / 4.0)
        view = View(lerp(ORRERY.origin, stage_c, s), lerp(0.25, 0.9, s), lerp(2.3, 1.9, s))
        sp["room"] = 1 - s
        sp["space"] = s
        sp["table"] = max(0.0, 1 - s * 1.6)
        sp["volume"] = (VOL_C, VOL_H, max(0.0, 1 - s * 2.5)) if s < 0.4 else None
        if lt < 11:
            eye, tgt = lerp(eyeA, np.array([0.0, 1.4, 0.45]), s), lerp(tgtA, stage_c, s)
        else:
            a = (lt - 11) * 0.06
            eye = stage_c + np.array([math.sin(a) * 1.55, 0.15, math.cos(a) * 1.55])
            tgt = stage_c
        sp["cam"] = (eye, tgt, lerp(50, 68, ease((lt - 9.0) / 4.0)))
        snap = snapshot(sim)
        hl = ()
        if lt >= 14.0:
            cands = sorted([b for b in snap if b["kind"] in ("planet",)], key=lambda b: -view.w(b["p"])[2])
            if cands:
                hl = (cands[0]["id"],)
                sp["ray"] = dict(p=view.w(cands[0]["p"]), alpha=window(lt, 14.0, dur - 0.3, 0.4), pinch=True)
        universe(sp, snap, view, hl=hl)
        pa = max(0.0, 1 - s * 2.2) * ease(lt / 0.6)
        press = 1 if 6.0 <= lt < 7.4 else -1
        sp["panels"].append(dict(img=("mc", press), c=MC_C, right=MC_R, up=(0, 1, 0), w=MC_W, h=MC_H, alpha=pa))
        if 5.0 <= lt < 7.4:
            u, v = MC_DEEP_SPACE_UV
            target = MC_C + MC_R * (u - 0.5) * MC_W + UP * (0.5 - v) * MC_H
            sp["ray"] = dict(p=target, alpha=window(lt, 5.0, 7.4, 0.3), pinch=lt >= 6.0)
        sp["labels"] += [
            dict(p=VOL_C + VOL_H * np.array([-1, 1, 1]), text="Volumetric window: Orrery", dx=-30, dy=-60, alpha=window(lt, 0.8, 6.6)),
            dict(p=MC_C + UP * MC_H / 2, text="Planar window: Mission Control", dx=-10, dy=-70, alpha=window(lt, 1.8, 6.6)),
            dict(p=stage_c + np.array([0, 0.25, 0]), text="Immersive Stage: Mixed passthrough or Full space", dx=-120, dy=-150, alpha=window(lt, 11.4, dur - 0.4)),
        ]
        if 3.0 <= lt < 6.6:
            a = window(lt, 3.0, 6.6)
            p0 = VOL_C + np.array([VOL_H[0], 0.05, 0])
            p1 = MC_C - MC_R * MC_W / 2
            sp["lines"].append(dict(pts=np.linspace(p0, p1, 30), color=GOLD, width=2.0, alpha=0.9 * a, dash=True))
            sp["labels"].append(dict(p=(p0 + p1) / 2, text="One shared simulation", dx=30, dy=80, alpha=a, color=GOLD))
        sp["header"] = ("05  —  THREE SPATIAL SURFACES", window(lt, 0.2, dur - 0.2))
        specs.append(sp)
    return specs


# --- Scene 8: Mission Copilot ------------------------------------------------------------------
def unproject(cam, x, y, depth=1.2):
    """World point under output pixel (x, y), at `depth` metres along the view ray."""
    c = Cam(*cam)
    X, Y = x * SS, y * SS
    d = np.array([(X - RW / 2) / c.f, -(Y - RH / 2) / c.f, 1.0])
    return c.eye + (c.R.T @ d) * depth


def s_copilot(t0, dur):
    import copy

    global GA_SHOT
    if GA_SHOT is None:
        GA_SHOT = find_ga_shot()
    (yaw, pitch, speed, D), t_reach = GA_SHOT
    delay = D * Sim.H
    vel = ga_dir(yaw, pitch) * speed
    sim = Sim()
    beacon = ga_setup(sim)
    probe = sim.add("probe", PAD)
    probe.held = True
    record(sim)
    view = View((0, 0, 0), 1.0, 1.35)

    # The plan the Copilot proposes: a dry run of exactly what Accept will do.
    ghost_sim = copy.deepcopy(sim)
    gp = next(b for b in ghost_sim.bodies if b.kind == "probe")
    for _ in range(D):
        ghost_sim.step()
    gp.held, gp.v = False, vel.copy()
    ghost = [PAD.copy()]
    for k in range(int((t_reach + 1) / Sim.H)):
        ghost_sim.step()
        if k % 6 == 0:
            ghost.append(gp.p.copy())
        if any(e[0] == "beacon" for e in ghost_sim.events):
            ghost.append(gp.p.copy())
            break
    ghost = np.array(ghost)

    # Rejected candidates for the search fan.
    rng = np.random.default_rng(11)
    fan = []
    while len(fan) < 46:
        y_, p_, s_ = rng.uniform(0, 360), rng.choice([0, 6, -6, 12]), rng.uniform(0.35, 0.95)
        path, coll = sim.predict(PAD, ga_dir(y_, p_) * s_, ignore=probe.id, steps=150)
        if np.linalg.norm(path[-1] - beacon.p) < 0.2:
            continue
        fan.append((path, coll))

    NARR.append((t0 + 0.4, "Meet the Mission Copilot. You and an AI agent fly the same live simulation: one instrument, two operators."))
    NARR.append((t0 + 7.5, "It acts only through tools the app registers, testing thousands of real launches and rejecting the failures."))
    NARR.append((t0 + 14.6, "Its plan appears as a dotted gold path. The agent can only propose; you pinch accept."))
    NARR.append((t0 + 20.6, "Every action is tagged, you or copilot, and the probe flies the plan straight to the beacon."))

    T_USER, T_DESC, T_SEARCH, T_PROP, T_PROP_END, T_AGENT = 1.0, 1.6, 2.6, 9.2, 10.0, 10.4
    T_ACCEPT, T_END_FLIGHT = 18.4, 27.4
    sims_total = 3192
    desc = f"yaw {yaw:.0f}°, pitch {pitch:.0f}°, speed {speed:.2f}, in {delay:.1f} s"
    verdict = f"Reaches the beacon in {t_reach:.0f} s via the giant"
    rate = (delay + t_reach + 0.3) / (T_END_FLIGHT - T_ACCEPT - 0.4)
    SFX.append((t0 + T_ACCEPT, "select", 0.8))

    def tool_states(lt, active):
        st = []
        proposal = T_PROP_END <= lt < T_ACCEPT
        on_pad = lt < launched_at if launched_at is not None else True
        for name in COPILOT_TOOLS:
            ok = True
            if name in ("simulate_launch", "search_launch_solutions"):
                ok = on_pad
            if name == "propose_launch":
                ok = on_pad and not proposal
            if name == "withdraw_proposal":
                ok = proposal
            st.append(2 if name == active else (1 if ok else 0))
        return tuple(st)

    specs, flashes = [], Flashes()
    launched_at, reached_at, steps_done, acc = None, None, 0, 0.0
    PLAN_X, PLAN_Y = W - 36 - 350, 404
    for i in range(int(dur * FPS)):
        lt = i / FPS
        # time is held for the Copilot until the human accepts; then the plan plays out exactly
        if lt >= T_ACCEPT and reached_at is None:
            acc += rate / FPS / Sim.H
            n = int(acc)
            acc -= n
            for _ in range(n):
                if steps_done == D and launched_at is None:
                    probe.held, probe.v = False, vel.copy()
                    launched_at = lt
                    SFX.append((t0 + lt, "launch", 0.8))
                sim.step()
                steps_done += 1
                if steps_done % 4 == 0:
                    record(sim)
            for e in sim.drain():
                if e[0] == "beacon" and reached_at is None:
                    reached_at = lt
                    flashes.add(e[3], lt, PINK, 0.2)
                    SFX.append((t0 + lt, "success", 0.9))
        elif reached_at is not None:
            sim.advance(0.25 / FPS)
            record(sim)
            sim.drain()
        held = lt < T_ACCEPT
        sp = base_spec(lt, dur)
        sp["space"] = 1.0
        eye, tgt, fov = orbit_cam((-0.4, 0, -0.2), 3.2, 1.3, 0.55 + lt * 0.03, 46)
        fwd = (tgt - eye) / np.linalg.norm(tgt - eye)
        right = np.cross(fwd, UP)
        right /= np.linalg.norm(right)
        sp["cam"] = (eye, tgt - right * 0.55 + UP * 0.12, fov)
        universe(sp, snapshot(sim, 1700), view, hl=(probe.id,) if held and lt > T_PROP_END else ())
        flashes.emit(sp, lt, view)
        pad_ring(sp, view, 0.6)
        sp["labels"].append(dict(p=beacon.p, text="Beacon", dx=-30, dy=-60, alpha=window(lt, 0.6, dur - 0.3), color=PINK))

        # candidate fan while searching
        if T_SEARCH <= lt < T_PROP + 0.6:
            n_show = int((lt - T_SEARCH) / (T_PROP - T_SEARCH) * len(fan) * 1.15)
            for k, (path, coll) in enumerate(fan[:n_show]):
                born = T_SEARCH + k / (len(fan) * 1.15) * (T_PROP - T_SEARCH)
                age = lt - born
                a = (0.85 if age < 0.5 else 0.22) * (1 - ease((lt - T_PROP) / 0.6))
                m = max(2, int(len(path) * min(1.0, age / 0.4)))
                sp["lines"].append(dict(pts=view.w(path[:m]), color=DANGER if coll else (150, 155, 175), width=1.6, alpha=a, glow=age < 0.5))
            n_sims = int(min(1.0, (lt - T_SEARCH) / (T_PROP - T_SEARCH - 0.3)) * sims_total) // 48 * 48
            if lt >= T_PROP - 0.3:
                n_sims = sims_total
            sp["screen"].append(dict(img=("counter", n_sims, 3 if lt >= T_PROP - 0.3 else 0), x=PLAN_X + 50, y=96, alpha=window(lt, T_SEARCH + 0.1, T_PROP + 0.6, 0.3)))

        # ghost plan: dotted gold, marching toward the future
        if T_PROP + 0.3 <= lt:
            a = ease((lt - T_PROP - 0.3) / 0.3)
            if launched_at is not None:
                a *= 1 - ease((lt - launched_at) / 2.5)
            if a > 0.01:
                m = max(2, int(len(ghost) * ease((lt - T_PROP - 0.3) / 1.4)))
                shift = int(lt * 9) % 6
                pts = ghost[shift:m] if m - shift > 2 else ghost[:m]
                sp["lines"].append(dict(pts=view.w(ghost[:m]), color=GOLD, width=5.0, alpha=0.12 * a, glow=True))
                sp["lines"].append(dict(pts=view.w(pts), color=GOLD, width=2.0, alpha=0.95 * a, dash=True))
                if m >= len(ghost) - 1:
                    sp["labels"].append(dict(p=ghost[len(ghost) // 14], text="Proposed plan", dx=60, dy=72, alpha=a * window(lt, T_PROP + 1.6, T_ACCEPT), color=GOLD))

        # Copilot panel
        items = []
        if lt >= T_USER:
            items.append(("user", "Solve this mission with me", None))
        active = None
        if lt >= T_DESC:
            done = lt >= T_SEARCH
            items.append(("tool", "describe_system()", "Mission 4 · Gravity Assist. Probe on the pad, max speed 0.95." if done else None))
            active = None if done else "describe_system"
        if lt >= T_SEARCH:
            done = lt >= T_PROP
            items.append(("tool", "search_launch_solutions(3)", f"3 winning launches from {sims_total:,} simulations." if done else None))
            active = active if done else "search_launch_solutions"
        if lt >= T_PROP:
            done = lt >= T_PROP_END
            items.append(("tool", "propose_launch(…)", "Plan #1 is waiting for the player." if done else None))
            active = active if done else "propose_launch"
        if lt >= T_AGENT:
            items.append(("agent", f"The probe can't reach the beacon alone. Launch in {delay:.1f} s and steal the giant's momentum. Pinch Accept to fly it, or Reject.", None))
        log = [("You", "Loaded mission 4: Gravity Assist")]
        if lt >= T_PROP_END:
            log.append(("Copilot", "Proposed plan #1"))
        if lt >= T_ACCEPT:
            log.append(("You", f"Accepted plan #1: launching in {delay:.1f} s"))
        if reached_at is not None:
            log.append(("You", "Mission complete: beacon reached"))
        sp["screen"].append(dict(img=("copilot", held, tool_states(lt, active), tuple(items), tuple(log)), x=36, y=88, alpha=window(lt, 0.15, dur - 0.2, 0.4)))

        # plan card + the human's pinch
        if T_PROP_END <= lt < T_ACCEPT + 0.8:
            press = lt >= T_ACCEPT - 0.15
            sp["screen"].append(dict(img=("plan", desc, verdict, press), x=PLAN_X, y=PLAN_Y, alpha=window(lt, T_PROP_END, T_ACCEPT + 0.8, 0.3)))
        if T_ACCEPT - 2.2 <= lt < T_ACCEPT + 0.9:
            target = unproject(sp["cam"], PLAN_X + 18 + 74, PLAN_Y + 131)
            sp["ray"] = dict(p=target, alpha=window(lt, T_ACCEPT - 2.2, T_ACCEPT + 0.9, 0.3), pinch=lt >= T_ACCEPT - 0.4)
        if T_ACCEPT <= lt and launched_at is None:
            remaining = max(0.0, (D - steps_done) * Sim.H)
            sp["screen"].append(dict(img=("toast", f"Launching in {remaining:.1f} s", "info"), x=W / 2 - 40, y=96, alpha=1.0))
        if reached_at is not None:
            sp["screen"].append(dict(img=("toast", "Beacon reached!  Plan #1 worked", "pink"), x=W / 2 - 40, y=96, alpha=window(lt, reached_at, dur, 0.2)))
        sp["header"] = ("06  —  MISSION COPILOT", window(lt, 0.2, dur - 0.2))
        specs.append(sp)
    return specs


# --- Scene 9: architecture ---------------------------------------------------------------------
def s_arch(t0, dur):
    NARR.append((t0 + 0.5, "One shared engine, ticked once per frame by ECS, drives every view. The Copilot touches it only through tools."))
    NARR.append((t0 + 7.9, "Forty-eight unit tests prove every mission can be won, by you, or by the Copilot's plans."))
    specs = []
    for i in range(int(dur * FPS)):
        lt = i / FPS
        sp = base_spec(lt, dur)
        sp["space"] = 0.8
        sp["cam"] = orbit_cam((0, 0, 0), 3, 0.5, 2.0 + lt * 0.02, 50)
        sp["diagram"] = lt
        sp["header"] = ("07  —  ARCHITECTURE", window(lt, 0.2, dur - 0.2))
        specs.append(sp)
    return specs


TIMELINE = [
    (s_title, 8.0),
    (s_orrery, 12.0),
    (s_slingshot, 16.0),
    (s_crash, 8.0),
    (s_physics, 14.0),
    (s_missions, 27.0),
    (s_surfaces, 18.0),
    (s_copilot, 30.0),
    (s_arch, 13.5),
    (lambda t0, d: s_title(t0, d, outro=True), 8.0),
]


def build():
    specs, t = [], 0.0
    total = sum(d for _, d in TIMELINE)
    for k, (fn, dur) in enumerate(TIMELINE):
        sc = fn(t, dur)
        for sp in sc:
            lt, d = sp["lt"], sp["dur"]
            f = min(1.0, lt / (0.8 if k == 0 else 0.35), (d - lt) / (1.2 if k == len(TIMELINE) - 1 else 0.35))
            if "clipfade" in sp:
                cl, cd = sp["clipfade"]
                f = min(f, 0.25 + 0.75 * min(1.0, cl / 0.25, (cd - cl) / 0.25))
            sp["fade"] = max(0.0, f)
            sp["abs"] = t + lt
        specs += sc
        t += dur
    NARR.sort()
    apply_captions(specs, total)
    return specs, total


def apply_captions(specs, total, durs=None):
    """On-screen captions follow the narration: real voice durations when available, else a reading-speed guess."""
    for sp in specs:
        ta = sp["abs"]
        cur = None
        for j, (st, text) in enumerate(NARR):
            spoken = durs[j] + 0.4 if durs else len(text.split()) / 2.6 + 0.9
            end = min(st + spoken, NARR[j + 1][0] - 0.1 if j + 1 < len(NARR) else total)
            if st <= ta < end:
                cur = (text, min(1.0, (ta - st) / 0.25, (end - ta) / 0.25))
        sp["caption"] = cur or ("", 0)


# ------------------------------------------------------------------------------------------------
# Audio
# ------------------------------------------------------------------------------------------------
def read_wav(name):
    with wave.open(os.path.join(AUDIO_DIR, name + ".wav")) as w:
        data = np.frombuffer(w.readframes(w.getnframes()), np.int16).astype(np.float32) / 32768
    return data


def score(total):
    n = int(total * SR)
    t = np.arange(n) / SR
    out = np.zeros(n, np.float32)
    chords = [
        [110.0, 164.81, 220.0, 261.63, 329.63],
        [87.31, 130.81, 174.61, 220.0, 261.63],
        [130.81, 196.0, 261.63, 329.63, 392.0],
        [98.0, 146.83, 196.0, 246.94, 293.66],
    ]
    span = 8.0
    for k in range(int(total // span) + 2):
        c = chords[k % 4]
        s0 = k * span - 1.5
        i0, i1 = max(0, int(s0 * SR)), min(n, int((s0 + span + 3.0) * SR))
        if i0 >= i1:
            continue
        tt = t[i0:i1]
        local = (tt - s0) / (span + 3.0)
        env = np.sin(np.clip(local, 0, 1) * math.pi) ** 1.5
        sig = np.zeros_like(tt)
        for j, f in enumerate(c):
            for det in (-0.0025, 0.0025):
                sig += np.sin(2 * math.pi * f * (1 + det) * tt + j) * (0.5 if j < 2 else 0.32)
        out[i0:i1] += (sig * env * 0.06).astype(np.float32)
    out += (np.sin(2 * math.pi * 55 * t) * 0.05 * (0.6 + 0.4 * np.sin(2 * math.pi * 0.05 * t))).astype(np.float32)
    rng = np.random.default_rng(3)
    penta = [523.25, 587.33, 659.25, 783.99, 880.0, 1046.5]
    for tb in np.arange(2.0, total - 3, 1.9):
        f = penta[rng.integers(len(penta))]
        i0 = int((tb + rng.random() * 0.6) * SR)
        ln = int(2.5 * SR)
        tt = np.arange(min(ln, n - i0)) / SR
        out[i0 : i0 + len(tt)] += (np.sin(2 * math.pi * f * tt) * np.exp(-tt * 2.2) * 0.035).astype(np.float32)
    fade = np.minimum(1, np.minimum(t / 2.0, (total - t) / 3.0))
    return out * fade


def whoosh():
    n = int(2.6 * SR)
    rng = np.random.default_rng(9)
    x = rng.uniform(-1, 1, n).astype(np.float32)
    y = np.zeros(n, np.float32)
    acc = 0.0
    t = np.arange(n) / SR
    coeff = 0.02 + 0.25 * np.sin(np.clip(t / 2.6, 0, 1) * math.pi) ** 2
    for i in range(n):
        acc += coeff[i] * (x[i] - acc)
        y[i] = acc
    env = np.sin(np.clip(t / 2.6, 0, 1) * math.pi) ** 2
    rise = np.sin(2 * math.pi * (80 + 160 * t / 2.6) * t) * 0.25
    return (y * 2.2 + rise) * env * 0.6


TTS_PY = os.environ.get("ORBITARIUM_TTS_PY", os.path.expanduser("~/.cache/tts-venv/bin/python"))
VOICE_DIR = os.path.join(ROOT, "build", "voice")


def narrate(total, voice):
    """Speak every NARR line with the offline Kokoro voice -> (mono track at SR, per-line durations) or (None, None)."""
    if not os.path.exists(TTS_PY):
        print(f"! No TTS interpreter at {TTS_PY}; rendering captions without a voice (see tools/video/tts_kokoro.py)")
        return None, None
    lines = [{"text": t, "slot": (NARR[j + 1][0] if j + 1 < len(NARR) else total) - st} for j, (st, t) in enumerate(NARR)]
    os.makedirs(VOICE_DIR, exist_ok=True)
    src = os.path.join(VOICE_DIR, "lines.json")
    json.dump(lines, open(src, "w"), indent=1)
    script = os.path.join(os.path.dirname(os.path.abspath(__file__)), "tts_kokoro.py")
    subprocess.run([TTS_PY, script, src, VOICE_DIR, "--voice", voice], check=True)
    manifest = json.load(open(os.path.join(VOICE_DIR, "manifest.json")))
    from scipy.signal import resample_poly

    track = np.zeros(int(total * SR), np.float32)
    durs = []
    for (st, _), m in zip(NARR, manifest):
        with wave.open(m["file"]) as w:
            raw = w.readframes(w.getnframes())
            data = np.frombuffer(raw, np.int16).astype(np.float32) / 32768
        g = math.gcd(SR, m["rate"])
        clip = resample_poly(data, SR // g, m["rate"] // g).astype(np.float32)
        i0 = int(st * SR)
        i1 = min(len(track), i0 + len(clip))
        track[i0:i1] += clip[: i1 - i0]
        durs.append(m["duration"])
    peak = float(np.max(np.abs(track))) or 1.0
    return track / peak, durs


def mix_audio(total, path, voice=None):
    out = score(total)
    cache = {}
    for t, name, gain in SFX:
        if name not in cache:
            cache[name] = whoosh() if name == "whoosh" else read_wav(name)
        s = cache[name] * gain * 0.55
        i0 = int(t * SR)
        i1 = min(len(out), i0 + len(s))
        if i0 < len(out):
            out[i0:i1] += s[: i1 - i0]
    peak = np.max(np.abs(out))
    out = out / max(peak, 1e-6) * 0.85
    if voice is not None:
        # duck music + effects under the voice with a smoothed speech envelope
        win = int(0.25 * SR)
        env = np.convolve(np.abs(voice), np.ones(win, np.float32) / win, mode="same")
        env = np.clip(env / max(1e-6, np.percentile(env[env > 1e-4], 60)), 0, 1) if np.any(env > 1e-4) else env
        hold = np.convolve(env, np.ones(win * 2, np.float32) / (win * 2), mode="same")
        out = out * (1 - 0.62 * np.clip(hold * 1.5, 0, 1)) * 0.75 + voice * 0.9
        out = out / max(np.max(np.abs(out)), 1e-6) * 0.89
    pcm = (np.clip(out, -1, 1) * 32767).astype(np.int16)
    stereo = np.repeat(pcm[:, None], 2, axis=1)
    with wave.open(path, "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(SR)
        w.writeframes(stereo.tobytes())


def srt_time(t):
    ms = int(round(t * 1000))
    return f"{ms // 3600000:02d}:{ms // 60000 % 60:02d}:{ms // 1000 % 60:02d},{ms % 1000:03d}"


def write_captions(total, durs=None):
    entries = []
    for j, (st, text) in enumerate(NARR):
        spoken = durs[j] + 0.4 if durs else len(text.split()) / 2.6 + 0.9
        end = min(st + spoken, NARR[j + 1][0] - 0.1 if j + 1 < len(NARR) else total)
        entries.append((st, end, text))
    with open(os.path.join(DIST, "Orbitarium_Explainer.srt"), "w") as f:
        for k, (a, b, text) in enumerate(entries, 1):
            f.write(f"{k}\n{srt_time(a)} --> {srt_time(b)}\n{text}\n\n")
    with open(os.path.join(DIST, "narration.json"), "w") as f:
        json.dump([{"start": round(a, 3), "end": round(b, 3), "text": t} for a, b, t in entries], f, indent=2)


# ------------------------------------------------------------------------------------------------
def main():
    global SPECS, PT_ON, PT_SPP
    ap = argparse.ArgumentParser()
    ap.add_argument("--preview", type=float, nargs="*", help="render only these timestamps (seconds) as PNGs")
    ap.add_argument("--jobs", type=int, default=max(1, (os.cpu_count() or 4) - 2))
    ap.add_argument("--voice", default="af_heart", help="Kokoro voice id (e.g. af_heart, am_michael, bm_george)")
    ap.add_argument("--no-voice", action="store_true", help="captions + music only")
    ap.add_argument("--no-pathtrace", action="store_true", help="skip the Mitsuba path-traced layer")
    ap.add_argument("--spp", type=int, default=PT_SPP, help="path-tracing samples per pixel")
    args = ap.parse_args()
    PT_SPP = args.spp
    if not args.no_pathtrace:
        try:
            import mitsuba  # noqa: F401
            PT_ON = True
        except ImportError:
            print("mitsuba not installed: falling back to the numpy renderer (pip install mitsuba)", flush=True)

    print("Simulating scenes…", flush=True)
    SPECS, total = build()
    os.makedirs(DIST, exist_ok=True)
    if os.path.isdir(FRAMES):
        shutil.rmtree(FRAMES)
    os.makedirs(FRAMES)

    if args.preview is not None:
        idx = [min(len(SPECS) - 1, int(t * FPS)) for t in args.preview]
        pathtrace_frames(idx)
        ctx = mp.get_context("fork")
        with ctx.Pool(min(args.jobs, len(idx))) as pool:
            pool.map(render, idx)
        for t, i in zip(args.preview, idx):
            print(os.path.join(FRAMES, f"f{i:05d}.png"), f"t={t}")
        return

    voice, durs = (None, None) if args.no_voice else narrate(total, args.voice)
    if durs:
        apply_captions(SPECS, total, durs)
    pathtrace_frames(range(len(SPECS)))
    print(f"Rendering {len(SPECS)} frames ({total:.0f} s) on {args.jobs} processes…", flush=True)
    ctx = mp.get_context("fork")
    done = 0
    with ctx.Pool(args.jobs) as pool:
        for _ in pool.imap_unordered(render, range(len(SPECS)), chunksize=6):
            done += 1
            if done % 300 == 0:
                print(f"  {done}/{len(SPECS)}", flush=True)

    audio = os.path.join(TMP, "orbitarium_mix.wav")
    mix_audio(total, audio, voice)
    write_captions(total, durs)
    out = os.path.join(DIST, "Orbitarium_Explainer.mp4")
    cmd = [
        "ffmpeg", "-y", "-loglevel", "error", "-framerate", str(FPS), "-i", os.path.join(FRAMES, "f%05d.png"), "-i", audio,
        "-c:v", "libx264", "-preset", "slow", "-crf", "18", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "192k",
        "-shortest", "-movflags", "+faststart", out,
    ]
    subprocess.run(cmd, check=True)
    print("Wrote", out)


if __name__ == "__main__":
    main()
