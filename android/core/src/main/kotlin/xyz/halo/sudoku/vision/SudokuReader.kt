package xyz.halo.sudoku.vision

import xyz.halo.sudoku.solver.Sudoku

/**
 * Something a text reader found: its text and box, in the coordinates of the image
 * it was given, and the angle it says the text runs at (0 = upright), if it says.
 */
data class Glyph(val text: String, val box: Box, val angle: Double? = null)

/** Reads text from an image (ML Kit on the phone, a fake in tests). */
fun interface DigitReader {
    suspend fun read(sheet: Gray): List<Glyph>
}

/**
 * What came out of a photo. [givens]: the 81 cells as read, 0 = empty.
 * [unread]: cells with something in them that couldn't be read as 1-9.
 * [rotation]: quarter turns clockwise that made the digits upright.
 */
class Reading(val found: FoundGrid, val givens: IntArray, val unread: Set<Int>, val rotation: Int, val upright: Int = 0)

/**
 * Photo → digits. The grid finder says which cells hold a digit. With a [cellReader]
 * (the PaddleOCR digit model on the phone), it says which digit, and the text [reader]
 * only fills in cells it isn't sure of. Without one, the text reader does it all. The
 * camera may be turned relative to the page, so orientations are tried and the one
 * that reads best wins.
 */
class SudokuReader(private val reader: DigitReader, private val cellReader: CellReader? = null) {
    var preferredRotation = 0
    /** How long the last read took, step by step, for the log. */
    var timings = ""
        private set

    suspend fun read(photo: Gray): Reading? {
        val t0 = System.currentTimeMillis()
        val found = GridFinder.find(photo)
        val t1 = System.currentTimeMillis()
        timings = "grid ${t1 - t0} ms"
        if (found == null) return null
        val filled = found.digits.map { it != null }
        if (filled.count { it } < 5) return null
        // Text readers read sideways text too, but misread sideways digits (6/9, 1/-), so
        // settle sideways-or-not from the digits' shapes first: printed digits are taller than wide.
        val turns = if (isSideways(found.digits.filterNotNull())) listOf(1, 3) else listOf(0, 2)
        if (cellReader != null) return readCells(found, filled, turns, cellReader, t1)
        // Each read is filed under the orientation its text was really in. A text reader
        // that sees upside-down text (ML Kit reports about 180 degrees) reads it correctly
        // but in the other orientation's positions: half-turn it back and merge.
        val merged = mutableMapOf<Int, IntArray>()
        val uprightBy = mutableMapOf<Int, Int>()
        var best: Pair<Int, Reading>? = null
        for (k in turns.sortedBy { (it - preferredRotation + 4) % 4 }) {
            val sheet = found.sheet.rotated(k)
            val glyphs = reader.read(sheet)
            val read = assign(glyphs, rotateCells(filled, k))
            val angles = glyphs.mapNotNull { it.angle }.map { wrap180(it) }.sorted()
            val flipped = angles.isNotEmpty() && kotlin.math.abs(angles[angles.size / 2]) > 135
            val e = if (flipped) (k + 2) % 4 else k
            val g = if (flipped) rotateGrid(read, 2) else read
            val into = merged.getOrPut(e) { IntArray(81) }
            for (i in 0 until 81) if (into[i] == 0) into[i] = g[i]
            uprightBy[e] = (uprightBy[e] ?: 0) + g.count { it != 0 }
            timings += ", ${k * 90}° sheet: ${read.count { it != 0 }} read${if (flipped) " upside down" else ""}"

            val mask = rotateCells(filled, e)
            val givens = into.copyOf()
            val unread = mask.indices.filter { mask[it] && givens[it] == 0 }.toSet()
            val reading = Reading(found, givens, unread, e, uprightBy[e]!!)
            val s = score(reading)
            if (best == null || s > best.first || best.second.rotation == e) best = s to reading
            if (unread.isEmpty() && Sudoku.solve(givens).let { it is Sudoku.Result.Solved && it.unique }) break
        }
        val chosen = best!!.second
        preferredRotation = chosen.rotation
        val t2 = System.currentTimeMillis()
        timings += ", read ${t2 - t1} ms"
        if (chosen.unread.isEmpty()) return chosen
        // Text readers can miss a digit standing alone. Line the missed ones up and try again.
        val sheet = found.sheet.rotated(chosen.rotation)
        val cells = chosen.unread.sorted()
        val strip = strip(sheet, cells)
        val again = assignStrip(reader.read(strip), cells.size)
        val givens = chosen.givens.copyOf()
        cells.forEachIndexed { n, i -> if (again[n] != 0) givens[i] = again[n] }
        return Reading(found, givens, cells.filter { givens[it] == 0 }.toSet(), chosen.rotation, chosen.upright)
    }

    /**
     * The cell reader reads every filled cell in each candidate orientation; the
     * orientation it's most confident in overall wins (upside down, most digits look
     * wrong to it). Cells below [CONFIDENT], and the less sure of any two that clash, go
     * to the text reader.
     */
    private suspend fun readCells(found: FoundGrid, filled: List<Boolean>, turns: List<Int>, cells: CellReader, t1: Long): Reading {
        var best: Triple<Int, IntArray, FloatArray>? = null // rotation, digits, confidence
        var bestScore = Double.NEGATIVE_INFINITY
        val c = GridFinder.CELL
        for (k in turns.sortedBy { (it - preferredRotation + 4) % 4 }) {
            val img = found.warped.rotated(k)
            val mask = rotateCells(filled, k)
            val idx = (0 until 81).filter { mask[it] }
            val crops = idx.map { i ->
                val x0 = (i % 9) * c; val y0 = (i / 9) * c
                Gray(c, c, IntArray(c * c) { j -> img[x0 + j % c, y0 + j / c] })
            }
            val guesses = cells.read(crops)
            val digits = IntArray(81); val conf = FloatArray(81)
            var score = 0.0
            idx.forEachIndexed { n, i ->
                digits[i] = guesses[n].digit; conf[i] = guesses[n].confidence
                score += kotlin.math.ln(if (guesses[n].digit == 0) 1e-3 else guesses[n].confidence.toDouble().coerceAtLeast(1e-6))
            }
            timings += ", cells ${k * 90}°: mean confidence %.2f".format(kotlin.math.exp(score / idx.size.coerceAtLeast(1)))
            if (score > bestScore + 1e-9) { bestScore = score; best = Triple(k, digits, conf) }
        }
        val (rotation, digits, conf) = best!!
        preferredRotation = rotation
        val givens = IntArray(81) { if (conf[it] >= CONFIDENT) digits[it] else 0 }
        // Two confident digits that clash: the less sure one is probably wrong.
        for (i in Sudoku.conflicts(givens).sortedBy { conf[it] }) {
            if (Sudoku.conflicts(givens).contains(i)) givens[i] = 0
        }
        val mask = rotateCells(filled, rotation)
        var unread = mask.indices.filter { mask[it] && givens[it] == 0 }
        val t2 = System.currentTimeMillis()
        timings += ", cells ${t2 - t1} ms, ${unread.size} unsure"
        if (unread.isNotEmpty()) {
            // Ask the text reader about just those cells, lined up in a strip.
            val sheet = found.sheet.rotated(rotation)
            val again = assignStrip(reader.read(strip(sheet, unread)), unread.size)
            unread.forEachIndexed { n, i ->
                if (again[n] != 0) {
                    givens[i] = again[n]
                    if (Sudoku.conflicts(givens).contains(i)) givens[i] = 0
                }
            }
            unread = unread.filter { givens[it] == 0 }
            timings += ", text reader ${System.currentTimeMillis() - t2} ms"
        }
        return Reading(found, givens, unread.toSet(), rotation, givens.count { it != 0 })
    }

    companion object {
        /** Below this the cell reader's answer isn't trusted on its own. */
        const val CONFIDENT = 0.8f

        /** A 9x9 grid of digits turned clockwise [k] times. */
        fun rotateGrid(g: IntArray, k: Int): IntArray {
            var out = g
            repeat(((k % 4) + 4) % 4) { val src = out; out = IntArray(81) { i -> src[(8 - i % 9) * 9 + i / 9] } }
            return out
        }

        /** Cell (r, c) after turning the grid clockwise [k] times. */
        fun rotateCells(cells: List<Boolean>, k: Int): List<Boolean> {
            var g = cells
            repeat(((k % 4) + 4) % 4) { val src = g; g = List(81) { i -> src[(8 - i % 9) * 9 + i / 9] } }
            return g
        }

        /** Each glyph character goes to the filled cell under its centre. */
        fun assign(glyphs: List<Glyph>, filled: List<Boolean>): IntArray {
            val out = IntArray(81)
            val cell = GridFinder.CELL.toDouble()
            for (g in glyphs) {
                val chars = g.text.filterNot { it.isWhitespace() }
                if (chars.isEmpty()) continue
                // A word like "53" covering two cells: split its box evenly between its characters.
                val step = (g.box.r - g.box.l).toDouble() / chars.length
                chars.forEachIndexed { n, ch ->
                    val d = digit(ch) ?: return@forEachIndexed
                    val cx = g.box.l + step * (n + 0.5)
                    val c = (cx / cell).toInt(); val r = (g.box.cy / cell).toInt()
                    if (r !in 0..8 || c !in 0..8) return@forEachIndexed
                    val i = r * 9 + c
                    if (filled[i] && out[i] == 0) out[i] = d
                }
            }
            return out
        }

        /** True if most digit boxes are wider than tall: the grid is lying on its side. */
        fun isSideways(boxes: List<Box>): Boolean {
            val wide = boxes.count { (it.r - it.l) > (it.b - it.t) * 1.05 }
            val tall = boxes.count { (it.b - it.t) > (it.r - it.l) * 1.05 }
            return wide > tall
        }

        const val SLOT = GridFinder.CELL
        const val GAP = 30
        const val PAD = 20

        /** The given cells copied side by side in one row, with gaps: reads like a line of text. */
        fun strip(sheet: Gray, cells: List<Int>): Gray {
            val c = GridFinder.CELL
            val out = Gray(PAD * 2 + cells.size * (SLOT + GAP) - GAP, SLOT + PAD * 2)
            cells.forEachIndexed { n, i ->
                val x0 = (i % 9) * c; val y0 = (i / 9) * c
                val dx = PAD + n * (SLOT + GAP)
                for (y in 0 until c) for (x in 0 until c) out[dx + x, PAD + y] = sheet[x0 + x, y0 + y]
            }
            return out
        }

        /** Digits read from a [strip], by slot. */
        fun assignStrip(glyphs: List<Glyph>, slots: Int): IntArray {
            val out = IntArray(slots)
            for (g in glyphs) {
                val chars = g.text.filterNot { it.isWhitespace() }
                if (chars.isEmpty()) continue
                val step = (g.box.r - g.box.l).toDouble() / chars.length
                chars.forEachIndexed { n, ch ->
                    val d = digit(ch) ?: return@forEachIndexed
                    val slot = ((g.box.l + step * (n + 0.5) - PAD + GAP / 2.0) / (SLOT + GAP)).toInt()
                    if (slot in 0 until slots && out[slot] == 0) out[slot] = d
                }
            }
            return out
        }

        /** Printed digits a text reader commonly reads as letters. */
        fun digit(ch: Char): Int? = when (ch) {
            in '1'..'9' -> ch - '0'
            'I', 'l', '|', 'i', '!' -> 1
            'Z', 'z' -> 2
            'A' -> 4
            'S', 's' -> 5
            'G', 'b' -> 6
            'T' -> 7
            'B' -> 8
            'g', 'q' -> 9
            else -> null
        }

        fun wrap180(deg: Double): Double { var d = deg % 360; if (d > 180) d -= 360; if (d <= -180) d += 360; return d }

        fun score(r: Reading): Int {
            val read = r.givens.count { it != 0 }
            // Digits the reader placed in this orientation (directly, or turned back from
            // upside-down text) count extra: that is what tells right way up from upside down.
            var s = read * 10 + r.upright * 15 - r.unread.size * 5 - Sudoku.conflicts(r.givens).size * 30
            if (r.unread.isEmpty()) {
                when (val res = Sudoku.solve(r.givens)) {
                    is Sudoku.Result.Solved -> s += if (res.unique) 60 else 20
                    else -> Unit
                }
            }
            return s
        }
    }
}
