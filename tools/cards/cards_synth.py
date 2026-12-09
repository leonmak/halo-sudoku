"""Synthetic photos of playing cards for training the card-corner detector.

    python cards_synth.py DECK_DIR OUT_DIR N SEED

DECK_DIR holds 52 PNGs named like As.png, Td.png (Wikimedia "English pattern" cards,
CC0, rendered by render_cards.mjs). Each scene lays cards out as a fanned hand, a board
row, a pair of hole cards or loose cards; seen in perspective, under uneven light, with
blur, noise and JPEG. Every corner index (rank + suit, top-left and the upside-down one
bottom-right) is labelled if at least 60% of it is actually visible.

Writes OUT/images/NNNNN.jpg and OUT/labels/NNNNN.txt (class cx cy w h, normalised, YOLO style).
Classes are 0..51 in Cards order: rank * 4 + suit, ranks 2..A, suits s h d c.
"""
import glob, math, os, random, sys
import numpy as np
import cv2

RANKS = "23456789TJQKA"
SUITS = "shdc"
W, H = 640, 480


def load_deck(d):
    """52 cards and each one's top-left corner-index box (from boxes.json if the deck has one)."""
    deck = {}
    for r in RANKS:
        for s in SUITS:
            deck[r + s] = cv2.imread(os.path.join(d, f"{r}{s}.png"), cv2.IMREAD_UNCHANGED)  # BGRA
    bj = os.path.join(d, "boxes.json")
    if os.path.exists(bj):
        import json
        boxes = {k: tuple(v) for k, v in json.load(open(bj)).items()}
    else:
        boxes = {c: index_box(img) for c, img in deck.items()}
    return deck, boxes


def index_box(card):
    """The corner index (rank + suit pip) in the top-left: bounding box of ink in that corner."""
    h, w = card.shape[:2]
    reg = card[: int(h * 0.30), : int(w * 0.20)]
    a = reg[:, :, 3] > 128
    lum = reg[:, :, :3].mean(2)
    ink = a & (lum < 200)
    ys, xs = np.nonzero(ink)
    # skip the card's own outline: ignore ink within 3% of the edge
    keep = (xs > w * 0.03) & (ys > h * 0.02)
    xs, ys = xs[keep], ys[keep]
    return (xs.min() - 2, ys.min() - 2, xs.max() + 3, ys.max() + 3)


def background(rnd):
    kind = rnd.choice(["felt", "wood", "plain", "noise", "cloth"])
    if kind == "felt":
        base = np.array(rnd.choice([(40, 110, 30), (70, 60, 20), (90, 30, 30), (40, 40, 40)]), float)  # BGR
    elif kind == "wood":
        base = np.array([rnd.randint(40, 90), rnd.randint(70, 120), rnd.randint(110, 170)], float)
    else:
        base = np.array([rnd.randint(20, 230) for _ in range(3)], float)
    img = np.ones((H, W, 3)) * base
    rng = np.random.default_rng(rnd.randint(0, 1 << 30))
    img += rng.normal(0, rnd.uniform(3, 14), (H, W, 3))
    if kind == "wood":
        img += (12 * np.sin(np.arange(W) / rnd.uniform(5, 25)))[None, :, None]
    if kind == "cloth":
        img += (10 * np.sin(np.arange(H) / 3.0))[:, None, None] * (10 * np.sin(np.arange(W) / 3.0))[None, :, None] / 10
    # some clutter: chips, a hand-ish blob
    for _ in range(rnd.randint(0, 6)):
        c = (rnd.randint(0, 255), rnd.randint(0, 255), rnd.randint(0, 255))
        cv2.circle(img, (rnd.randint(0, W), rnd.randint(0, H)), rnd.randint(10, 40), c, -1)
    return np.clip(img, 0, 255).astype(np.float32)


def layout(n, kind, card_h, rnd):
    """Affine placements (centre x, y, angle degrees) for n cards, in drawing order."""
    cw = card_h * 2 / 3
    out = []
    if kind == "fan":
        spread = rnd.uniform(6, 16)
        px, py = W / 2 + rnd.uniform(-80, 80), H * rnd.uniform(0.8, 1.1)
        radius = card_h * rnd.uniform(0.7, 1.1)
        a0 = -spread * (n - 1) / 2
        for i in range(n):
            a = a0 + i * spread
            t = math.radians(a)
            out.append((px + radius * math.sin(t), py - radius * math.cos(t), a))
    elif kind == "row":
        gap = cw * rnd.uniform(1.03, 1.25)
        x0 = W / 2 - gap * (n - 1) / 2 + rnd.uniform(-40, 40); y = H / 2 + rnd.uniform(-60, 60)
        for i in range(n):
            out.append((x0 + i * gap + rnd.uniform(-5, 5), y + rnd.uniform(-6, 6), rnd.uniform(-5, 5)))
    elif kind == "pair":
        x, y = W / 2 + rnd.uniform(-100, 100), H / 2 + rnd.uniform(-60, 60)
        a = rnd.uniform(-25, 25)
        off = cw * rnd.uniform(0.3, 0.7)
        out = [(x, y, a), (x + off * math.cos(math.radians(a)), y + off * math.sin(math.radians(a)) + rnd.uniform(-10, 10), a + rnd.uniform(5, 18))]
    else:  # loose
        for _ in range(n):
            out.append((rnd.uniform(cw / 2, W - cw / 2), rnd.uniform(card_h / 2, H - card_h / 2), rnd.uniform(-40, 40)))
    return out


def scene(deck, boxes, rnd):
    kind = rnd.choice(["fan", "fan", "row", "row", "pair", "loose", "closeup", "closeup", "far", "far"])
    n = {"fan": rnd.randint(2, 7), "row": rnd.randint(3, 5), "pair": 2, "loose": rnd.randint(1, 5), "closeup": rnd.randint(2, 5), "far": rnd.randint(1, 5)}[kind]
    codes = rnd.sample(list(deck), n)
    # Close-ups: a few fanned cards filling the frame, corner symbols large (photos taken up close).
    # Far: a board seen from across the table, corner symbols small.
    card_h = {"fan": rnd.uniform(160, 320), "closeup": rnd.uniform(420, 800), "far": rnd.uniform(50, 110)}.get(kind, rnd.uniform(110, 300))
    if kind == "closeup": kind = "fan"
    if kind == "far": kind = rnd.choice(["row", "loose"])
    img = background(rnd)
    owner = -np.ones((H, W), np.int32)  # which card is on top at each pixel
    corners = []  # per card: two index quads (4x2) in scene coords
    for i, ((cx, cy, ang), code) in enumerate(zip(layout(n, kind, card_h, rnd), codes)):
        card = deck[code]
        ch, cw = card.shape[:2]
        s = card_h / ch
        M = cv2.getRotationMatrix2D((cw / 2, ch / 2), -ang, s)
        M[0, 2] += cx - cw / 2; M[1, 2] += cy - ch / 2
        warped = cv2.warpAffine(card, M, (W, H), flags=cv2.INTER_AREA if s < 1 else cv2.INTER_LINEAR, borderMode=cv2.BORDER_CONSTANT, borderValue=(0, 0, 0, 0))
        alpha = warped[:, :, 3:4].astype(np.float32) / 255
        # a slight shadow on what's underneath, then the card
        sh = cv2.GaussianBlur(alpha[:, :, 0], (0, 0), 3)
        sh = np.roll(np.roll(sh, 3, 0), 3, 1)[:, :, None]
        img = img * (1 - 0.35 * sh * (1 - alpha))
        tint = np.array([rnd.uniform(0.92, 1.0), rnd.uniform(0.94, 1.0), 1.0])  # warm/cool paper
        img = img * (1 - alpha) + warped[:, :, :3] * tint * alpha
        owner[alpha[:, :, 0] > 0.5] = i
        x0, y0, x1, y1 = boxes[code]
        tl = np.array([[x0, y0], [x1, y0], [x1, y1], [x0, y1]], float)
        br = np.array([[cw - x, ch - y] for x, y in tl])  # the upside-down copy, bottom-right
        def tf(p): return np.c_[p, np.ones(4)] @ M.T
        corners.append((tf(tl), tf(br)))

    # perspective / tilt of the whole scene
    d = rnd.uniform(0, 0.12) * W
    src = np.float32([[0, 0], [W, 0], [W, H], [0, H]])
    dst = np.float32([[rnd.uniform(0, d), rnd.uniform(0, d)], [W - rnd.uniform(0, d), rnd.uniform(0, d)],
                      [W - rnd.uniform(0, d), H - rnd.uniform(0, d)], [rnd.uniform(0, d), H - rnd.uniform(0, d)]])
    P = cv2.getPerspectiveTransform(src, dst)
    # sometimes view from the other side of the table, or turned
    if rnd.random() < 0.15:
        R = cv2.getRotationMatrix2D((W / 2, H / 2), rnd.choice([90, 180, 270]) + rnd.uniform(-10, 10), 1.0)
        P = np.r_[R, [[0, 0, 1]]] @ P
    img = cv2.warpPerspective(img, P, (W, H), borderMode=cv2.BORDER_REFLECT)
    owner = cv2.warpPerspective(owner.astype(np.float32), P, (W, H), flags=cv2.INTER_NEAREST, borderValue=-1).astype(np.int32)

    labels = []
    for i, (tl, br) in enumerate(corners):
        for q in (tl, br):
            pq = cv2.perspectiveTransform(q[None].astype(np.float32), P)[0]
            x0, y0 = pq.min(0); x1, y1 = pq.max(0)
            if x1 < 0 or y1 < 0 or x0 >= W or y0 >= H or x1 - x0 < 4 or y1 - y0 < 6:
                continue
            mask = np.zeros((H, W), np.uint8)
            cv2.fillConvexPoly(mask, pq.astype(np.int32), 1)
            area = mask.sum()
            if area == 0: continue
            if ((owner == i) & (mask > 0)).sum() / area < 0.6:
                continue
            x0, y0, x1, y1 = max(0, x0), max(0, y0), min(W, x1), min(H, y1)
            cls = RANKS.index(codes[i][0]) * 4 + SUITS.index(codes[i][1])
            labels.append((cls, (x0 + x1) / 2 / W, (y0 + y1) / 2 / H, (x1 - x0) / W, (y1 - y0) / H))

    # light: a gradient, a glossy highlight, colour cast; then blur, noise, JPEG
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    g = 1 + rnd.uniform(-0.35, 0.15) * (xx * math.cos(rnd.uniform(0, 6.3)) + yy * math.sin(rnd.uniform(0, 6.3))) / max(W, H)
    img = img * g[:, :, None]
    if rnd.random() < 0.4:
        hx, hy, hr = rnd.uniform(0, W), rnd.uniform(0, H), rnd.uniform(30, 150)
        img += 90 * rnd.uniform(0.3, 1) * np.exp(-((xx - hx) ** 2 + (yy - hy) ** 2) / (2 * hr * hr))[:, :, None]
    img *= np.array([rnd.uniform(0.85, 1.1), rnd.uniform(0.9, 1.05), rnd.uniform(0.85, 1.15)])
    img = np.clip(img, 0, 255).astype(np.uint8)
    if rnd.random() < 0.7:
        k = rnd.choice([3, 5])
        img = cv2.GaussianBlur(img, (k, k), rnd.uniform(0.3, 1.6))
    if rnd.random() < 0.3:  # a little motion blur
        k = rnd.choice([3, 5, 7]); ker = np.zeros((k, k), np.float32); ker[k // 2, :] = 1
        ker = cv2.warpAffine(ker, cv2.getRotationMatrix2D(((k - 1) / 2, (k - 1) / 2), rnd.uniform(0, 180), 1), (k, k))
        img = cv2.filter2D(img, -1, ker / max(ker.sum(), 1e-6))
    noise = np.random.default_rng(rnd.randint(0, 1 << 30)).normal(0, rnd.uniform(2, 9), img.shape)
    img = np.clip(img + noise, 0, 255).astype(np.uint8)
    ok, enc = cv2.imencode(".jpg", img, [cv2.IMWRITE_JPEG_QUALITY, rnd.randint(55, 92)])
    return cv2.imdecode(enc, cv2.IMREAD_COLOR), labels


def main():
    """DECK_DIR: one deck, or a folder of decks (d000, d001, ...); with --mix MAIN_DECK, half the
    scenes use MAIN_DECK and half a random one of the others."""
    deck_dir, out, n, seed = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4])
    subdirs = sorted(d for d in glob.glob(os.path.join(deck_dir, "d*")) if os.path.isdir(d))
    decks = [load_deck(d) for d in subdirs] if subdirs else [load_deck(deck_dir)]
    main_deck = load_deck(sys.argv[sys.argv.index("--mix") + 1]) if "--mix" in sys.argv else None
    os.makedirs(f"{out}/images", exist_ok=True); os.makedirs(f"{out}/labels", exist_ok=True)
    rnd = random.Random(seed)
    for k in range(n):
        deck, boxes = main_deck if main_deck and rnd.random() < 0.5 else rnd.choice(decks)
        img, labels = scene(deck, boxes, rnd)
        name = f"{seed:03d}{k:05d}"
        cv2.imwrite(f"{out}/images/{name}.jpg", img)
        with open(f"{out}/labels/{name}.txt", "w") as f:
            for c, x, y, w, h in labels:
                f.write(f"{c} {x:.5f} {y:.5f} {w:.5f} {h:.5f}\n")


if __name__ == "__main__":
    main()
