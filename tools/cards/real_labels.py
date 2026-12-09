"""Corner labels for real photos that only say which cards are where (whole-card boxes).

    python real_labels.py DATASET_DIR CARDS_ONNX OUT_JSON

DATASET_DIR is Roboflow 100's "poker cards" set (CC BY 4.0; mirrored on Hugging Face as
LibreYOLO/poker-cards-cxcvz): */images/*.jpg, */labels/*.txt (YOLO), data.yaml. Its class list
is off by one: label indices 0-18 are each the next card in the list, and "59" (index 20) is
the 10 of diamonds. CLASS_FIX below undoes that; it was found by running the detector over
every box (from 6 of diamonds up, labels and detector agree 60-90% of the time; below, the
detector agrees with the next class instead).

The training detector needs corner-index boxes, not card boxes. The shipped detector finds
corners, sometimes with the wrong rank or suit. Each corner it finds (score >= 0.15, in any of
the six views) is given to the card box it lies in:
  - the box whose card it named, if there is one;
  - otherwise the one box it lies in, relabelled as that box's card, if it sits near that box's
    edge (where corners are), shares the rank or the suit with that card (the usual misreadings:
    3 for 5, hearts for diamonds), and is about the size of the photo's confirmed corners (so a
    big suit pip next to a corner isn't taken for one). These misreadings are what the new
    training fixes.
Corners in several boxes, naming none of them, are left out. Every card box is also written
out so training can ignore "no corner here" for that card's class inside its box: corners
the detector missed then don't teach it that the card isn't there.

Output: [{file, split, w, h, cards: [{card, box}], corners: [{card, x, y, w, h, score, relabelled}]}]
in photo pixels; split is "test" for photos taken 14:30-14:49 or 17:30-17:39 (held out by
time, since neighbouring frames are near-duplicates), else "train".
"""
import glob, json, sys
import cv2, numpy as np, onnxruntime as ort, yaml
from numpy.lib.stride_tricks import sliding_window_view

W, H, S = 640, 480, 8
MEAN = np.array([0.485, 0.456, 0.406], np.float32); STD = np.array([0.229, 0.224, 0.225], np.float32)
RANKS, SUITS = "23456789TJQKA", "shdc"
HELD_OUT = ("_143", "_144", "_173")  # HHM of the file's time stamp


def card_name(n):
    r, s = n.split()
    return ("T" if r == "10" else r) + {"Spades": "s", "Hearts": "h", "Diamonds": "d", "Trefoils": "c"}[s]


def class_fix(names):
    """Label index -> card code (None = drop)."""
    fix = {}
    for i, n in enumerate(names):
        if i <= 18: fix[i] = card_name(names[i + 1]) if names[i + 1] != "59" else None
        elif i == 19: fix[i] = None  # one box in the whole set; can't tell what it is
        elif n == "59": fix[i] = "Td"
        else: fix[i] = card_name(n)
    return fix


def letterbox(img, fit=1.0):
    h, w = img.shape[:2]; s = min(W / w, H / h) * fit
    r = cv2.resize(img, (max(1, int(w * s)), max(1, int(h * s))), interpolation=cv2.INTER_AREA)
    c = np.full((H, W, 3), 114, np.uint8); y0 = (H - r.shape[0]) // 2; x0 = (W - r.shape[1]) // 2
    c[y0:y0 + r.shape[0], x0:x0 + r.shape[1]] = r
    return c, s, x0, y0


def views(img):
    h, w = img.shape[:2]; out = [(img, 0, 0, 1.0), (img, 0, 0, 0.6)]
    for ty in (0, 1):
        for tx in (0, 1):
            x0 = int(tx * w * 0.45); y0 = int(ty * h * 0.45)
            out.append((img[y0:y0 + int(h * 0.55), x0:x0 + int(w * 0.55)], x0, y0, 1.0))
    return out


def peaks(sess, img, t=0.15):
    """(class, score, x, y, w, h) in photo pixels, from every view."""
    out = []
    for v, ox, oy, fit in views(img):
        lb, s, px, py = letterbox(v, fit)
        x = ((cv2.cvtColor(lb, cv2.COLOR_BGR2RGB).astype(np.float32) / 255 - MEAN) / STD).transpose(2, 0, 1)[None]
        heat, size, off = sess.run(None, {"image": x})
        hm = heat[0]
        mx = sliding_window_view(np.pad(hm, ((0, 0), (1, 1), (1, 1)), constant_values=-1), (3, 3), axis=(1, 2)).max(axis=(-1, -2))
        for c, yy, xx in zip(*np.nonzero((hm == mx) & (hm >= t))):
            cx = (xx + off[0, 0, yy, xx]) * S; cy = (yy + off[0, 1, yy, xx]) * S
            out.append((int(c), float(hm[c, yy, xx]), float((cx - px) / s + ox), float((cy - py) / s + oy),
                        float(size[0, 0, yy, xx] * S / s), float(size[0, 1, yy, xx] * S / s)))
    return out


def clusters(ps):
    """Peaks from different views at the same spot -> one corner: the classes' summed scores decide."""
    ps = sorted(ps, key=lambda p: -p[1]); groups = []
    for p in ps:
        for g in groups:
            q = g[0]
            if abs(p[2] - q[2]) < 0.6 * max(q[4], q[5]) and abs(p[3] - q[3]) < 0.6 * max(q[4], q[5]):
                g.append(p); break
        else:
            groups.append([p])
    out = []
    for g in groups:
        votes = {}
        for p in g: votes[p[0]] = votes.get(p[0], 0) + p[1]
        c = max(votes, key=votes.get)
        best = max((p for p in g if p[0] == c), key=lambda p: p[1])
        out.append((c, best[1], best[2], best[3], best[4], best[5]))
    return out


def main():
    root, model, out = sys.argv[1:4]
    names = yaml.safe_load(open(f"{root}/data.yaml"))["names"]
    fix = class_fix(names)
    sess = ort.InferenceSession(model)
    res = []; stats = {"cards": 0, "kept": 0, "relabelled": 0, "ambiguous": 0, "far_from_edge": 0, "unrelated": 0, "odd_size": 0}
    for f in sorted(glob.glob(f"{root}/*/images/*.jpg")):
        img = cv2.imread(f); h, w = img.shape[:2]
        cards = []
        for l in open(f.replace("/images/", "/labels/").rsplit(".", 1)[0] + ".txt"):
            c, cx, cy, bw, bh = l.split(); code = fix[int(c)]
            if code is None: continue
            cx, cy, bw, bh = float(cx) * w, float(cy) * h, float(bw) * w, float(bh) * h
            cards.append({"card": code, "box": [cx - bw / 2, cy - bh / 2, cx + bw / 2, cy + bh / 2]})
        stats["cards"] += len(cards)
        corners = []; pending = []
        for c, sc, x, y, cw, ch in clusters(peaks(sess, img)):
            code = RANKS[c // 4] + SUITS[c % 4]
            inside = [b for b in cards if b["box"][0] - 0.04 * w <= x <= b["box"][2] + 0.04 * w
                      and b["box"][1] - 0.04 * h <= y <= b["box"][3] + 0.04 * h]
            named = [b for b in inside if b["card"] == code]
            if named:
                corners.append({"card": code, "x": x, "y": y, "w": cw, "h": ch, "score": round(sc, 3), "relabelled": False})
                stats["kept"] += 1
            elif len(inside) == 1:
                b = inside[0]["box"]
                edge = min(x - b[0], b[2] - x, y - b[1], b[3] - y)
                true = inside[0]["card"]
                if edge >= 0.3 * min(b[2] - b[0], b[3] - b[1]):
                    stats["far_from_edge"] += 1
                elif code[0] != true[0] and code[1] != true[1]:
                    stats["unrelated"] += 1
                else:
                    pending.append({"card": true, "x": x, "y": y, "w": cw, "h": ch, "score": round(sc, 3),
                                    "relabelled": True, "was": code})
            elif inside:
                stats["ambiguous"] += 1
        sizes = sorted(c["h"] for c in corners)
        for p in pending:
            if sizes and 0.6 <= p["h"] / sizes[len(sizes) // 2] <= 1.6:
                corners.append(p); stats["relabelled"] += 1
            else:
                stats["odd_size"] += 1
        name = f[len(root) + 1:]
        stamp = name.split("/")[-1][12:16]  # IMG_YYYYMMDD_HHMMSS -> "_HHM"
        res.append({"file": name, "split": "test" if stamp in HELD_OUT else "train", "w": w, "h": h,
                    "cards": cards, "corners": corners})
    json.dump(res, open(out, "w"))
    print(stats, "photos:", {s: sum(r["split"] == s for r in res) for s in ("train", "test")})


if __name__ == "__main__":
    main()
