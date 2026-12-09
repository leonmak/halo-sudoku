"""Fine-tunes the card-corner detector on real photos mixed with synthetic ones.

    python train_real.py START.pt SYNTH_DIR REAL_DIR REAL_JSON OUT_DIR [epochs] [--test-photos DIR]
                         [--zoom-min 0.5] [--lr 4e-4]

START.pt: weights to start from (onnx_to_pt.py rebuilds them from the shipped cards.onnx).
SYNTH_DIR: cards_synth.py output. REAL_DIR + REAL_JSON: photos and real_labels.py output; its
"train" photos are trained on, its "test" photos (held out by time) are scored after each epoch,
along with --test-photos (the real photos in core/src/test/resources/cards, never trained on).

Scoring uses the phone's own rule (CardDetector.kt): six views, a card counts if 3 views see it
at 0.35 or more, or one view at 0.9.

Real photos are augmented: turned by a multiple of 90 degrees, zoomed in or out, colour, blur,
JPEG. Inside each labelled card's box, "no corner of this card here" isn't trained (the label
builder can't find every corner), so missed corners don't teach the model to miss them.
BatchNorm stays frozen: the rebuilt weights have it folded into the convolutions.
"""
import glob, json, math, os, random, sys, time
import numpy as np
import cv2
import torch
import torch.nn as nn
import torch.nn.functional as F
sys.path.insert(0, os.path.dirname(__file__))
from train_detector import Net, Synth, decode, letterbox, views, code, gaussian_radius, W, H, S, NC, RANKS, SUITS, MEAN, STD

VOTES, SURE, THRESH = 3, 0.9, 0.35
REPO_TRUTH = {
    "Royal_flush.jpg": "As Ks Qs Js Ts",
    "Two_Pair_Aces_and_Twos_Poker_Hand_15094740846.jpg": "Ac As 2h 2s 9d",
    "Full_house_poker_cards_20190408.jpg": "3h 3s 3d 2c 2d",
    "Texas_Hold_em_Hole_Cards.jpg": "Kc 4c",
    "french_7h.jpg": "7h", "french_9s_a.jpg": "9s", "french_9s_b.jpg": "9s",
}


def cls(card): return RANKS.index(card[0]) * 4 + SUITS.index(card[1])


class SynthIgnore(Synth):
    def __getitem__(self, i):
        x, heat, size, off, mask = super().__getitem__(i)
        return x, heat, size, off, mask, torch.zeros_like(heat)


class Real(torch.utils.data.Dataset):
    def __init__(self, root, labels, repeat=1, zoom_min=0.5):
        self.root = root; self.zoom_min = zoom_min
        self.items = [r for r in json.load(open(labels)) if r["split"] == "train"] * repeat

    def __len__(self): return len(self.items)

    def __getitem__(self, i):
        r = self.items[i]; rnd = random.Random()
        img = cv2.imread(f"{self.root}/{r['file']}"); h, w = img.shape[:2]
        pts = [(c["x"], c["y"], c["w"], c["h"], cls(c["card"])) for c in r["corners"]]
        boxes = [(b["box"], cls(b["card"])) for b in r["cards"]]
        # zoom: crop a region (zoom in) or shrink into the frame (zoom out), with a random offset
        z = rnd.uniform(self.zoom_min, 1.0)  # small z = a close-up: big corner symbols
        cw, ch = int(w * z), int(h * z); x0 = rnd.randint(0, w - cw); y0 = rnd.randint(0, h - ch)
        crop = img[y0:y0 + ch, x0:x0 + cw]
        fit = rnd.uniform(0.55, 1.0) if rnd.random() < 0.4 else 1.0
        k = rnd.randint(0, 3)  # quarter turns
        crop = np.ascontiguousarray(np.rot90(crop, k))
        rh, rw = crop.shape[:2]
        s = min(W / rw, H / rh) * fit
        nw, nh = max(1, int(rw * s)), max(1, int(rh * s))
        px = rnd.randint(0, W - nw); py = rnd.randint(0, H - nh)
        canvas = np.full((H, W, 3), rnd.randint(60, 180), np.uint8)
        canvas[py:py + nh, px:px + nw] = cv2.resize(crop, (nw, nh), interpolation=cv2.INTER_AREA)

        def tf(x, y):
            """Photo pixels -> canvas pixels."""
            x, y = x - x0, y - y0; ww, hh = cw, ch
            for _ in range(k):  # np.rot90 turns a quarter counter-clockwise: (x, y) -> (y, width-1-x)
                x, y = y, ww - 1 - x; ww, hh = hh, ww
            return x * s + px, y * s + py
        # colour, blur, noise, JPEG
        im = canvas.astype(np.float32) * np.array([rnd.uniform(0.8, 1.15) for _ in range(3)]) * rnd.uniform(0.7, 1.2)
        im = np.clip(im + rnd.uniform(-20, 20), 0, 255).astype(np.uint8)
        if rnd.random() < 0.4: im = cv2.GaussianBlur(im, (0, 0), rnd.uniform(0.5, 1.5))
        ok, enc = cv2.imencode(".jpg", im, [cv2.IMWRITE_JPEG_QUALITY, rnd.randint(50, 92)])
        im = cv2.cvtColor(cv2.imdecode(enc, cv2.IMREAD_COLOR), cv2.COLOR_BGR2RGB).astype(np.float32) / 255
        x = torch.from_numpy(((im - MEAN) / STD).transpose(2, 0, 1))

        gh, gw = H // S, W // S
        heat = np.zeros((NC, gh, gw), np.float32); size = np.zeros((2, gh, gw), np.float32)
        off = np.zeros((2, gh, gw), np.float32); mask = np.zeros((gh, gw), np.float32)
        ignore = np.zeros((NC, gh, gw), np.float32)
        yy, xx = np.mgrid[0:gh, 0:gw]
        for (bx0, by0, bx1, by1), c in boxes:
            a = tf(bx0, by0); b = tf(bx1, by1)
            gx0, gx1 = sorted((a[0] / S, b[0] / S)); gy0, gy1 = sorted((a[1] / S, b[1] / S))
            ignore[c, max(0, int(gy0)):max(0, int(math.ceil(gy1))), max(0, int(gx0)):max(0, int(math.ceil(gx1)))] = 1
        for cx, cy, bw, bh, c in pts:
            if (cx - x0) < 0 or (cy - y0) < 0 or (cx - x0) >= cw or (cy - y0) >= ch: continue
            fx, fy = tf(cx, cy)
            if k % 2: bw, bh = bh, bw
            fx, fy, bw, bh = fx / S, fy / S, bw * s / S, bh * s / S
            ix, iy = int(fx), int(fy)
            if not (0 <= ix < gw and 0 <= iy < gh) or bw < 0.5: continue
            rr = gaussian_radius(bw, bh)
            heat[c] = np.maximum(heat[c], np.exp(-((xx - fx) ** 2 + (yy - fy) ** 2) / (2 * rr * rr)))
            heat[c, iy, ix] = 1.0
            size[:, iy, ix] = (bw, bh); off[:, iy, ix] = (fx - ix, fy - iy); mask[iy, ix] = 1
        ignore[heat >= 1] = 0
        return x, torch.from_numpy(heat), torch.from_numpy(size), torch.from_numpy(off), torch.from_numpy(mask), torch.from_numpy(ignore)


def focal(pred, gt, ignore):
    pred = pred.clamp(1e-4, 1 - 1e-4)
    pos = gt.eq(1).float(); neg = (1 - pos) * (1 - ignore)
    pl = torch.log(pred) * (1 - pred) ** 2 * pos
    nl = torch.log(1 - pred) * pred ** 2 * (1 - gt) ** 4 * neg
    return -(pl.sum() + nl.sum()) / pos.sum().clamp(min=1)


@torch.no_grad()
def detect(model, img, device):
    """The phone's rule: card -> best score, if 3 views see it at 0.35+ or one at 0.9+."""
    best, votes = {}, {}
    for v in views(img):
        x = cv2.cvtColor(v, cv2.COLOR_BGR2RGB).astype(np.float32) / 255
        x = torch.from_numpy(((x - MEAN) / STD).transpose(2, 0, 1))[None].to(device)
        seen = {}
        for c, s, *_ in decode(*model(x), thresh=THRESH):
            seen[c] = max(seen.get(c, 0), s)
        for c, s in seen.items():
            votes[c] = votes.get(c, 0) + 1; best[c] = max(best.get(c, 0), s)
    return {code(c) for c, s in best.items() if votes[c] >= VOTES or s >= SURE}


def score(model, sets, device):
    model.eval(); out = []
    for name, items in sets:
        found = total = wrong = 0; per = []
        for path, want in items:
            got = detect(model, cv2.imread(path), device)
            found += len(got & want); total += len(want); wrong += len(got - want)
            per.append((os.path.basename(path), len(got & want), len(want), sorted(got - want), sorted(want - got)))
        out.append((name, found, total, wrong, per))
    return out


def main():
    start, synth, real_dir, real_json, out = sys.argv[1:6]
    epochs = int(sys.argv[6]) if len(sys.argv) > 6 and not sys.argv[6].startswith("--") else 8
    opt_ = lambda k, d: type(d)(sys.argv[sys.argv.index(k) + 1]) if k in sys.argv else d
    zoom_min, lr = opt_("--zoom-min", 0.5), opt_("--lr", 4e-4)
    device = "mps" if torch.backends.mps.is_available() else "cpu"
    torch.manual_seed(1); random.seed(1)
    sets = [("RF100 held-out", [(f"{real_dir}/{r['file']}", {c["card"] for c in r["cards"]})
                                for r in json.load(open(real_json)) if r["split"] == "test"])]
    if "--test-photos" in sys.argv:
        d = sys.argv[sys.argv.index("--test-photos") + 1]
        sets.append(("repo photos", [(f"{d}/{f}", {c.replace("10", "T")[0].upper() + c[-1].lower() for c in v.split()})
                                     for f, v in REPO_TRUTH.items()]))
    model = Net().to(device)
    model.load_state_dict(torch.load(start, map_location=device))
    os.makedirs(out, exist_ok=True)
    log = open(f"{out}/log.txt", "a")
    def report(tag):
        res = score(model, sets, device)
        line = f"{tag}: " + "; ".join(f"{n} {f}/{t} found, {w} wrong" for n, f, t, w, _ in res)
        print(line, flush=True); log.write(line + "\n"); log.flush()
        return res
    base = report("start")
    ds = torch.utils.data.ConcatDataset([SynthIgnore(synth), Real(real_dir, real_json, repeat=6, zoom_min=zoom_min)])
    dl = torch.utils.data.DataLoader(ds, batch_size=16, shuffle=True, num_workers=6, drop_last=True, persistent_workers=True)
    print(f"{len(ds)} samples ({len(ds.datasets[1])} real), {epochs} epochs on {device}", flush=True)
    opt = torch.optim.AdamW(model.parameters(), lr=lr, weight_decay=1e-4)
    sched = torch.optim.lr_scheduler.OneCycleLR(opt, max_lr=lr, total_steps=epochs * len(dl), pct_start=0.1)
    best = None
    for ep in range(epochs):
        model.train()
        for m in model.modules():
            if isinstance(m, nn.BatchNorm2d): m.eval()
        t0 = time.time(); tot = 0.0
        for x, heat, size, off, mask, ign in dl:
            x, heat, size, off, mask, ign = (t.to(device) for t in (x, heat, size, off, mask, ign))
            ph, ps, po = model(x)
            m = mask[:, None]; n = mask.sum().clamp(min=1)
            loss = focal(ph, heat, ign) + 0.1 * F.l1_loss(ps * m, size * m, reduction="sum") / n + F.l1_loss(po * m, off * m, reduction="sum") / n
            opt.zero_grad(); loss.backward(); opt.step(); sched.step(); tot += loss.item()
        res = report(f"epoch {ep + 1}/{epochs}, loss {tot / len(dl):.3f}, {time.time() - t0:.0f} s")
        torch.save(model.state_dict(), f"{out}/last.pt")
        key = sum(f - 3 * w for _, f, _, w, _ in res)
        if best is None or key > best:
            best = key; torch.save(model.state_dict(), f"{out}/best.pt")
            with open(f"{out}/best_eval.txt", "w") as f:
                for n, fo, t, w, per in res:
                    f.write(f"== {n}: {fo}/{t} found, {w} wrong (epoch {ep + 1})\n")
                    for p in per: f.write(f"  {p[0][:48]:48s} {p[1]}/{p[2]} wrong {p[3]} missed {p[4]}\n")
    model.load_state_dict(torch.load(f"{out}/best.pt", map_location=device))
    model.eval().cpu()
    torch.onnx.export(model, torch.zeros(1, 3, H, W), f"{out}/cards.onnx", input_names=["image"],
                      output_names=["heat", "size", "offset"], opset_version=17, dynamo=False)
    print("exported", f"{out}/cards.onnx", os.path.getsize(f"{out}/cards.onnx"), "bytes")


if __name__ == "__main__":
    main()
