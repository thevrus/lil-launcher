"""Lil Launcher icon: a remote's select button, reduced to two discs. Matte black, soft white centre.

    blender -b --python-exit-code 1 -P icon.py -- /abs/out.png 1024 512 mode=icon

mode=icon    squircle on a transparent canvas
mode=bleed   Android adaptive layer: 108dp canvas, the launcher cuts the shape
mode=banner  Android TV banner: square render, crop the middle 16:9; font=/abs/inter_semibold.ttf
Needs the maquette skill's iconlib (MAQUETTE_SKILL overrides its location).
"""
import os, sys, math
sys.dont_write_bytecode = True
SKILL = os.environ.get("MAQUETTE_SKILL") or os.path.expanduser("~/.claude-personal/skills/maquette")
sys.path.insert(0, os.path.join(SKILL, "scripts"))
from iconlib import *

OUT, RES, SAMPLES = args()
O = opts(mode="icon", font="")
setup()
MODE = O["mode"]
VIEW_W = {"icon": 8.24 / GRID, "bleed": 8.24 * 108 / 72, "banner": 16.0}[MODE]
CX = -3.55 if MODE == "banner" else 0.0


def soft(name, c):
    m = matte(name, (*c, 1), 0.5)
    m.node_tree.nodes["Principled BSDF"].inputs["Specular IOR Level"].default_value = 0.25
    return m


def disc(name, r, z0, z1, bevel, m):
    o = slab(name, [(r * math.cos(2 * math.pi * i / 256), r * math.sin(2 * math.pi * i / 256)) for i in range(256)],
             z0, z1, bevel, 12)
    o.location.x = CX; o.data.materials.append(m)


body = plate(n=4.0, thickness=0.6, roll=0.12, segs=12) if MODE == "icon" else slab("body", rrect(40, 40, 1), TOP - 1, TOP)
body.data.materials.append(soft("graphite", (0.0135, 0.0135, 0.0145)))
disc("ring", 2.75, TOP - 0.1, TOP + 0.30, 0.14, soft("ring", (0.033, 0.033, 0.035)))
disc("select", 1.16, TOP, TOP + 0.42, 0.10, soft("white", (0.90, 0.90, 0.91)))
if MODE == "banner":
    t = text("name", "Lil Launcher", 1.55, x=0.0, y=0.0, align="LEFT", z=TOP + 0.004, font=O["font"] or None)
    t.data.materials.append(soft("print", (0.88, 0.88, 0.89)))

cam = camera(tilt=0)
cam.data.lens = 36 * DIST / VIEW_W
hdri(strength=0.35)
if MODE == "banner":   # further and larger, or the wide frame catches a glare along its top edge
    area("key", (-3, 13, 16), 14, 6000, soft_reflection=False)
else:
    area("key", (-5, 9, 11), 9, 3600, soft_reflection=False)
area("fill", (7, -4, 12), 12, 700, soft_reflection=False)
if MODE == "icon": fit(cam, body)
render(OUT, RES, SAMPLES, bloom=0)
