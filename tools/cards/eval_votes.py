"""Scores a checkpoint under different acceptance rules, to pick the one the app should use.

    python eval_votes.py CHECKPOINT.pt EVAL_DIR TRUTH_JSON

For each photo the detector looks at six views (whole, shrunk, four enlarged quarters).
A rule (t, votes, sure) accepts a card if at least `votes` views see it at score >= t,
or any view sees it at >= sure. Prints found / wrong for a grid of rules.
"""
import json, os, sys
import cv2, numpy as np, torch
sys.path.insert(0, os.path.dirname(__file__))
from train_detector import Net, views, decode, code, MEAN, STD

ckpt, folder, truth = sys.argv[1:4]
model = Net(); model.load_state_dict(torch.load(ckpt, map_location="cpu")); model.eval()
truth = json.load(open(truth))
per_photo = []
with torch.no_grad():
    for f, cards in truth.items():
        partial = "partial" in cards
        want = {c.replace("10", "T")[0] + c.replace("10", "T")[1].lower() for c in cards if c != "partial"}
        scores = {}  # card -> list of best score per view
        for v in views(cv2.imread(os.path.join(folder, f))):
            x = cv2.cvtColor(v, cv2.COLOR_BGR2RGB).astype(np.float32) / 255
            x = torch.from_numpy(((x - MEAN) / STD).transpose(2, 0, 1))[None]
            seen = {}
            for c, s, *_ in decode(*model(x), thresh=0.2):
                seen[code(c)] = max(seen.get(code(c), 0), s)
            for k, s in seen.items(): scores.setdefault(k, []).append(s)
        per_photo.append((want, partial, scores))
print(f"{'rule':28s} found  wrong")
for t in (0.35, 0.5):
    for votes in (1, 2, 3):
        for sure in (0.6, 0.75, 0.9, 1.1):
            r = w = tot = 0
            for want, partial, scores in per_photo:
                got = {k for k, ss in scores.items() if sum(s >= t for s in ss) >= votes or max(ss) >= sure}
                r += len(got & want); tot += len(want); w += 0 if partial else len(got - want)
            print(f"t={t} votes>={votes} sure>={sure if sure <= 1 else 'off':4}  {r:4d}/{tot}  {w:4d}")
