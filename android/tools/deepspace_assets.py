#!/usr/bin/env python3
"""Make Deep Space's bundled assets (android/armsx3-ui/app/src/main/assets/deepspace) small.

Usage: deepspace_assets.py <download-dir> <assets-out-dir>

<download-dir> holds the originals, fetched by hand from the sources below. This script only
shrinks and packs them; it never touches the network.

Sources and licences (each one is credited on screen in the scene's caption and in the app's
open-source licences screen):

- Planet maps: Solar System Scope, https://www.solarsystemscope.com/textures/ (CC BY 4.0), the 2k
  set as mirrored on Wikimedia Commons ("Solarsystemscope texture 2k <name>.jpg").
- Photographs: ESA/Hubble (esahubble.org) and ESA/Webb (esawebb.org), CC BY 4.0, "screen" size.
- Stars: HYG database v4.0, https://github.com/astronexus/HYG-Database (CC BY-SA 4.0).
- Galaxies: Sloan Digital Sky Survey DR18 spectroscopic galaxies, 0.01 < z < 0.12 (SDSS data are
  free to use with acknowledgement).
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

PHOTOS = [
    ("weic2216a", "The Pillars of Creation", "ESA/Webb, NASA & CSA, STScI (CC BY 4.0)"),
    ("weic2205a", "The Cosmic Cliffs in Carina", "ESA/Webb, NASA, CSA, STScI (CC BY 4.0)"),
    ("weic2209a", "Webb's First Deep Field", "ESA/Webb, NASA, CSA, STScI (CC BY 4.0)"),
    ("weic2212a", "The Tarantula Nebula", "ESA/Webb, NASA, CSA, STScI, Webb ERO Production Team (CC BY 4.0)"),
    ("weic2211a", "The Cartwheel Galaxy", "ESA/Webb, NASA, CSA, STScI, Webb ERO Production Team (CC BY 4.0)"),
    ("heic0506a", "The Whirlpool Galaxy", "NASA, ESA, S. Beckwith (STScI) and the Hubble Heritage Team (CC BY 4.0)"),
    ("heic1509a", "Westerlund 2", "NASA, ESA, the Hubble Heritage Team (STScI/AURA), A. Nota (ESA/STScI) (CC BY 4.0)"),
    ("heic0601a", "The Orion Nebula", "NASA, ESA, M. Robberto (STScI/ESA) and the Hubble Space Telescope Orion Treasury Project Team (CC BY 4.0)"),
    ("heic1007a", "Mystic Mountain", "NASA, ESA, M. Livio and the Hubble 20th Anniversary Team (STScI) (CC BY 4.0)"),
    ("heic0406a", "The Hubble Ultra Deep Field", "NASA, ESA, S. Beckwith (STScI) and the HUDF Team (CC BY 4.0)"),
]


def webp(img, out, w, h, q):
    img = img.convert("RGB").resize((w, h), Image.LANCZOS)
    img.save(out, "WEBP", quality=q, method=6)
    return out.stat().st_size


def main():
    src = pathlib.Path(sys.argv[1])
    out = pathlib.Path(sys.argv[2])
    (out / "planets").mkdir(parents=True, exist_ok=True)
    (out / "photos").mkdir(parents=True, exist_ok=True)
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
        total += webp(img, out / "planets" / f"{name}.webp", 1024, 512, 70 if name != "earth_night" else 60)
    ring = src / "Solarsystemscope_texture_2k_saturn_ring_alpha.png"
    if ring.exists():
        r = Image.open(ring).convert("RGBA").resize((512, 8), Image.LANCZOS)
        r.save(out / "planets" / "saturn_ring.webp", "WEBP", lossless=True)
        total += (out / "planets" / "saturn_ring.webp").stat().st_size

    # Photographs: the long side 1280, the screen's size the scene draws at
    meta = []
    for pid, title, credit in PHOTOS:
        f = src / f"{pid}.jpg"
        if not f.exists():
            print("missing", f.name)
            continue
        img = Image.open(f)
        k = 1280 / max(img.size)
        w, h = round(img.width * k), round(img.height * k)
        total += webp(img, out / "photos" / f"{pid}.webp", w, h, 72)
        meta.append({"file": f"{pid}.webp", "title": title, "credit": credit})
    if meta:
        (out / "photos" / "photos.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1) + "\n")

    # Microwave sky: low frequencies only, so 1024x512 holds all of it
    cmb = src / "Cosmic_Microwave_Background_(Planck-CMB-SMICA).jpg"
    if cmb.exists():
        Image.MAX_IMAGE_PIXELS = None
        total += webp(Image.open(cmb), out / "cmb.webp", 1024, 512, 65)

    # Stars: every star within 60 pc brighter than absolute magnitude ~+12, in 0.05 pc units
    hyg = src / "hygdata_v40.csv"
    if not hyg.exists() and (src / "hygdata_v40.csv.gz").exists():
        hyg = src / "hygdata_v40.csv.gz"
    if hyg.exists():
        opener = gzip.open if hyg.suffix == ".gz" else open
        pts = []
        with opener(hyg, "rt", newline="") as fh:
            for row in csv.DictReader(fh):
                try:
                    dist = float(row["dist"])
                    if not (0 < dist < 62) or row["id"] == "0":
                        continue
                    x, y, z = float(row["x"]), float(row["z"]), float(row["y"])
                    absmag = float(row["absmag"])
                    bv = float(row["ci"]) if row["ci"] else 0.65
                except ValueError:
                    continue
                if absmag > 15.0:
                    continue
                q = [round(v / 0.05) for v in (x, y, z)]
                if max(abs(v) for v in q) > 32767:
                    continue
                pts.append(q + [max(0, min(255, round((absmag + 10.0) * 10.0))), max(0, min(255, round((bv + 0.4) / 2.4 * 255)))])
        total += write_points(out / "stars.bin", pts)

    # Galaxies: distances from redshift (H0 = 70, d = cz/H0 holds at these small z) in units of
    # 0.02 Mpc, the scene's uUnit; z < 0.12 (about 510 Mpc, 25,500 units) fits int16.
    sdss = src / "sdss_galaxies.csv"
    if sdss.exists():
        pts = []
        with open(sdss, newline="") as fh:
            for row in csv.reader(l for l in fh if not l.startswith("#")):
                try:
                    ra, dec, z = math.radians(float(row[0])), math.radians(float(row[1])), float(row[2])
                except (ValueError, IndexError):
                    continue
                d = 299792.458 * z / 70.0
                x = d * math.cos(dec) * math.cos(ra)
                y = d * math.sin(dec)
                zz = d * math.cos(dec) * math.sin(ra)
                q = [round(v / 0.02) for v in (x, y, zz)]
                if max(abs(v) for v in q) > 32767:
                    continue
                pts.append(q + [0, 0])
        total += write_points(out / "galaxies.bin", pts)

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
