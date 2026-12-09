"""Scores a card-detector checkpoint on real photos, per photo.

    python eval_detector.py CHECKPOINT.pt PHOTOS_DIR TRUTH_JSON [PHOTOS_DIR TRUTH_JSON ...] [--thresh 0.35]

TRUTH_JSON maps photo file -> list of cards ("AH", "TS", ...; "partial" = more cards in
the photo than listed, so extra cards aren't counted as wrong). Runs on the CPU, so it can
score a checkpoint while training uses the GPU.
"""
import json, os, sys
import cv2, torch
sys.path.insert(0, os.path.dirname(__file__))
from train_detector import Net, evaluate

args = [a for a in sys.argv[1:] if not a.startswith("--")]
thresh = float(sys.argv[sys.argv.index("--thresh") + 1]) if "--thresh" in sys.argv else 0.35
if "--thresh" in sys.argv: args.remove(str(thresh)) if str(thresh) in args else None
ckpt, sets = args[0], list(zip(args[1::2], args[2::2]))
model = Net()
model.load_state_dict(torch.load(ckpt, map_location="cpu"))
model.eval()
import train_detector
orig = train_detector.decode
train_detector.decode = lambda h, s, o, thresh_=thresh, k=60: orig(h, s, o, thresh_, k)
grand = [0, 0, 0]
for photos, truth in sets:
    r, t, w, lines = evaluate(model, photos, json.load(open(truth)), "cpu")
    print(f"== {photos}: {r}/{t} cards found, {w} wrong")
    for l in lines: print(l)
    grand[0] += r; grand[1] += t; grand[2] += w
print(f"== all: {grand[0]}/{grand[1]} found ({100 * grand[0] / max(grand[1], 1):.0f}%), {grand[2]} wrong")
