"""Runs android/app/src/main/assets/sudoku.lua in real Lua 5.4 against a fake Halo
`frame` API: the camera transfer, the solved grid, messages, buttons.
    uv run --no-project --with lupa==2.4 --with pytest python -m pytest android/luatest -q
"""
import math
from pathlib import Path

import lupa
import pytest

ASSETS = Path(__file__).resolve().parents[1] / "app/src/main/assets"
SRC = (ASSETS / "sudoku.lua").read_text()
DATA = (ASSETS / "bmsg" / "data.lua").read_text()
ACK = "\x01\x00\x00"
JPEG = bytes(range(256)) * 40 + b"\xff\xd9"  # 10 KB of fake image


class FakeHalo:
    def __init__(self, hz=50, mtu_len=244, flaky_send=0, bitmaps=True):
        self.hz, self.t = hz, 1000.0
        self.lua = lupa.LuaRuntime(unpack_returned_tuples=True, encoding="latin-1")
        self.sent, self.drawn, self.callbacks = [], [], {}
        self.captures, self.camera_power, self.power_save = [], [], []
        self.image, self.read_pos, self.ready_after = b"", 0, 0.0
        self.flaky = flaky_send
        L = self.lua
        g = L.globals()
        frame = L.table()
        frame.HARDWARE_VERSION = "Halo"
        frame.sleep = lambda *a: (_ for _ in ()).throw(AssertionError("frame.sleep must not be used"))
        frame.bluetooth = L.table(send=self._send, max_length=lambda: mtu_len,
                                  receive_callback=lambda f: self.callbacks.__setitem__("rx", f))
        frame.display = L.table(clear=lambda *a: self.drawn.append(("<clear>",)),
                                text=lambda s, x, y, c: self.drawn.append((s, x, y, c)),
                                circle=lambda *a: self.drawn.append(("<dot>",)),
                                line=lambda *a: self.drawn.append(("<line>",) + tuple(a)),
                                rect=lambda *a: self.drawn.append(("<rect>",) + tuple(a)),
                                power_save=lambda on: self.power_save.append(bool(on)))
        self.palette = {}
        if bitmaps:
            frame.display.bitmap = lambda x, y, w, colors, offset, data: self.drawn.append(
                ("<bitmap>", x, y, w, colors, offset, data.encode("latin-1")))
            frame.display.assign_color = lambda i, r, g, b: self.palette.__setitem__(i, (r, g, b))
        frame.camera = L.table(capture=self._capture, image_ready=lambda: self.t >= self.ready_after,
                               read=self._read, power_save=lambda on: self.camera_power.append(bool(on)))
        frame.button = L.table(single=lambda f: self.callbacks.__setitem__("single", f),
                               double=lambda f: self.callbacks.__setitem__("double", f),
                               long=lambda f: self.callbacks.__setitem__("long", f))
        frame.time = L.table(utc=lambda *a: self.t)
        g.frame = frame
        L.execute("frame.yield = coroutine.yield")
        g.SRC, g.LIB_data = SRC, DATA
        L.execute("""
            package.preload["data"] = function() return assert(load(LIB_data, "data.lua"))() end
            CO = coroutine.create(function() assert(load(SRC, 'sudoku.lua'))() end)
            function STEP() local ok, err = coroutine.resume(CO); return {ok, tostring(err)} end
        """)

    def _send(self, s):
        if self.flaky:
            self.flaky -= 1
            raise RuntimeError("busy")
        assert len(s) <= 244
        self.sent.append(s)

    def _capture(self, cfg):
        self.captures.append(dict(cfg.items()))
        self.image, self.read_pos, self.ready_after = JPEG, 0, self.t + 0.3

    def _read(self, n):
        if self.read_pos >= len(self.image):
            return None
        chunk = self.image[self.read_pos:self.read_pos + n]
        self.read_pos += n
        return chunk.decode("latin-1")

    def step(self, n=1):
        for _ in range(n):
            r = self.lua.globals().STEP()
            assert r[1], r[2]
            self.t += 1.0 / self.hz

    def wait(self, seconds):
        self.step(max(1, round(seconds * self.hz)))

    def send_text(self, text):
        payload = text.encode("latin-1")
        self.callbacks["rx"]((bytes([0x10, len(payload) >> 8, len(payload) & 0xFF]) + payload).decode("latin-1"))

    def photo(self):
        chunks = [s for s in self.sent if s and s[0] in "\x07\x08"]
        assert chunks and chunks[-1] == "\x08"
        return "".join(c[1:] for c in chunks[:-1]).encode("latin-1"), chunks

    def texts(self):
        return [d for d in self.drawn if not d[0].startswith("<")]


@pytest.fixture
def halo():
    h = FakeHalo()
    h.step()
    return h


def test_boots_ready_with_camera_and_display_asleep(halo):
    assert halo.sent[0] == "R"
    assert halo.camera_power == [True]
    assert halo.power_save[-1] is True


def test_button_takes_a_photo_and_streams_it_in_order(halo):
    halo.callbacks["single"]()
    assert halo.captures == [{"quality": "HIGH"}]
    assert "P" in halo.sent
    halo.wait(3)
    jpeg, chunks = halo.photo()
    assert jpeg == JPEG
    assert all(len(c) <= 241 for c in chunks)  # 240 bytes + the flag
    assert halo.camera_power[-1] is True       # camera back to sleep


def test_phone_can_ask_for_a_photo(halo):
    halo.send_text("P")
    halo.wait(3)
    assert halo.photo()[0] == JPEG


def test_a_second_press_during_a_photo_is_ignored(halo):
    halo.callbacks["single"]()
    halo.callbacks["single"]()
    halo.wait(3)
    assert len(halo.captures) == 1


def test_busy_radio_is_retried_not_dropped():
    h = FakeHalo(flaky_send=50)
    h.step()
    h.callbacks["single"]()
    h.wait(3)
    assert h.photo()[0] == JPEG


def test_small_mtu_means_small_chunks():
    h = FakeHalo(mtu_len=100)
    h.step()
    h.callbacks["single"]()
    h.wait(5)
    jpeg, chunks = h.photo()
    assert jpeg == JPEG and max(len(c) for c in chunks) <= 100


def test_camera_timeout_reports_an_error(halo):
    halo.callbacks["single"]()
    halo.ready_after = 1e9
    halo.wait(6)
    assert any(s.startswith("E") and "camera timed out" in s for s in halo.sent)
    halo.callbacks["single"]()  # can try again
    assert len(halo.captures) == 2


GIVENS = "530070000600195000098000060800060003400803001700020006060000280000419005000080079"
SOLVED = "534678912672195348198342567859761423426853791713924856961537284287419635345286179"


def test_draws_large_digits_inside_the_round_screen(halo):
    halo.send_text(f"G|{GIVENS}|{SOLVED}")
    halo.step()
    assert halo.texts() == []
    images = [d for d in halo.drawn if d[0] == "<bitmap>"]
    assert len(images) == 81
    # 2-bit images, about twice the height of the built-in 8 px font
    for _, x, y, w, colors, offset, data in images:
        h = len(data) * 4 // w
        assert colors == 4 and w * h == len(data) * 4 and h >= 16
        # the whole image inside its 20 px cell (lines at multiples of 20 from the grid's corner)
        assert (x - 39) % 20 >= 1 and (x - 39) % 20 + w <= 20 and (y - 39) % 20 >= 1 and (y - 39) % 20 + h <= 20
        # and inside the circle of radius 128 around the centre
        for cx, cy in ((x, y), (x + w - 1, y), (x, y + h - 1), (x + w - 1, y + h - 1)):
            assert math.hypot(cx - 129, cy - 129) < 128
    # givens use the grey shades (offset 0), answers the green ones (offset 3)
    first = sorted(images, key=lambda d: (d[2], d[1]))[:3]
    assert [d[5] for d in first] == [0, 0, 3]
    assert sum(d[5] == 0 for d in images) == sum(c != "0" for c in GIVENS)
    assert halo.palette[3] == (0x8E, 0x8E, 0x93) and halo.palette[6] == (0x30, 0xD1, 0x58)
    # the same digit is the same image; different digits differ
    by_digit = {}
    for d, img in zip(SOLVED, sorted(images, key=lambda d: (d[2], d[1]))):
        by_digit.setdefault(d, set()).add(img[6])
    assert all(len(v) == 1 for v in by_digit.values()) and len({next(iter(v)) for v in by_digit.values()}) == 9


def test_without_bitmaps_falls_back_to_the_built_in_font():
    halo = FakeHalo(bitmaps=False)
    halo.step()
    halo.send_text(f"G|{GIVENS}|{SOLVED}")
    halo.step()
    digits = halo.texts()
    assert len(digits) == 81
    greys = [d for d in digits if d[3] == 0x8E8E93]
    greens = [d for d in digits if d[3] == 0x30D158]
    assert len(greys) == sum(c != "0" for c in GIVENS) and len(greens) == 81 - len(greys)
    # every digit inside the circle of radius 128 around the centre
    for s, x, y, c in digits:
        assert math.hypot(x + 4 - 129, y + 4 - 129) < 128
    # first row: given 5, given 3, then a solved 4
    first = sorted(digits, key=lambda d: (d[2], d[1]))[:3]
    assert [(d[0], d[3]) for d in first] == [("5", 0x8E8E93), ("3", 0x8E8E93), ("4", 0x30D158)]
    assert halo.power_save[-1] is False


def test_bad_grid_message_is_ignored(halo):
    halo.send_text("G|123|456")
    halo.step()
    assert halo.texts() == []


def test_message_then_clears(halo):
    halo.send_text("M|16729402|No sudoku found|try again|2")
    halo.step()
    assert [t[0] for t in halo.texts()] == ["No sudoku found", "try again"]
    halo.wait(2.5)
    assert halo.power_save[-1] is True


def test_buttons(halo):
    halo.callbacks["double"]()
    halo.callbacks["long"]()
    assert halo.sent[-2:] == ["W", "L"]


def test_real_loop_stands_by_when_idle():
    h = FakeHalo()
    h.lua.execute("frame.yield = nil")
    h.lua.execute("STANDBYS = 0; frame.standby = function(s) STANDBYS = STANDBYS + 1; coroutine.yield() end")
    h.lua.execute("CO = coroutine.create(function() assert(load(SRC, 'sudoku.lua'))() end)")
    h.step(5)
    assert h.lua.globals().STANDBYS == 5  # idle: rests between passes; a photo in flight skips it
