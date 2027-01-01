#!/usr/bin/env python3
"""Download the photographic assets used by explainer.py into ~/.cache/orbitarium-assets.

- Planet / Sun / Moon / Milky Way maps: Solar System Scope (https://www.solarsystemscope.com/textures/),
  CC BY 4.0, based on NASA imagery. Credited in the video outro and SUBMISSION.md.
- Room: Poly Haven "Lebombo" HDRI (https://polyhaven.com/a/lebombo), CC0.
- Table: Poly Haven "Wood Table 001" texture (https://polyhaven.com/a/wood_table_001), CC0.

Assets are not committed to the repository. Set SSL_CERT_FILE / CURL_CA_BUNDLE if you are behind a TLS proxy.
"""
import os
import subprocess
import sys

CACHE = os.path.expanduser(os.environ.get("ORBITARIUM_ASSETS", "~/.cache/orbitarium-assets"))
SSS = "https://www.solarsystemscope.com/textures/download/"
FILES = {
    "earth_day.jpg": SSS + "2k_earth_daymap.jpg",
    "earth_night.jpg": SSS + "2k_earth_nightmap.jpg",
    "earth_clouds.jpg": SSS + "2k_earth_clouds.jpg",
    "mars.jpg": SSS + "2k_mars.jpg",
    "jupiter.jpg": SSS + "2k_jupiter.jpg",
    "saturn.jpg": SSS + "2k_saturn.jpg",
    "saturn_ring.png": SSS + "2k_saturn_ring_alpha.png",
    "neptune.jpg": SSS + "2k_neptune.jpg",
    "uranus.jpg": SSS + "2k_uranus.jpg",
    "moon.jpg": SSS + "2k_moon.jpg",
    "sun.jpg": SSS + "2k_sun.jpg",
    "milky_way.jpg": SSS + "8k_stars_milky_way.jpg",
    "room.jpg": "https://dl.polyhaven.org/file/ph-assets/HDRIs/extra/Tonemapped%20JPG/lebombo.jpg",
    "wood_diff.jpg": "https://dl.polyhaven.org/file/ph-assets/Textures/jpg/2k/wood_table_001/wood_table_001_diff_2k.jpg",
    "wood_rough.jpg": "https://dl.polyhaven.org/file/ph-assets/Textures/jpg/2k/wood_table_001/wood_table_001_rough_2k.jpg",
}


def main():
    os.makedirs(CACHE, exist_ok=True)
    ca = os.environ.get("SSL_CERT_FILE") or os.environ.get("PIP_CERT")
    for name, url in FILES.items():
        out = os.path.join(CACHE, name)
        if os.path.exists(out) and os.path.getsize(out) > 10_000:
            continue
        cmd = ["curl", "-fsSL", "--retry", "2", "-o", out, url] + (["--cacert", ca] if ca else [])
        print("fetch", name, flush=True)
        if subprocess.run(cmd).returncode != 0:
            sys.exit(f"failed to download {url}")
    print("assets in", CACHE)


if __name__ == "__main__":
    main()
