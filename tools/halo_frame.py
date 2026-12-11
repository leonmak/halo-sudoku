"""Scales a sudoku photo to what Halo's camera would see from a given distance.

    uv run --no-project --with pillow --with numpy python tools/halo_frame.py PHOTO.png OUT_DIR 20 25 30

Halo's camera (docs.brilliant.xyz/halo/hardware) captures 640x480 colour images with an 81.2 deg
horizontal field of view, so at d cm it sees 2 * d * tan(40.6 deg) cm across. Assuming a printed
grid GRID_CM wide that spans GRID_SRC_PX in PHOTO, the photo is shrunk to that size and placed in
the middle of a 640x480 frame of plain paper (its edges blended in), then saved as a JPEG.
The defaults fit core/src/test/resources/photos/newspaper_pencil.png and a 10 cm newspaper grid.
"""
import math, sys, io
import numpy as np
from PIL import Image, ImageFilter
src, out = sys.argv[1], sys.argv[2]
GRID_SRC_PX, GRID_CM = 400, 10.0          # grid width in the source photo; printed grid size
im = Image.open(src).convert("RGB")
a = np.asarray(im).astype(np.float32)
paper = np.median(np.concatenate([a[:8].reshape(-1,3), a[-8:].reshape(-1,3), a[:, :8].reshape(-1,3), a[:, -8:].reshape(-1,3)]), axis=0)
for d in map(float, sys.argv[3:]):
    view_cm = 2 * d * math.tan(math.radians(81.2 / 2))
    grid_px = 640 * GRID_CM / view_cm; s = grid_px / GRID_SRC_PX
    small = im.resize((round(im.width * s), round(im.height * s)), Image.LANCZOS)
    rng = np.random.default_rng(0)
    bg = np.clip(paper + rng.normal(0, 4, (480, 640, 3)), 0, 255).astype(np.uint8)
    frame = Image.fromarray(bg).filter(ImageFilter.GaussianBlur(1))
    sm = np.asarray(small).astype(np.float32)
    h, w = sm.shape[:2]; y0, x0 = (480 - h) // 2, (640 - w) // 2
    # feather the pasted photo's edge into the paper so there's no hard border
    yy, xx = np.mgrid[0:h, 0:w]; edge = np.minimum.reduce([yy, xx, h - 1 - yy, w - 1 - xx]).astype(np.float32)
    alpha = np.clip(edge / max(4, 0.08 * min(h, w)), 0, 1)[..., None]
    f = np.asarray(frame).astype(np.float32); f[y0:y0+h, x0:x0+w] = sm * alpha + f[y0:y0+h, x0:x0+w] * (1 - alpha)
    frame = Image.fromarray(f.astype(np.uint8))
    name = f"{out}/halo_{int(d)}cm.jpg"; frame.save(name, quality=80)
    print(f"{int(d)} cm: view {view_cm:.0f} cm wide, grid {grid_px:.0f} px, {name.split('/')[-1]} {len(open(name,'rb').read())//1024} KB")
