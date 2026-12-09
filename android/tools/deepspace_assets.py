#!/usr/bin/env python3
"""Make Deep Space's bundled assets (android/armsx3-ui/app/src/main/assets/deepspace) small.

Usage: deepspace_assets.py <download-dir> <assets-out-dir>

<download-dir> holds the originals, fetched by hand from the sources below. This script only
shrinks and packs them; it never touches the network.

Sources and licences (each one is credited on screen in the scene's caption and in the app's
open-source licences screen):

- Planet maps: Solar System Scope, https://www.solarsystemscope.com/textures/ (CC BY 4.0), the 2k
  set as mirrored on Wikimedia Commons ("Solarsystemscope texture 2k <name>.jpg").
- Stars: HYG database v4.0, https://github.com/astronexus/HYG-Database (CC BY-SA 4.0).
- Microwave sky: "Cosmic Microwave Background (Planck-CMB-SMICA)", ESA and the Planck
  Collaboration (CC BY 4.0).
"""
import csv
import gzip
import io
import json
import math
import pathlib
import struct
import sys

from PIL import Image

PLANETS = {
    "mercury": "Solarsystemscope_texture_2k_mercury.jpg",
    "venus": "Solarsystemscope_texture_2k_venus_atmosphere.jpg",
    "earth": "Solarsystemscope_texture_2k_earth_daymap.jpg",
    "earth_night": "Solarsystemscope_texture_2k_earth_nightmap.jpg",
    "earth_clouds": "Solarsystemscope_texture_2k_earth_clouds.jpg",
    "moon": "Solarsystemscope_texture_2k_moon.jpg",
    "mars": "Solarsystemscope_texture_2k_mars.jpg",
    "jupiter": "Solarsystemscope_texture_2k_jupiter.jpg",
    "saturn": "Solarsystemscope_texture_2k_saturn.jpg",
    "uranus": "Solarsystemscope_texture_2k_uranus.jpg",
    "neptune": "Solarsystemscope_texture_2k_neptune.jpg",
    "sun": "Solarsystemscope_texture_2k_sun.jpg",
}



def webp(img, out, w, h, q):
    img = img.convert("RGB").resize((w, h), Image.LANCZOS)
    img.save(out, "WEBP", quality=q, method=6)
    return out.stat().st_size


def main():
    src = pathlib.Path(sys.argv[1])
    out = pathlib.Path(sys.argv[2])
    (out / "planets").mkdir(parents=True, exist_ok=True)
    total = 0

    # Planets: 1024x512 is past what a sphere filling half the screen at the scene's resolution shows
    for name, file in PLANETS.items():
        f = src / file
        if not f.exists():
            print("missing", file)
            continue
        img = Image.open(f)
        if name == "earth_clouds":
            img = img.convert("L").convert("RGB")
        total += webp(img, out / "planets" / f"{name}.webp", 2048, 1024, 84 if name != "earth_night" else 70)
    ring = src / "Solarsystemscope_texture_2k_saturn_ring_alpha.png"
    if ring.exists():
        r = Image.open(ring).convert("RGBA").resize((1024, 8), Image.LANCZOS)
        r.save(out / "planets" / "saturn_ring.webp", "WEBP", lossless=True)
        total += (out / "planets" / "saturn_ring.webp").stat().st_size

    # Microwave sky: low frequencies only, so 1024x512 holds all of it
    cmb = src / "Cosmic_Microwave_Background_(Planck-CMB-SMICA).jpg"
    if cmb.exists():
        Image.MAX_IMAGE_PIXELS = None
        total += webp(Image.open(cmb), out / "cmb.webp", 1024, 512, 65)

    # Stars: the HYG catalogue three ways.
    #  stars.bin: every star within 62 pc (the Sun too), in 0.05 pc units, with its absolute
    #    magnitude and colour, for the flight out through them;
    #  sky.bin: every star brighter than magnitude 7 seen from here, as a direction, for the
    #    sky behind every scene;
    #  sky_far.bin: the same, only those farther than 62 pc, for behind the flight.
    hyg = src / "hygdata_v40.csv.gz"
    if hyg.exists():
        near, sky, far = [], [], []
        with gzip.open(hyg, "rt", newline="") as fh:
            for row in csv.DictReader(fh):
                try:
                    dist = float(row["dist"])
                    x, y, z = float(row["x"]), float(row["z"]), float(row["y"])
                    absmag = float(row["absmag"])
                    mag = float(row["mag"])
                    bv = float(row["ci"]) if row["ci"] else 0.65
                except ValueError:
                    continue
                if dist >= 100000:
                    continue
                colour = max(0, min(255, round((bv + 0.4) / 2.4 * 255)))
                if dist < 62 and absmag <= 15.0:
                    q = [round(v / 0.05) for v in (x, y, z)]
                    near.append(q + [max(0, min(255, round((absmag + 10.0) * 10.0))), colour])
                if 0 < dist and mag < 7.0:
                    k = 32767 / math.sqrt(x * x + y * y + z * z)
                    entry = [round(x * k), round(y * k), round(z * k), max(0, min(255, round((mag + 2.0) * 20.0))), colour]
                    sky.append(entry)
                    if dist >= 62:
                        far.append(entry)
        total += write_points(out / "stars.bin", near)
        total += write_points(out / "sky.bin", sky)
        total += write_points(out / "sky_far.bin", far)

    print(f"total {total / 1024:.0f} KB")


def write_points(path, pts):
    """'DSPT', count, then int16 x, y, z and two bytes a point; the APK's zip shrinks it further."""
    buf = io.BytesIO()
    buf.write(b"DSPT")
    buf.write(struct.pack("<i", len(pts)))
    for p in pts:
        buf.write(struct.pack("<hhhBB", *p))
    path.write_bytes(buf.getvalue())
    print(path.name, len(pts), "points", len(buf.getvalue()) // 1024, "KB")
    return len(buf.getvalue())


if __name__ == "__main__":
    main()
