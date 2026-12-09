"""Draws the digits 1-9 for the glasses' sudoku grid and writes them into sudoku.lua.

    python digit_glyphs.py FONT.ttf [sudoku.lua]

The glasses' built-in font is 8 px. These digits fill a GLYPH_W x GLYPH_H box, about twice that height, drawn
with frame.display.bitmap: 2 bits a pixel, 4 pixels a byte, first pixel in the high bits,
rows back to back (brilliant-msg's TxSprite layout). Pixel 0 is transparent; 1-3 are three
shades of the colour chosen by the palette offset.

The font used is Atkinson Hyperlegible Bold (Braille Institute of America, SIL Open Font
License 1.1), made for telling similar characters apart. The block between the
"-- BEGIN GLYPHS" and "-- END GLYPHS" lines in sudoku.lua is replaced.
"""
import re, sys
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont

GLYPH_W, GLYPH_H = 16, 17  # the cell is 20 px: 1 px line, the digit fills the 19 px inside
LEVELS = (40, 110, 190)    # grey value thresholds for shades 1, 2, 3


def fit_font(path):
    """The largest size at which every digit is at most GLYPH_W x GLYPH_H."""
    for size in range(40, 6, -1):
        f = ImageFont.truetype(path, size)
        boxes = [f.getbbox(str(d)) for d in range(1, 10)]
        if max(b[3] - b[1] for b in boxes) <= GLYPH_H and max(b[2] - b[0] for b in boxes) <= GLYPH_W:
            return f
    raise SystemExit("font too wide")


def glyph(font, d):
    """Digit d as GLYPH_W*GLYPH_H shades 0-3, centred; all digits share a baseline."""
    img = Image.new("L", (GLYPH_W, GLYPH_H), 0)
    top = min(font.getbbox(str(k))[1] for k in range(1, 10))
    tall = max(font.getbbox(str(k))[3] for k in range(1, 10)) - top
    l, _, r, _ = font.getbbox(str(d))
    ImageDraw.Draw(img).text(((GLYPH_W - (r - l)) / 2 - l, (GLYPH_H - tall) / 2 - top), str(d), fill=255, font=font)
    return [sum(v >= t for t in LEVELS) for v in img.getdata()]


def pack(shades):
    out = bytearray()
    for i in range(0, len(shades), 4):
        a, b, c, e = shades[i:i + 4]
        out.append(a << 6 | b << 4 | c << 2 | e)
    return bytes(out)


def main():
    font = fit_font(sys.argv[1])
    lua_path = Path(sys.argv[2] if len(sys.argv) > 2 else
                    Path(__file__).resolve().parents[1] / "android/app/src/main/assets/sudoku.lua")
    lines = ["-- BEGIN GLYPHS (made by tools/digit_glyphs.py; don't edit by hand)",
             f"local GLYPH_W, GLYPH_H = {GLYPH_W}, {GLYPH_H}",
             "local GLYPHS = {"]
    for d in range(1, 10):
        data = pack(glyph(font, d))
        assert len(data) == GLYPH_W * GLYPH_H // 4
        lines.append('  "' + "".join(f"\\x{b:02x}" for b in data) + f'", -- {d}')
    lines += ["}", "-- END GLYPHS"]
    src = lua_path.read_text()
    block = "\n".join(lines)
    new, n = re.subn(r"-- BEGIN GLYPHS.*?-- END GLYPHS", lambda m: block, src, flags=re.S)
    if n != 1: raise SystemExit("no GLYPHS block in " + str(lua_path))
    lua_path.write_text(new)
    print(f"font size {font.size}, {GLYPH_W}x{GLYPH_H}, written to {lua_path}")


if __name__ == "__main__":
    main()
