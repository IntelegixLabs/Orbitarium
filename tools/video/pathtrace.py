"""Physically based layer for the explainer: Mitsuba 3 path-traces the table, planets and rings.

The room, the Sun's light and the Milky Way illuminate the scene, so the planets cast real shadows on
the table, the Sun leaves a glossy light pool on the wood and Saturn shadows its rings. explainer.py
draws the backdrop underneath and the UI, trails and stars on top.

Requires `pip install mitsuba` (CPU `scalar_rgb` variant, no GPU needed).
"""
import hashlib
import math
import os

import numpy as np
from PIL import Image

import mitsuba as mi

mi.set_variant("scalar_rgb")
T = mi.ScalarTransform4f

TABLE_TOP = 0.75
TABLE_X, TABLE_Z = 0.95, 0.62
SURFACE = ("planet", "giant", "moon", "asteroid")
RING_IN, RING_OUT = 1.24, 2.27


def _srgb(x):
    x = np.maximum(x, 0)
    return np.where(x <= 0.0031308, 12.92 * x, 1.055 * np.power(x, 1 / 2.4) - 0.055)


class PathTracer:
    def __init__(self, assets, cache, width, height, room_u_off, space_u_off, ring_normal):
        self.assets, self.w, self.h = assets, width, height
        self.ring_n = np.asarray(ring_normal, float)
        self.cache = cache
        os.makedirs(cache, exist_ok=True)
        A = lambda n: os.path.join(assets, n)

        # Equirect maps re-centred so Mitsuba's envmap lines up with explainer.equirect(..., u_off).
        def rolled(name, u_off, out):
            path = os.path.join(cache, out)
            if not os.path.exists(path):
                im = np.asarray(Image.open(A(name)).convert("RGB"))
                im = np.roll(im, -int(round((0.5 + u_off) * im.shape[1])), axis=1)
                Image.fromarray(im).save(path, quality=95)
            return path

        self.env_room = mi.load_dict({"type": "envmap", "filename": rolled("room.jpg", room_u_off, "env_room.jpg"), "scale": 1.0})
        self.env_space = mi.load_dict({"type": "envmap", "filename": rolled("milky_way.jpg", space_u_off, "env_space.jpg"), "scale": 0.35})

        tex = lambda n, raw=False: mi.load_dict({"type": "bitmap", "filename": A(n), "raw": raw})
        self.bsdf = {}
        for name, rough in (("earth_day", 0.55), ("mars", 0.85), ("saturn", 0.7), ("uranus", 0.6), ("neptune", 0.6), ("moon", 0.95), ("jupiter", 0.7)):
            self.bsdf[name] = mi.load_dict({"type": "principled", "base_color": tex(name + ".jpg"), "roughness": rough, "specular": 0.35})
        self.bsdf["asteroid"] = mi.load_dict({"type": "principled", "roughness": 0.95, "specular": 0.2,
                                              "base_color": {"type": "rgb", "value": [0.16, 0.14, 0.12]}})
        clouds = mi.load_dict({"type": "bitmap", "filename": A("earth_clouds.jpg"), "raw": True})
        self.clouds = mi.load_dict({"type": "mask", "opacity": clouds, "bsdf": {"type": "diffuse", "reflectance": {"type": "rgb", "value": [0.92, 0.92, 0.94]}}})
        self.black = mi.load_dict({"type": "diffuse", "reflectance": {"type": "rgb", "value": [0.0, 0.0, 0.0]}})

        uv = mi.ScalarTransform3f().scale([0.55, 0.55])
        wood_c = mi.load_dict({"type": "bitmap", "filename": A("wood_diff.jpg"), "to_uv": uv})
        wood_r = mi.load_dict({"type": "bitmap", "filename": A("wood_rough.jpg"), "raw": True, "to_uv": uv})
        self.wood = mi.load_dict({"type": "principled", "base_color": wood_c, "roughness": wood_r, "specular": 0.35, "clearcoat": 0.12, "clearcoat_gloss": 0.3})
        self.legs = mi.load_dict({"type": "principled", "base_color": {"type": "rgb", "value": [0.05, 0.03, 0.02]}, "roughness": 0.5})

        # Saturn's rings: an annulus whose u coordinate runs radially through the real ring strip.
        ring = np.asarray(Image.open(A("saturn_ring.png")).convert("RGBA"))
        strip = ring[ring.shape[0] // 2]
        Image.fromarray(np.repeat(strip[None, :, :3], 4, 0)).save(os.path.join(cache, "ring_rgb.png"))
        Image.fromarray(np.repeat(strip[None, :, 3], 4, 0)).save(os.path.join(cache, "ring_a.png"))
        ring_c = mi.load_dict({"type": "bitmap", "filename": os.path.join(cache, "ring_rgb.png"), "wrap_mode": "clamp"})
        ring_a = mi.load_dict({"type": "bitmap", "filename": os.path.join(cache, "ring_a.png"), "raw": True, "wrap_mode": "clamp"})
        self.ring_bsdf = mi.load_dict({"type": "mask", "opacity": ring_a, "bsdf": {"type": "twosided", "bsdf": {"type": "diffuse", "reflectance": ring_c}}})

    # ------------------------------------------------------------------------------------------
    @staticmethod
    def key(eye, tgt, fov, bodies, table, room, t, spp):
        h = hashlib.sha1()
        h.update(np.asarray([*eye, *tgt, fov, table, room, round(t, 3), spp], np.float64).tobytes())
        for b in bodies:
            h.update(b["kind"].encode())
            h.update(np.asarray([*b["p"], b["r"], *b["color"]], np.float64).tobytes())
        return h.hexdigest()[:20]

    def _ring_obj(self):
        """Unit annulus (radii RING_IN..RING_OUT, normal +z) whose u coordinate runs radially."""
        path = os.path.join(self.cache, "ring.obj")
        if not os.path.exists(path):
            seg = 256
            lines = []
            for rr, u in ((RING_IN, 0.0), (RING_OUT, 1.0)):
                for k in range(seg):
                    t = 2 * math.pi * k / seg
                    lines.append(f"v {rr * math.cos(t):.6f} {rr * math.sin(t):.6f} 0")
                    lines.append(f"vt {u} 0.5")
            for i in range(seg):
                j = (i + 1) % seg
                a, b2, c, d = i + 1, j + 1, seg + i + 1, seg + j + 1
                lines.append(f"f {a}/{a} {b2}/{b2} {c}/{c}")
                lines.append(f"f {b2}/{b2} {d}/{d} {c}/{c}")
            with open(path, "w") as f:
                f.write("\n".join(lines) + "\n")
        return path

    def _ring(self, b):
        n = self.ring_n / np.linalg.norm(self.ring_n)
        a = np.cross(n, [0.0, 0.0, 1.0])
        if np.linalg.norm(a) < 1e-6:
            a = np.array([1.0, 0, 0])
        a /= np.linalg.norm(a)
        c = np.cross(n, a)
        m = np.eye(4)
        m[:3, 0], m[:3, 1], m[:3, 2], m[:3, 3] = a * b["r"], c * b["r"], n * b["r"], np.asarray(b["p"], float)
        return {"type": "obj", "filename": self._ring_obj(), "to_world": T(m.tolist()), "bsdf": self.ring_bsdf}

    def scene(self, eye, tgt, fov, bodies, table, room, t, spp, texture_of):
        d = {
            "type": "scene",
            "integrator": {"type": "path", "max_depth": 5, "hide_emitters": True},
            "sensor": {
                "type": "perspective", "fov": float(fov), "fov_axis": "y", "near_clip": 0.005, "far_clip": 200.0,
                "to_world": T().look_at(origin=[float(v) for v in eye], target=[float(v) for v in tgt], up=[0, 1, 0]),
                "film": {"type": "hdrfilm", "width": self.w, "height": self.h, "pixel_format": "rgba", "rfilter": {"type": "gaussian"}},
                "sampler": {"type": "multijitter", "sample_count": int(spp)},
            },
            "env": self.env_room if room >= 0.5 else self.env_space,
        }
        if table > 0.01:
            d["table"] = {"type": "cube", "bsdf": self.wood,
                          "to_world": T().translate([0, TABLE_TOP - 0.025, 0]).scale([TABLE_X, 0.025, TABLE_Z])}
            for k, (lx, lz) in enumerate(((-1, -1), (-1, 1), (1, -1), (1, 1))):
                d[f"leg{k}"] = {"type": "cube", "bsdf": self.legs,
                                "to_world": T().translate([lx * (TABLE_X - 0.08), (TABLE_TOP - 0.05) / 2, lz * (TABLE_Z - 0.08)]).scale([0.022, (TABLE_TOP - 0.05) / 2, 0.022])}

        stars = [b for b in bodies if b["kind"] == "star"]
        planets = [b for b in bodies if b["kind"] in SURFACE]
        dists = [min(np.linalg.norm(np.asarray(p["p"]) - np.asarray(s["p"])) for s in stars) for p in planets] if stars else []
        # Orreries are not to scale: light for the geometric mean of the closest and typical orbit so
        # inner planets do not blow out and outer ones stay readable.
        ref = float(math.sqrt(min(dists) * np.median(dists))) if dists else 0.3
        for k, s in enumerate(stars):
            # Radiance chosen so a planet at the median orbit is lit like a sunny day, whatever the scene scale.
            L = 3.2 * (ref / max(s["r"], 1e-4)) ** 2 / max(1, len(stars))
            d[f"star{k}"] = {"type": "sphere", "center": [float(v) for v in s["p"]], "radius": float(s["r"]),
                             "emitter": {"type": "area", "radiance": {"type": "rgb", "value": [L * 1.0, L * 0.86, L * 0.66]}}}
        for k, b in enumerate(bodies):
            kind = b["kind"]
            if kind == "hole":
                d[f"hole{k}"] = {"type": "sphere", "center": [float(v) for v in b["p"]], "radius": float(b["r"]), "bsdf": self.black}
                continue
            if kind not in SURFACE:
                continue
            seed = k + 1
            spin = {"planet": 0.22, "giant": 0.32, "moon": 0.08, "asteroid": 0.6}[kind] * t + seed * 1.7
            tilt = {"planet": 0.38, "giant": 0.1}.get(kind, 0.2)
            name = texture_of(b)
            name = {"earth": "earth_day"}.get(name, name)
            if kind == "asteroid":
                name = "asteroid"
            xf = (T().translate([float(v) for v in b["p"]]).rotate([0, 0, 1], math.degrees(tilt))
                  .rotate([0, 1, 0], math.degrees(spin)).rotate([1, 0, 0], -90).scale(float(b["r"])))
            d[f"body{k}"] = {"type": "sphere", "to_world": xf, "bsdf": self.bsdf.get(name, self.bsdf["mars"])}
            if name == "earth_day":
                cx = (T().translate([float(v) for v in b["p"]]).rotate([0, 0, 1], math.degrees(tilt))
                      .rotate([0, 1, 0], math.degrees(spin + t * 0.03)).rotate([1, 0, 0], -90).scale(float(b["r"]) * 1.012))
                d[f"clouds{k}"] = {"type": "sphere", "to_world": cx, "bsdf": self.clouds}
            if kind == "giant":
                d[f"ring{k}"] = self._ring(b)
        return mi.load_dict(d)

    def render(self, eye, tgt, fov, bodies, table, room, t, spp, texture_of, exposure=1.0):
        img = np.asarray(mi.render(self.scene(eye, tgt, fov, bodies, table, room, t, spp, texture_of)), np.float32)
        rgb, a = img[..., :3] * exposure, np.clip(img[..., 3:4], 0, 1)
        # Mitsuba returns premultiplied radiance; un-premultiply before encoding.
        rgb = np.where(a > 1e-4, rgb / np.maximum(a, 1e-4), 0)
        # Filmic shoulder: surfaces right next to a star keep their texture instead of clipping to white.
        lum = rgb @ np.array([0.2126, 0.7152, 0.0722], np.float32)
        knee = 0.6
        soft = knee + 0.45 * (1 - np.exp(-np.maximum(lum - knee, 0) / 0.45))
        rgb = rgb * np.where(lum > knee, soft / np.maximum(lum, 1e-6), 1.0)[..., None]
        out = np.concatenate([np.clip(_srgb(rgb), 0, 1) * 255, a * 255], -1)
        return out.astype(np.uint8)
