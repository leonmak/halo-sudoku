# Halo Sudoku

Look at a sudoku, press the button on your Brilliant Labs Halo glasses, and the solved
grid appears on the glasses a few seconds later.

```
Halo (sudoku.lua) ──BLE: 640 px JPEG──► Android: find grid → read digits → solve ──BLE──► Halo draws the answer
```

<table>
<tr>
<td width="33%"><img src="docs/app_photo_read.png" alt="The app with a 640x480 frame showing a small newspaper sudoku: the grid outlined in green, the solved grid below"></td>
<td width="33%"><img src="docs/app_solved.png" alt="The solved grid on the phone: printed digits in black, answers in green"></td>
<td width="33%"><img src="docs/glasses_grid_preview.png" alt="Rendered preview of the answer grid on the glasses' round display"></td>
</tr>
<tr>
<td>The phone finds the grid in what Halo's camera would see from 25 cm (640×480, simulated: a newspaper puzzle with pencil notes)…</td>
<td>…reads the printed digits (black) and solves it (green).</td>
<td>On the glasses: printed digits grey, answers green (a rendered preview of the round display, not a photo).</td>
</tr>
</table>

Pairing with the glasses, the Lua upload and ACK-paced messaging are handled by `HaloLink`.
The photo uses brilliant-msg's
camera message format (`0x07` chunks, `0x08` end). Everything runs on the phone: no server, no network.

## How a photo becomes an answer
1. **Find the grid** (`core/.../GridFinder.kt`, pure Kotlin). Adaptive threshold, then connected blobs of ink.
   Candidates must be roughly square and made of lines. Each is checked for **gridness**: ink where the 10+10
   grid lines should be, paper between them. This stops the edge of a page on a dark desk from passing as a grid.
   The four corners are the blob's extreme points, and a homography flattens the grid to 450×450.
   A blob that lost a border to clutter it touches (a page edge, a hand) is tried with each side pushed out by
   one cell. Grid finding runs at two ink thresholds, so a textured background doesn't merge with the grid.
2. **Which cells hold a digit.** Per cell, grid lines are erased first (ink running nearly all the way across,
   near the cell's edges). Then the biggest blob that isn't a line remnant or a speck counts. Large digits
   sitting close to a line, common on screens, are kept.
   **Pencil notes** in a half-solved newspaper puzzle are dropped: each mark's darkness is measured against
   its own cell's paper. When the marks split clearly into dark (printed) and faint (pencil), the faint ones
   are ignored. In the test photo, pencil scored 25–26 and print 77–98.
3. **Read the digits** with PaddleOCR's **PP-OCRv5 mobile** text recognizer (Apache-2.0, from Hugging Face),
   run on the phone by ONNX Runtime (`PaddleDigitReader`). Each filled cell goes in as a 48×48 image.
   The model's output layer is trimmed to "blank" plus 1–9 (`tools/slim_ppocr.py`): 16.5 MB → 7.6 MB, and
   its weights are stored as float16 (`tools/fp16_weights.py`): 3.9 MB, same answers. Cells it's less than 80% sure of, and the less sure of any two that clash, go to ML Kit's text
   recognizer as a fallback (`MlKitReader`, digits lined up in a strip).
4. **Which way up.** Digit shapes say whether the grid is sideways (printed digits are taller than wide).
   Then the cells are read as they are and half-turned. The orientation the model is most confident in wins:
   on the real photos, about 1.00 average confidence upright against 0.3–0.5 upside down. Without the model,
   ML Kit's text angle (about 180° for upside-down text) does the same job.
5. **Solve** (`solver/Sudoku.kt`). Bitmask backtracking, most-constrained cell first. It reports clashing
   givens by cell, no solution, too few clues, or more than one answer (a sign of a misread digit).

If more cells are unclear than read, the grid was probably placed wrong. The app then says it couldn't read
the puzzle instead of asking for corrections. Otherwise, if anything is unclear, the phone shows the grid with **orange** (unreadable) or **red** (clashing) cells.
Tap one and pick the right digit; it re-solves and sends the answer to the glasses.

## Without the glasses, and on the phone
Everything after the photo runs on the phone, offline. **Use a photo** (or sharing a photo into the app) goes
through the same steps as a photo from the glasses.
- **Grid finding and solving:** plain Kotlin, no model.
- **Digit reading:** the trimmed PaddleOCR model (3.9 MB) on ONNX Runtime (about 18 MB of native code on
  arm64), plus ML Kit as the fallback (about 12 MB). The release APK is 36 MB and carries only arm64-v8a
  (phones, and emulators on Apple silicon). Debug builds add x86_64 for emulators on Intel and are unminified,
  so they're over twice that size.
- **Speed on an ASUS Zenfone 10:** 0.6 s per photo (0.4 s of it reading the cells). The first read after
  launch takes about 2 s while the model loads.

## Install
**From a release:** download `halo-sudoku-<version>.apk` from
[Releases](https://github.com/leonmak/halo-sudoku/releases/latest) on the phone and open it. Android asks
you to allow installs from your browser or file manager the first time. It runs on Android 10 or newer, on
64-bit ARM phones (nearly every phone from the last several years). Later releases are signed with the same key, so they install over the old version and keep
your settings.

**From source:** with the Android SDK installed,
```bash
cd android && ./gradlew :app:installDebug      # or :app:assembleRelease for a minified APK
```
Release builds use the key described by `~/.android/halo-sudoku-release.properties` (or the file in
`$HALO_SIGNING`) if there is one, and the debug key if not.

## Use
- Open **Halo Sudoku** and grant Bluetooth and notifications. Android asks to pair with the glasses the first
  time (hold their button 5 s if they're bonded to another phone).
- **On the glasses:** press = take a photo, double press = show the answer again, hold = clear.
- **Without glasses:** **Use a photo**, or share a photo into the app from the gallery or camera.
- On the glasses, the answer is a 9×9 grid (20 px cells) fitted inside the round display: given digits grey,
  answers green. The digits are drawn as small images about 17 px tall, filling their cells (Atkinson Hyperlegible
  Bold, SIL OFL 1.1; `tools/digit_glyphs.py` writes them into `sudoku.lua`). Glasses without `frame.display.bitmap`
  get the built-in 8 px font. Preview: `docs/glasses_grid_preview.png`.

Tips: fill as much of the view as you can with the puzzle, keep it flat and well lit, hold still.

## Code
| Path | What |
|---|---|
| `android/app/src/main/assets/sudoku.lua` | Glasses app: non-blocking camera capture and streaming, the grid display, buttons |
| `android/core/` | Pure Kotlin: image ops, grid finder, digit assignment and orientation, solver (no Android, tested on the JVM) |
| `android/app/.../ocr/MlKitReader.kt` | ML Kit text recognition → glyphs with boxes and angles |
| `android/app/.../service/` | `SudokuService` keeps the glasses connected; `Session` runs photo → answer |
| `android/app/.../ble/` | `HaloLink` (with photo reassembly) and the wire protocol |

## Tests
| Suite | Command |
|---|---|
| Core (25): solver, real photos, grid finding on generated photos (perspective, turned, sideways, small in a 640 px frame, desk clutter), reading, orientation | `cd android && ./gradlew :core:test` |
| App (3): protocol | `cd android && ./gradlew :app:testDebugUnitTest` |
| Glasses Lua (13), real Lua 5.4 with brilliant-msg's data.lua: photo streaming, retries, small MTU, timeout, large digits inside the round screen, 8 px fallback | `uv run --no-project --with lupa==2.4 --with pytest python -m pytest android/luatest -q` |

**Real photos** (`core/src/test/resources/photos`, sources and licences in `ATTRIBUTION.md`), checked in
`RealPhotosTest` for grid and cells, and in the app on an emulator with real ML Kit:

| Photo | Result in the app |
|---|---|
| Newspaper, blurred, pencil notes in empty cells | All 32 printed digits exact, pencil ignored, solved (also on a real phone) |
| In-flight card, blue print, dim | All 31 exact, solved |
| Clean digital grid filling the frame | All 41 exact, solved |
| Phone photo of a laptop screen: white grid on a dark page, thin lines, no border | All 36 exact, solved (also on a real phone) |

These four are read by the PaddleOCR model alone, without the ML Kit fallback (`PaddleReaderTest`). Tested
cell by cell, it got 104 of 104 digits right; ML Kit on its own missed many single digits.
| Wooden board game (tiles, shadows, tray of spare tiles) | Not readable yet: says so |
| Puzzle book in hand (two puzzles, pen, curved page) | Not readable yet: grid placed wrong; says so |

The last two are in the test set as known-hard. They're reported on each run, but don't fail the build.

**Also checked on an emulator with real ML Kit** (photos rendered with Pillow, loaded with
`adb shell am start -n xyz.halo.sudoku/.ui.MainActivity --es debug_image <path in app files>`):
- Angled photo, 1280×960: all 30 digits read, solved correctly.
- Sideways photo: all 30 read at 90°, solved.
- Glasses-sized photo, 640×480 with the grid in a third of the frame: 29 of 30 read; the last one is marked
  orange to tap in.
- The newspaper photo scaled to what Halo's camera would see (`tools/halo_frame.py`: 640×480, 81.2° across,
  a 10 cm printed grid): from 20 cm (grid 187 px wide) and 25 cm (149 px) all 32 digits read and solved; from
  30 cm (124 px) 30 read and 2 marked orange to tap in, none wrong.

**Not yet tested on hardware:**
- Halo's real camera images: orientation, focus distance, how small a puzzle it can read.
- Photo transfer time over Bluetooth (about 47 KB at HIGH quality).
- The grid drawing on the real round display.
- `frame.standby()` between loop passes. The loop never calls `frame.sleep()`, which Halo's docs describe as deep sleep.
