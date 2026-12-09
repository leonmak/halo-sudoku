package xyz.halo.sudoku.vision

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A digit's box inside the flattened grid. */
data class Box(val l: Int, val t: Int, val r: Int, val b: Int) {
    val cx get() = (l + r) / 2.0
    val cy get() = (t + b) / 2.0
}

/**
 * Where the grid is in the photo and what's in each cell.
 * [corners]: tl, tr, br, bl in photo pixels. [warped]: the grid flattened to
 * [SIZE]×[SIZE]. [digits]: for each of the 81 cells, the digit's box, or null if empty.
 * [sheet]: just the digits on white, laid out like the grid, for the text reader.
 */
class FoundGrid(
    val corners: List<Pt>,
    val warped: Gray,
    val digits: List<Box?>,
    val sheet: Gray,
    /** Cells with faint marks taken to be pencil notes, not printed digits: treated as empty. */
    val pencil: Set<Int> = emptySet(),
)

object GridFinder {
    const val SIZE = 450
    const val CELL = SIZE / 9
    private const val WORK = 800 // photos are scaled to this before searching

    /**
     * Finds the sudoku grid: the biggest roughly square blob of connected lines.
     * Its corners are its most top-left, top-right, bottom-right and bottom-left
     * points, which holds for grids turned up to about 40° and seen at an angle.
     */
    fun find(photo: Gray): FoundGrid? {
        val img = photo.scaledTo(WORK)
        val scale = photo.w.toDouble() / img.w
        val minSide = min(img.w, img.h) * 0.2
        var best: Pair<List<Pt>, Double>? = null
        // Two ink thresholds: the low one catches faint print; the high one keeps a
        // textured background (carpet, wood grain) from joining up with the grid.
        for (c in INK_CONTRASTS) {
            val ink = Blobs.dilate(img.adaptiveInk(radius = max(5, min(img.w, img.h) / 40), c = c), img.w, img.h)
            val candidates = Blobs.find(ink, img.w, img.h)
                .filter { b ->
                    b.width >= minSide && b.height >= minSide &&
                        b.width.toDouble() / b.height in 0.5..2.0 &&
                        b.count.toDouble() / (b.width * b.height) < 0.6 && // lines, not a solid shape
                        quadArea(listOf(b.tl, b.tr, b.br, b.bl)) > 0.4 * b.width * b.height
                }
                .sortedByDescending { it.width * it.height }
                .take(6)
            for (b in candidates) {
                val q = refine(img, listOf(b.tl, b.tr, b.br, b.bl))
                if (best == null || q.second > best.second) best = q
            }
        }
        // The edge of a page on a dark desk is square too: only a shape with lines every
        // ninth of the way across counts.
        val (quad, score) = best ?: return null
        if (score < MIN_GRIDNESS) return null
        val corners = quad.map { Pt(it.x * scale, it.y * scale) }
        val warped = warp(photo, corners, SIZE)
        val marks = cells(warped)
        val pencil = pencilMarks(warped, marks)
        val digits = marks.mapIndexed { i, b -> if (i in pencil) null else b }
        return FoundGrid(corners, warped, digits, sheet(warped, digits), pencil)
    }

    /**
     * For each cell, the biggest blob that looks like a digit rather than a grid line or
     * a speck. Grid lines are erased first (any row or column of the cell that's ink
     * nearly all the way across), so a big digit sitting close to a line, as on many
     * screens and in large-print puzzles, isn't lost along with it.
     */
    fun cells(warped: Gray): List<Box?> {
        val ink = warped.adaptiveInk(radius = CELL / 4, c = 12)
        val m = (CELL * 0.06).toInt()
        val inner = CELL - 2 * m
        return List(81) { i ->
            val r = i / 9; val c = i % 9
            val x0 = c * CELL + m; val y0 = r * CELL + m
            val x1 = (c + 1) * CELL - m; val y1 = (r + 1) * CELL - m
            val local = BooleanArray(SIZE * SIZE)
            for (y in y0 until y1) for (x in x0 until x1) local[y * SIZE + x] = ink[y * SIZE + x]
            // Grid lines run along a cell's edges; a "1" runs down its middle. Only erase near the edges.
            val band = inner * 0.2
            for (x in x0 until x1) {
                if (x - x0 >= band && x1 - 1 - x >= band) continue
                if ((y0 until y1).count { local[it * SIZE + x] } >= inner * 0.75) for (y in y0 until y1) local[y * SIZE + x] = false
            }
            for (y in y0 until y1) {
                if (y - y0 >= band && y1 - 1 - y >= band) continue
                if ((x0 until x1).count { local[y * SIZE + it] } >= inner * 0.75) for (x in x0 until x1) local[y * SIZE + x] = false
            }
            Blobs.find(local, SIZE, SIZE, x0, y0, x1, y1)
                .filter { b ->
                    val long = maxOf(b.width, b.height); val short = minOf(b.width, b.height)
                    val cx = (b.minX + b.maxX) / 2.0 - (x0 + x1) / 2.0
                    val cy = (b.minY + b.maxY) / 2.0 - (y0 + y1) / 2.0
                    b.count >= CELL * CELL * 0.015 &&
                        // long side, so a "1" counts whichever way up the page is
                        long >= inner * 0.35 && long <= inner * 0.98 &&
                        !lineRemnant(b, cx, cy, inner) &&
                        abs(cx) < inner * 0.35 && abs(cy) < inner * 0.35
                }
                .maxByOrNull { it.count }
                ?.let { Box(it.minX, it.minY, it.maxX + 1, it.maxY + 1) }
        }
    }

    /** A thin piece of grid line left near a cell's edge (a "1" is thin too, but sits in the middle). */
    private fun lineRemnant(b: Blob, cx: Double, cy: Double, inner: Int): Boolean {
        val vertical = b.width <= inner * 0.12 && b.height >= inner * 0.6 && abs(cx) > inner * 0.3
        val horizontal = b.height <= inner * 0.12 && b.width >= inner * 0.6 && abs(cy) > inner * 0.3
        return vertical || horizontal
    }

    /**
     * The digits alone, dark on a white page: what a text reader reads best.
     * Each digit is contrast-stretched on its own, so a shadow over part of the
     * grid doesn't fade the digits there.
     */
    fun sheet(warped: Gray, digits: List<Box?>): Gray {
        val out = Gray(SIZE, SIZE)
        for (d in digits) {
            if (d == null) continue
            val l = max(0, d.l - 3); val t = max(0, d.t - 3); val r = min(SIZE, d.r + 3); val b = min(SIZE, d.b + 3)
            // Stretch the contrast rather than cutting to black and white: blurry small
            // digits turn into blobs when thresholded, and text readers prefer grey edges.
            var lo = 255; var hi = 0
            for (y in t until b) for (x in l until r) { lo = min(lo, warped[x, y]); hi = max(hi, warped[x, y]) }
            val span = max(1, hi - lo)
            for (y in t until b) for (x in l until r) out[x, y] = ((warped[x, y] - lo) * 255 / span).coerceIn(0, 255)
        }
        return out
    }

    private val INK_CONTRASTS = listOf(10, 24)

    /**
     * A grid's border can be lost to clutter it touches (a page edge, a hand), leaving a
     * blob one row or column short. Tries pushing each side out by one cell (an eighth
     * of the shape, the size of a cell when one is missing) and keeps whichever version
     * looks most like a 9×9 grid.
     */
    fun refine(img: Gray, q: List<Pt>): Pair<List<Pt>, Double> {
        fun out(a: Pt, from: Pt, f: Double) = Pt(a.x + (a.x - from.x) * f, a.y + (a.y - from.y) * f)
        var best = q to gridness(img, q)
        val f = 1.0 / 8
        for (mask in 1 until 16) {
            var (tl, tr, br, bl) = q
            if (mask and 1 != 0) { val ntl = out(tl, bl, f); val ntr = out(tr, br, f); tl = ntl; tr = ntr } // top
            if (mask and 2 != 0) { val nbl = out(bl, tl, f); val nbr = out(br, tr, f); bl = nbl; br = nbr } // bottom
            if (mask and 4 != 0) { val ntl = out(tl, tr, f); val nbl = out(bl, br, f); tl = ntl; bl = nbl } // left
            if (mask and 8 != 0) { val ntr = out(tr, tl, f); val nbr = out(br, bl, f); tr = ntr; br = nbr } // right
            val cand = listOf(tl, tr, br, bl)
            if (cand.any { it.x < -img.w * 0.02 || it.y < -img.h * 0.02 || it.x > img.w * 1.02 || it.y > img.h * 1.02 }) continue
            val g = gridness(img, cand)
            // A small margin so a complete grid isn't swapped for one with an extra row of paper.
            if (g > best.second + 0.05) best = cand to g
        }
        return best
    }

    /**
     * How dark a mark is against its own cell's paper: paper brightness (the cell's
     * 75th percentile) minus the mean of the darkest fifth of the mark's pixels.
     * Measuring per cell keeps shadows and uneven light from mattering.
     */
    fun strength(warped: Gray, cell: Int, b: Box): Double {
        val c = CELL
        val x0 = (cell % 9) * c; val y0 = (cell / 9) * c
        val m = c / 8
        val paper = IntArray((c - 2 * m) * (c - 2 * m))
        var k = 0
        for (y in y0 + m until y0 + c - m) for (x in x0 + m until x0 + c - m) paper[k++] = warped[x, y]
        paper.sort()
        val paperLevel = paper[paper.size * 3 / 4]
        val ink = mutableListOf<Int>()
        for (y in b.t until b.b) for (x in b.l until b.r) ink += warped[x, y]
        ink.sort()
        val dark = ink.take(maxOf(1, ink.size / 5))
        return paperLevel - dark.average()
    }

    /**
     * Pencil notes in a half-solved newspaper puzzle look like digits to the cell
     * finder. Printed digits are much darker, so if the marks split clearly into a
     * dark group and a faint group, the faint ones are pencil.
     */
    fun pencilMarks(warped: Gray, marks: List<Box?>): Set<Int> {
        val s = marks.indices.filter { marks[it] != null }.associateWith { strength(warped, it, marks[it]!!) }
        if (s.size < Sudoku17 + 2) return emptySet()
        val sorted = s.values.sorted()
        // Best split into faint | dark (largest gap between the two groups' means, Otsu-style).
        var bestCut = -1; var bestScore = 0.0
        for (cut in 1 until sorted.size) {
            val faint = sorted.subList(0, cut); val dark = sorted.subList(cut, sorted.size)
            val score = faint.size.toDouble() * dark.size * Math.pow(dark.average() - faint.average(), 2.0)
            if (score > bestScore) { bestScore = score; bestCut = cut }
        }
        if (bestCut < 0) return emptySet()
        val faint = sorted.subList(0, bestCut); val dark = sorted.subList(bestCut, sorted.size)
        // Only when the groups are clearly apart, and enough printed digits remain for a sudoku.
        val apart = dark.average() >= faint.average() * PENCIL_RATIO && dark.first() - faint.last() >= 15
        if (!apart || dark.size < Sudoku17) return emptySet()
        val threshold = (faint.last() + dark.first()) / 2
        return s.filterValues { it < threshold }.keys
    }

    private const val Sudoku17 = 17 // the fewest clues a proper sudoku can have
    const val PENCIL_RATIO = 1.6

    const val MIN_GRIDNESS = 0.35

    /**
     * How much the quad looks like a 9×9 grid: the share of points on the ten
     * vertical and ten horizontal lines where they should be that are ink,
     * minus the share of ink between them.
     */
    fun gridness(img: Gray, corners: List<Pt>): Double {
        val n = 180; val cell = n / 9
        val flat = warp(img, corners, n)
        val ink = flat.adaptiveInk(radius = cell / 2, c = 8)
        fun inkNear(x: Int, y: Int, alongX: Boolean): Boolean {
            for (d in -2..2) {
                val xx = if (alongX) x else x + d; val yy = if (alongX) y + d else y
                if (xx in 0 until n && yy in 0 until n && ink[yy * n + xx]) return true
            }
            return false
        }
        var on = 0; var total = 0
        for (k in 0..9) {
            val p = (k * cell).coerceAtMost(n - 1)
            for (t in 2 until n - 2) {
                if (inkNear(p, t, alongX = false)) on++   // vertical line x = p
                if (inkNear(t, p, alongX = true)) on++    // horizontal line y = p
                total += 2
            }
        }
        var off = 0; var offTotal = 0
        for (r in 0 until 9) for (c in 0 until 9) {
            // the middle of each cell's edges, away from lines and digits: should be paper
            val x = c * cell + cell / 2; val y = r * cell + cell / 6
            if (ink[y * n + x]) off++
            offTotal++
        }
        return on.toDouble() / total - off.toDouble() / offTotal
    }

    fun quadArea(p: List<Pt>): Double {
        var s = 0.0
        for (i in p.indices) { val a = p[i]; val b = p[(i + 1) % p.size]; s += a.x * b.y - b.x * a.y }
        return abs(s) / 2
    }
}
