package xyz.halo.sudoku.vision

import kotlin.math.max
import kotlin.math.min

/** An RGB photo, one Int (0-255) per channel per pixel. */
class ColorImage(val w: Int, val h: Int, val r: IntArray, val g: IntArray, val b: IntArray) {
    /** Bilinear sample of all three channels at (x, y), pixel-centre convention. */
    fun sample(x: Double, y: Double, out: IntArray) {
        val fx = (x - 0.5).coerceIn(0.0, w - 1.0); val fy = (y - 0.5).coerceIn(0.0, h - 1.0)
        val x0 = fx.toInt(); val y0 = fy.toInt(); val x1 = min(w - 1, x0 + 1); val y1 = min(h - 1, y0 + 1)
        val ax = fx - x0; val ay = fy - y0
        for ((k, c) in listOf(r, g, b).withIndex()) {
            val top = c[y0 * w + x0] * (1 - ax) + c[y0 * w + x1] * ax
            val bot = c[y1 * w + x0] * (1 - ax) + c[y1 * w + x1] * ax
            out[k] = (top * (1 - ay) + bot * ay).toInt()
        }
    }

    fun scaledTo(maxSide: Int): ColorImage {
        val f = max(w, h).toDouble() / maxSide
        if (f <= 1.0) return this
        val nw = (w / f).toInt(); val nh = (h / f).toInt()
        val rr = IntArray(nw * nh); val gg = IntArray(nw * nh); val bb = IntArray(nw * nh)
        for (y in 0 until nh) for (x in 0 until nw) {
            val x0 = (x * f).toInt(); val x1 = min(w, ((x + 1) * f).toInt().coerceAtLeast(x0 + 1))
            val y0 = (y * f).toInt(); val y1 = min(h, ((y + 1) * f).toInt().coerceAtLeast(y0 + 1))
            var sr = 0; var sg = 0; var sb = 0; var n = 0
            for (yy in y0 until y1) for (xx in x0 until x1) { val i = yy * w + xx; sr += r[i]; sg += g[i]; sb += b[i]; n++ }
            val o = y * nw + x; rr[o] = sr / n; gg[o] = sg / n; bb[o] = sb / n
        }
        return ColorImage(nw, nh, rr, gg, bb)
    }
}
