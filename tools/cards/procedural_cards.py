"""Procedural card faces in many fonts, so the detector learns "a 7" rather than one deck's 7.

    python procedural_cards.py OUT_DIR DECKS SEED

Writes DECKS decks of 52 cards (OUT/dNNN/As.png, 360x540 RGBA). Each deck picks a rank
font from this machine's fonts (only faces that draw A K Q J 10 2-9 legibly), a suit
symbol style, colours, corner layout and size, and a centre: suit pips, or a framed
coloured picture standing in for court-card art.
"""
import glob, os, random, sys
import numpy as np
from PIL import Image, ImageDraw, ImageFont

W, H = 360, 540
RANKS = "23456789TJQKA"
SUITS = "shdc"
SYMBOL = {"s": "♠", "h": "♥", "d": "♦", "c": "♣"}
SKIP = ("Ornament", "Dingbat", "Webdings", "Wingding", "Symbol", "LastResort", "Emoji", "Braille", "Zapfino",
        "Bodoni 72 Smallcaps", "Chancery", "Brush", "Herculanum", "Party", "Noteworthy", "Snell", "Savoye", "Bradley",
        "Trattatello", "Mishafi", "Farisi", "Diwan", "Chalkduster", "Papyrus", "Phosphate", "Luminari")


def fonts_with(chars, size=60):
    out = []
    paths = sorted(set(glob.glob("/System/Library/Fonts/*.tt?") + glob.glob("/System/Library/Fonts/Supplemental/*.tt?") + glob.glob("/Library/Fonts/*.tt?")))
    for p in paths:
        if any(s.lower() in p.lower() for s in SKIP): continue
        for idx in range(3 if p.endswith(".ttc") else 1):
            try:
                f = ImageFont.truetype(p, size, index=idx)
                imgs = []
                for ch in chars:
                    im = Image.new("L", (size * 2, size * 2), 0)
                    ImageDraw.Draw(im).text((size, size), ch, fill=255, font=f, anchor="mm")
                    imgs.append(np.asarray(im))
            except Exception:
                continue
            if any(a.sum() < 255 * 20 for a in imgs) or len({a.tobytes() for a in imgs}) < len(chars):
                continue
            out.append((p, idx))
    return out


def rank_text(r):
    return "10" if r == "T" else r


def draw_suit(d, cx, cy, size, s, style, font, color):
    if style == "font" and font is not None:
        d.text((cx, cy), SYMBOL[s], fill=color, font=ImageFont.truetype(font[0], int(size * 1.3), index=font[1]), anchor="mm")
        return
    # simple drawn shapes
    r = size / 2
    if s == "d":
        d.polygon([(cx, cy - r), (cx + r * 0.75, cy), (cx, cy + r), (cx - r * 0.75, cy)], fill=color)
    elif s == "h":
        d.ellipse([cx - r, cy - r * 0.8, cx, cy + r * 0.1], fill=color); d.ellipse([cx, cy - r * 0.8, cx + r, cy + r * 0.1], fill=color)
        d.polygon([(cx - r * 0.97, cy - r * 0.2), (cx + r * 0.97, cy - r * 0.2), (cx, cy + r)], fill=color)
    elif s == "s":
        d.ellipse([cx - r, cy - r * 0.2, cx, cy + r * 0.6], fill=color); d.ellipse([cx, cy - r * 0.2, cx + r, cy + r * 0.6], fill=color)
        d.polygon([(cx - r * 0.97, cy + r * 0.25), (cx + r * 0.97, cy + r * 0.25), (cx, cy - r)], fill=color)
        d.polygon([(cx, cy + r * 0.2), (cx - r * 0.35, cy + r), (cx + r * 0.35, cy + r)], fill=color)
    else:
        for dx, dy in ((0, -0.45), (-0.45, 0.1), (0.45, 0.1)):
            d.ellipse([cx + dx * r - r * 0.42, cy + dy * r - r * 0.42, cx + dx * r + r * 0.42, cy + dy * r + r * 0.42], fill=color)
        d.polygon([(cx, cy + r * 0.1), (cx - r * 0.3, cy + r), (cx + r * 0.3, cy + r)], fill=color)


def make_deck(out, rnd, rank_fonts, suit_fonts):
    rf = rnd.choice(rank_fonts)
    style = "font" if suit_fonts and rnd.random() < 0.6 else "shape"
    sf = rnd.choice(suit_fonts) if style == "font" else None
    red = (rnd.randint(170, 230), rnd.randint(0, 40), rnd.randint(0, 50))
    black = (rnd.randint(0, 30),) * 3
    paper = tuple(rnd.randint(238, 255) for _ in range(3))
    rank_size = rnd.randint(40, 70)
    suit_size = int(rank_size * rnd.uniform(0.55, 0.9))
    mx, my = rnd.randint(10, 26), rnd.randint(10, 26)
    center = rnd.choice(["pips", "pips", "picture"])
    frame = rnd.random() < 0.3
    os.makedirs(out, exist_ok=True)
    boxes = {}
    for r in RANKS:
        for s in SUITS:
            col = red if s in "hd" else black
            im = Image.new("RGBA", (W, H), (0, 0, 0, 0))
            d = ImageDraw.Draw(im)
            d.rounded_rectangle([0, 0, W - 1, H - 1], radius=rnd.randint(14, 26), fill=paper + (255,), outline=(180, 180, 180, 255), width=2)
            if frame:
                d.rectangle([mx + rank_size, my + 6, W - mx - rank_size, H - my - 6], outline=col + (255,), width=2)
            # centre
            if center == "pips" and r not in "JQK":
                n = 1 if r == "A" else (10 if r == "T" else int(r))
                cols = 1 if n < 4 else 2 + (n >= 7 and n % 2 == 1)
                rows = max(1, -(-n // max(cols, 1)))
                k = 0
                big = 90 if n == 1 else 44
                for i in range(rows):
                    for j in range(cols):
                        if k >= n: break
                        x = W / 2 + (j - (cols - 1) / 2) * 90
                        y = H / 2 + (i - (rows - 1) / 2) * (300 / max(rows, 1))
                        draw_suit(d, x, y, big, s, style, sf, col + (255,)); k += 1
            else:
                x0, y0 = int(W * 0.24), int(H * 0.18)
                d.rectangle([x0, y0, W - x0, H - y0], outline=col + (255,), width=3)
                for _ in range(14):
                    c = tuple(rnd.randint(0, 255) for _ in range(3)) + (255,)
                    a, b = rnd.randint(x0, W - x0), rnd.randint(y0, H - y0)
                    d.rectangle([a, b, min(W - x0, a + rnd.randint(8, 60)), min(H - y0, b + rnd.randint(8, 60))], fill=c)
            # corner index, top-left, and the same turned 180 degrees at bottom-right
            corner = Image.new("RGBA", (rank_size * 2, int(rank_size * 2.2)), (0, 0, 0, 0))
            cd = ImageDraw.Draw(corner)
            fnt = ImageFont.truetype(rf[0], rank_size, index=rf[1])
            cx = rank_size * 0.55
            cd.text((cx, rank_size * 0.5), rank_text(r), fill=col + (255,), font=fnt, anchor="mm")
            draw_suit(cd, cx, rank_size * 0.5 + rank_size * 0.55 + suit_size * 0.5, suit_size, s, style, sf, col + (255,))
            im.alpha_composite(corner, (mx, my))
            im.alpha_composite(corner.rotate(180), (W - mx - corner.width, H - my - corner.height))
            im.save(f"{out}/{r}{s}.png")
            # exact corner-index box (ink of rank + suit), top-left
            bx0, by0, bx1, by1 = corner.getbbox()
            boxes[r + s] = [mx + bx0 - 2, my + by0 - 2, mx + bx1 + 2, my + by1 + 2]
    import json
    json.dump(boxes, open(f"{out}/boxes.json", "w"))


def main():
    out, decks, seed = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
    rnd = random.Random(seed)
    rank_fonts = fonts_with(["A", "K", "Q", "J", "10", "2", "3", "4", "5", "6", "7", "8", "9"])
    suit_fonts = fonts_with(["♠", "♥", "♦", "♣"])
    print(len(rank_fonts), "rank fonts,", len(suit_fonts), "suit fonts", flush=True)
    for k in range(decks):
        make_deck(f"{out}/d{k:03d}", rnd, rank_fonts, suit_fonts)


if __name__ == "__main__":
    main()
