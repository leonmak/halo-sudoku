"""Trains the card-corner detector and exports it to ONNX.

    python train_detector.py DATA_DIR OUT_DIR [epochs] [--eval REAL_PHOTOS_DIR TRUTH_JSON]

A CenterNet-style detector: MobileNetV3-Large backbone (torchvision, BSD; ImageNet weights),
a small top-down feature pyramid down to 1/8 resolution, and three heads per cell:
52 heat maps (one per card: "a corner index of this card is centred here"), box size,
and sub-cell offset. Decoding is peak-finding on the heat maps, easy on the phone.

Input: 640x480 RGB, ImageNet-normalised. Output (ONNX): heat [1,52,60,80] (sigmoid),
size [1,2,60,80] (w, h in 1/8-pixels), offset [1,2,60,80].
"""
import glob, json, math, os, random, sys, time
import numpy as np
import cv2
import torch
import torch.nn as nn
import torch.nn.functional as F
import torchvision

W, H, S, NC = 640, 480, 8, 52
RANKS, SUITS = "23456789TJQKA", "shdc"
MEAN = np.array([0.485, 0.456, 0.406], np.float32); STD = np.array([0.229, 0.224, 0.225], np.float32)


class Net(nn.Module):
    def __init__(self):
        super().__init__()
        f = torchvision.models.mobilenet_v3_large(weights=torchvision.models.MobileNet_V3_Large_Weights.IMAGENET1K_V1).features
        self.s8, self.s16, self.s32 = f[:7], f[7:13], f[13:]
        self.l8, self.l16, self.l32 = nn.Conv2d(40, 96, 1), nn.Conv2d(112, 96, 1), nn.Conv2d(960, 96, 1)
        self.fuse = nn.Sequential(nn.Conv2d(96, 96, 3, padding=1), nn.BatchNorm2d(96), nn.ReLU(inplace=True),
                                  nn.Conv2d(96, 96, 3, padding=1), nn.BatchNorm2d(96), nn.ReLU(inplace=True))
        def head(out, bias=0.0):
            h = nn.Sequential(nn.Conv2d(96, 64, 3, padding=1), nn.ReLU(inplace=True), nn.Conv2d(64, out, 1))
            nn.init.constant_(h[-1].bias, bias)
            return h
        self.heat, self.size, self.off = head(NC, -2.19), head(2), head(2)

    def forward(self, x):
        a = self.s8(x); b = self.s16(a); c = self.s32(b)
        p = self.l32(c)
        p = F.interpolate(p, size=b.shape[-2:], mode="nearest") + self.l16(b)
        p = F.interpolate(p, size=a.shape[-2:], mode="nearest") + self.l8(a)
        p = self.fuse(p)
        return torch.sigmoid(self.heat(p)), self.size(p), self.off(p)


def gaussian_radius(w, h):
    return max(1.0, 0.25 * math.sqrt(w * h))


class Synth(torch.utils.data.Dataset):
    def __init__(self, root):
        self.items = sorted(glob.glob(f"{root}/images/*.jpg"))

    def __len__(self): return len(self.items)

    def __getitem__(self, i):
        img = cv2.cvtColor(cv2.imread(self.items[i]), cv2.COLOR_BGR2RGB).astype(np.float32) / 255
        x = torch.from_numpy(((img - MEAN) / STD).transpose(2, 0, 1))
        gh, gw = H // S, W // S
        heat = np.zeros((NC, gh, gw), np.float32); size = np.zeros((2, gh, gw), np.float32)
        off = np.zeros((2, gh, gw), np.float32); mask = np.zeros((gh, gw), np.float32)
        lab = self.items[i].replace("/images/", "/labels/").replace(".jpg", ".txt")
        yy, xx = np.mgrid[0:gh, 0:gw]
        for line in open(lab):
            c, cx, cy, bw, bh = line.split(); c = int(c)
            cx, cy, bw, bh = float(cx) * W / S, float(cy) * H / S, float(bw) * W / S, float(bh) * H / S
            ix, iy = int(cx), int(cy)
            if not (0 <= ix < gw and 0 <= iy < gh): continue
            r = gaussian_radius(bw, bh)
            heat[c] = np.maximum(heat[c], np.exp(-((xx - cx) ** 2 + (yy - cy) ** 2) / (2 * r * r)))
            heat[c, iy, ix] = 1.0
            size[:, iy, ix] = (bw, bh); off[:, iy, ix] = (cx - ix, cy - iy); mask[iy, ix] = 1
        return x, torch.from_numpy(heat), torch.from_numpy(size), torch.from_numpy(off), torch.from_numpy(mask)


def focal(pred, gt):
    pred = pred.clamp(1e-4, 1 - 1e-4)
    pos = gt.eq(1).float(); neg = 1 - pos
    pl = torch.log(pred) * (1 - pred) ** 2 * pos
    nl = torch.log(1 - pred) * pred ** 2 * (1 - gt) ** 4 * neg
    n = pos.sum().clamp(min=1)
    return -(pl.sum() + nl.sum()) / n


def decode(heat, size, off, thresh=0.3, k=60):
    """Peaks: (class, score, cx, cy, w, h) in input pixels."""
    hmax = F.max_pool2d(heat, 3, stride=1, padding=1)
    keep = (hmax == heat).float() * heat
    scores, idx = keep.view(-1).topk(k)
    out = []
    gh, gw = heat.shape[-2:]
    for s, i in zip(scores.tolist(), idx.tolist()):
        if s < thresh: break
        c, rest = divmod(i, gh * gw); y, x = divmod(rest, gw)
        cx = (x + off[0, 0, y, x].item()) * S; cy = (y + off[0, 1, y, x].item()) * S
        out.append((c, s, cx, cy, size[0, 0, y, x].item() * S, size[0, 1, y, x].item() * S))
    return out


def letterbox(img_bgr, scale_fit=1.0):
    """Fit a photo into W x H (keeping its shape), optionally smaller (for close-ups), grey padding."""
    h, w = img_bgr.shape[:2]
    s = min(W / w, H / h) * scale_fit
    r = cv2.resize(img_bgr, (max(1, int(w * s)), max(1, int(h * s))), interpolation=cv2.INTER_AREA)
    canvas = np.full((H, W, 3), 114, np.uint8)
    y0 = (H - r.shape[0]) // 2; x0 = (W - r.shape[1]) // 2
    canvas[y0:y0 + r.shape[0], x0:x0 + r.shape[1]] = r
    return canvas


def code(c): return RANKS[c // 4] + SUITS[c % 4]


def views(img):
    """What the detector looks at: the whole photo, a shrunk copy (close-ups), and four
    overlapping quarters enlarged (small, far-away cards)."""
    out = [letterbox(img, 1.0), letterbox(img, 0.6)]
    h, w = img.shape[:2]
    for ty in (0, 1):
        for tx in (0, 1):
            x0 = int(tx * w * 0.45); y0 = int(ty * h * 0.45)
            out.append(letterbox(img[y0:y0 + int(h * 0.55), x0:x0 + int(w * 0.55)], 1.0))
    return out


@torch.no_grad()
def evaluate(model, photos, truth, device, scales=None):
    model.eval()
    right = total = wrong = 0; lines = []
    for f, cards in truth.items():
        partial = "partial" in cards; cards = [c.replace("10", "T") for c in cards if c != "partial"]
        want = {c[0] + c[1].lower() for c in cards}
        img = cv2.imread(os.path.join(photos, f))
        got = {}
        for v in views(img):
            x = cv2.cvtColor(v, cv2.COLOR_BGR2RGB).astype(np.float32) / 255
            x = torch.from_numpy(((x - MEAN) / STD).transpose(2, 0, 1))[None].to(device)
            for c, s, *_ in decode(*model(x)):
                got[code(c)] = max(got.get(code(c), 0), s)
        r = want & set(got); w = set(got) - want
        right += len(r); total += len(want); wrong += 0 if partial else len(w)
        lines.append(f"  {f[:44]:44s} {len(r)}/{len(want)}  wrong {sorted(w) if not partial else '(partial)'}")
    model.train()
    return right, total, wrong, lines


def main():
    data, out = sys.argv[1], sys.argv[2]
    epochs = int(sys.argv[3]) if len(sys.argv) > 3 and not sys.argv[3].startswith("--") else 20
    ev = None
    if "--eval" in sys.argv:
        i = sys.argv.index("--eval"); ev = (sys.argv[i + 1], json.load(open(sys.argv[i + 2])))
    device = "mps" if torch.backends.mps.is_available() else "cpu"
    torch.manual_seed(1)
    ds = Synth(data)
    dl = torch.utils.data.DataLoader(ds, batch_size=16, shuffle=True, num_workers=4, drop_last=True, persistent_workers=True)
    model = Net().to(device)
    if "--init" in sys.argv:
        model.load_state_dict(torch.load(sys.argv[sys.argv.index("--init") + 1], map_location=device))
        print("starting from", sys.argv[sys.argv.index("--init") + 1], flush=True)
    opt = torch.optim.AdamW(model.parameters(), lr=1.5e-3, weight_decay=1e-4)
    steps = epochs * len(dl)
    sched = torch.optim.lr_scheduler.OneCycleLR(opt, max_lr=1.5e-3, total_steps=steps, pct_start=0.1)
    os.makedirs(out, exist_ok=True)
    print(f"{len(ds)} images, {epochs} epochs on {device}", flush=True)
    best = -1
    for ep in range(epochs):
        t0 = time.time(); tot = 0.0
        for x, heat, size, off, mask in dl:
            x, heat, size, off, mask = x.to(device), heat.to(device), size.to(device), off.to(device), mask.to(device)
            ph, ps, po = model(x)
            m = mask[:, None]
            n = mask.sum().clamp(min=1)
            loss = focal(ph, heat) + 0.1 * (F.l1_loss(ps * m, size * m, reduction="sum") / n) + (F.l1_loss(po * m, off * m, reduction="sum") / n)
            opt.zero_grad(); loss.backward(); opt.step(); sched.step()
            tot += loss.item()
        msg = f"epoch {ep + 1}/{epochs}: loss {tot / len(dl):.3f}, {time.time() - t0:.0f} s"
        if ev:
            r, t, w, lines = evaluate(model, *ev, device)
            msg += f", real photos {r}/{t} found, {w} wrong"
            if r - 2 * w > best:
                best = r - 2 * w
                torch.save(model.state_dict(), f"{out}/best.pt")
                open(f"{out}/best_eval.txt", "w").write(msg + "\n" + "\n".join(lines) + "\n")
        print(msg, flush=True)
        torch.save(model.state_dict(), f"{out}/last.pt")
    if ev and os.path.exists(f"{out}/best.pt"):
        model.load_state_dict(torch.load(f"{out}/best.pt", map_location=device))
    model.eval().cpu()
    torch.onnx.export(model, torch.zeros(1, 3, H, W), f"{out}/cards.onnx", input_names=["image"],
                      output_names=["heat", "size", "offset"], opset_version=17)
    print("exported", f"{out}/cards.onnx", os.path.getsize(f"{out}/cards.onnx"), "bytes")


if __name__ == "__main__":
    main()
