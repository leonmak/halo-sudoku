package xyz.halo.sudoku

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import xyz.halo.sudoku.vision.Blobs
import xyz.halo.sudoku.vision.Box
import xyz.halo.sudoku.vision.DigitReader
import xyz.halo.sudoku.vision.Glyph
import xyz.halo.sudoku.vision.Gray
import xyz.halo.sudoku.vision.Homography
import xyz.halo.sudoku.vision.Pt

/** Generated sudoku photos with known answers. */
object Fixtures {
    init { System.setProperty("java.awt.headless", "true") }

    const val PUZZLE = "530070000600195000098000060800060003400803001700020006060000280000419005000080079"
    const val SOLUTION = "534678912672195348198342567859761423426853791713924856961537284287419635345286179"
    const val FONT = "SansSerif"

    fun ints(s: String) = s.map { it - '0' }.toIntArray()

    /** A printed page: white, the grid with thin and thick lines, the given digits. */
    fun page(givens: String, size: Int = 900, font: String = FONT): Gray {
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.color = Color.WHITE; g.fillRect(0, 0, size, size)
        val m = size / 12; val cell = (size - 2 * m) / 9
        g.color = Color(30, 30, 30)
        for (i in 0..9) {
            g.stroke = BasicStroke(if (i % 3 == 0) cell / 12f else cell / 40f)
            g.drawLine(m + i * cell, m, m + i * cell, m + 9 * cell)
            g.drawLine(m, m + i * cell, m + 9 * cell, m + i * cell)
        }
        g.font = Font(font, Font.PLAIN, (cell * 0.65).toInt())
        val fm = g.fontMetrics
        for (i in 0 until 81) {
            val d = givens[i]
            if (d == '0') continue
            val x = m + (i % 9) * cell + (cell - fm.stringWidth("$d")) / 2
            val y = m + (i / 9) * cell + (cell + fm.ascent - fm.descent) / 2
            g.drawString("$d", x, y)
        }
        g.dispose()
        return toGray(img)
    }

    /** Where the grid's outer corners are on [page] (tl, tr, br, bl). */
    fun pageCorners(size: Int = 900): List<Pt> {
        val m = size / 12.0; val e = m + 9 * ((size - 2 * (size / 12)) / 9)
        return listOf(Pt(m, m), Pt(e, m), Pt(e, e), Pt(m, e))
    }

    /**
     * [page] photographed: lying on a darker desk at [corners] (tl, tr, br, bl of the
     * page) in a [w]×[h] photo, with uneven light, a little blur and sensor noise.
     */
    fun photo(page: Gray, corners: List<Pt>, w: Int = 1280, h: Int = 960, seed: Int = 1, clutter: Boolean = true): Gray {
        val rnd = Random(seed)
        val toPage = Homography.of(corners, listOf(Pt(0.0, 0.0), Pt(page.w.toDouble(), 0.0),
            Pt(page.w.toDouble(), page.h.toDouble()), Pt(0.0, page.h.toDouble())))
        val out = Gray(w, h)
        for (y in 0 until h) for (x in 0 until w) {
            val p = toPage.map(Pt(x + 0.5, y + 0.5))
            val light = 0.75 + 0.25 * x / w * (1 - 0.5 * y / h) // brighter towards one side
            val base = if (p.x in 0.0..page.w - 1.0 && p.y in 0.0..page.h - 1.0) page.sample(p.x, p.y) else 110 + (x / 40 + y / 40) % 2 * 6
            out[x, y] = (base * light).toInt()
        }
        if (clutter) { // a pen and some print outside the page
            for (y in 40 until 60) for (x in 60 until 400) out[x, y] = 20
            for (k in 0 until 30) { val x0 = rnd.nextInt(w - 20); val y0 = h - 50 + rnd.nextInt(30); for (y in y0 until y0 + 8) for (x in x0 until x0 + 5) out[x, y] = 40 }
        }
        val blurred = out.copy()
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            var s = 0
            for (dy in -1..1) for (dx in -1..1) s += out[x + dx, y + dy]
            blurred[x, y] = (s / 9 + rnd.nextInt(-6, 7)).coerceIn(0, 255)
        }
        return blurred
    }

    /** The page's corners after turning it [deg]° about the photo centre, scaling and tilting it. */
    fun placed(page: Int, w: Int = 1280, h: Int = 960, deg: Double = 0.0, scale: Double = 0.8, tilt: Double = 0.0): List<Pt> {
        val s = h * scale / 2
        val a = Math.toRadians(deg)
        // tilt: top edge narrower than the bottom, as when the camera looks down at an angle
        val square = listOf(Pt(-s * (1 - tilt), -s), Pt(s * (1 - tilt), -s), Pt(s, s), Pt(-s, s))
        return square.map { Pt(w / 2 + it.x * cos(a) - it.y * sin(a), h / 2 + it.x * sin(a) + it.y * cos(a)) }
    }

    fun toGray(img: BufferedImage): Gray {
        val g = Gray(img.width, img.height)
        for (y in 0 until img.height) for (x in 0 until img.width) {
            val rgb = img.getRGB(x, y)
            g[x, y] = (((rgb shr 16) and 255) * 299 + ((rgb shr 8) and 255) * 587 + (rgb and 255) * 114) / 1000
        }
        return g
    }

    /**
     * A stand-in for ML Kit: matches each blob on the sheet against digits rendered
     * in the same font. Only reads upright digits, like a real text reader.
     */
    class TemplateReader(font: String = FONT) : DigitReader {
        private val tw = 12; private val th = 18
        private val templates: Map<Int, IntArray> = (1..9).associateWith { d ->
            val img = BufferedImage(80, 100, BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.color = Color.WHITE; g.fillRect(0, 0, 80, 100)
            g.color = Color.BLACK; g.font = Font(font, Font.PLAIN, 60); g.drawString("$d", 10, 75)
            g.dispose()
            val gray = toGray(img)
            val blob = Blobs.find(BooleanArray(gray.w * gray.h) { gray.px[it] < 128 }, gray.w, gray.h).maxBy { it.count }
            shrink(gray, Box(blob.minX, blob.minY, blob.maxX + 1, blob.maxY + 1))
        }

        private fun shrink(g: Gray, b: Box) = IntArray(tw * th) { i ->
            val x = b.l + (i % tw + 0.5) * (b.r - b.l) / tw
            val y = b.t + (i / tw + 0.5) * (b.b - b.t) / th
            if (g.sample(x, y) < 128) 1 else 0
        }

        override suspend fun read(sheet: Gray): List<Glyph> {
            val ink = BooleanArray(sheet.w * sheet.h) { sheet.px[it] < 128 }
            return Blobs.find(ink, sheet.w, sheet.h).filter { it.count > 20 && it.height > 10 }.mapNotNull { b ->
                if (b.width > b.height * 1.2) return@mapNotNull null // lying on its side: unreadable
                val box = Box(b.minX, b.minY, b.maxX + 1, b.maxY + 1)
                val v = shrink(sheet, box)
                val (d, diff) = templates.map { (d, t) -> d to t.indices.count { t[it] != v[it] } }.minBy { it.second }
                if (diff <= tw * th / 6) Glyph("$d", box) else null
            }
        }
    }
}
