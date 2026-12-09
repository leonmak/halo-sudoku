package xyz.halo.sudoku.vision

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** A greyscale image, 0 = black, 255 = white, row by row. Pure Kotlin so it runs in unit tests. */
class Gray(val w: Int, val h: Int, val px: IntArray = IntArray(w * h) { 255 }) {
    init { require(px.size == w * h) }

    operator fun get(x: Int, y: Int) = px[y * w + x]
    operator fun set(x: Int, y: Int, v: Int) { px[y * w + x] = v }

    /** Box-filter downscale so the longer side is at most [maxSide]. */
    fun scaledTo(maxSide: Int): Gray {
        val f = max(w, h).toDouble() / maxSide
        if (f <= 1.0) return this
        val nw = (w / f).toInt().coerceAtLeast(1)
        val nh = (h / f).toInt().coerceAtLeast(1)
        val out = Gray(nw, nh)
        for (y in 0 until nh) for (x in 0 until nw) {
            val x0 = (x * f).toInt(); val x1 = min(w, ((x + 1) * f).toInt().coerceAtLeast(x0 + 1))
            val y0 = (y * f).toInt(); val y1 = min(h, ((y + 1) * f).toInt().coerceAtLeast(y0 + 1))
            var sum = 0; var n = 0
            for (yy in y0 until y1) for (xx in x0 until x1) { sum += this[xx, yy]; n++ }
            out[x, y] = sum / n
        }
        return out
    }

    /**
     * Ink mask: pixels darker than their neighbourhood's mean by more than [c].
     * Copes with shadows and uneven light, which a single global threshold doesn't.
     */
    fun adaptiveInk(radius: Int, c: Int): BooleanArray {
        val ii = LongArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var row = 0L
            for (x in 0 until w) {
                row += this[x, y]
                ii[(y + 1) * (w + 1) + x + 1] = ii[y * (w + 1) + x + 1] + row
            }
        }
        val out = BooleanArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val x0 = max(0, x - radius); val x1 = min(w, x + radius + 1)
            val y0 = max(0, y - radius); val y1 = min(h, y + radius + 1)
            val sum = ii[y1 * (w + 1) + x1] - ii[y0 * (w + 1) + x1] - ii[y1 * (w + 1) + x0] + ii[y0 * (w + 1) + x0]
            val mean = sum / ((x1 - x0) * (y1 - y0))
            out[y * w + x] = this[x, y] < mean - c
        }
        return out
    }

    /** Bilinear sample, clamped to the image. */
    fun sample(x: Double, y: Double): Int {
        val fx = (x - 0.5).coerceIn(0.0, w - 1.0)
        val fy = (y - 0.5).coerceIn(0.0, h - 1.0)
        val x0 = floor(fx).toInt(); val y0 = floor(fy).toInt()
        val x1 = min(w - 1, x0 + 1); val y1 = min(h - 1, y0 + 1)
        val ax = fx - x0; val ay = fy - y0
        val top = this[x0, y0] * (1 - ax) + this[x1, y0] * ax
        val bottom = this[x0, y1] * (1 - ax) + this[x1, y1] * ax
        return (top * (1 - ay) + bottom * ay).toInt()
    }

    /** Rotated a quarter turn clockwise [k] times. */
    fun rotated(k: Int): Gray {
        var g = this
        repeat(((k % 4) + 4) % 4) {
            val src = g
            val out = Gray(src.h, src.w)
            for (y in 0 until out.h) for (x in 0 until out.w) out[x, y] = src[y, src.h - 1 - x]
            g = out
        }
        return g
    }

    fun copy() = Gray(w, h, px.copyOf())
}

data class Pt(val x: Double, val y: Double)

/** A blob of connected ink pixels (8-connected). */
class Blob(var minX: Int, var minY: Int, var maxX: Int, var maxY: Int) {
    var count = 0
    // Extreme points for corner finding: smallest/largest x+y and x-y.
    var tl = Pt(0.0, 0.0); var br = Pt(0.0, 0.0); var tr = Pt(0.0, 0.0); var bl = Pt(0.0, 0.0)
    private var minSum = Int.MAX_VALUE; private var maxSum = Int.MIN_VALUE
    private var minDiff = Int.MAX_VALUE; private var maxDiff = Int.MIN_VALUE
    val width get() = maxX - minX + 1
    val height get() = maxY - minY + 1

    internal fun add(x: Int, y: Int) {
        count++
        if (x < minX) minX = x; if (x > maxX) maxX = x
        if (y < minY) minY = y; if (y > maxY) maxY = y
        val s = x + y; val d = x - y
        if (s < minSum) { minSum = s; tl = Pt(x.toDouble(), y.toDouble()) }
        if (s > maxSum) { maxSum = s; br = Pt(x + 1.0, y + 1.0) }
        if (d > maxDiff) { maxDiff = d; tr = Pt(x + 1.0, y.toDouble()) }
        if (d < minDiff) { minDiff = d; bl = Pt(x.toDouble(), y + 1.0) }
    }
}

object Blobs {
    /** All 8-connected blobs of [ink] inside the rectangle (whole image by default). */
    fun find(ink: BooleanArray, w: Int, h: Int, x0: Int = 0, y0: Int = 0, x1: Int = w, y1: Int = h): List<Blob> {
        val seen = BooleanArray(w * h)
        val out = mutableListOf<Blob>()
        val stack = IntArray((x1 - x0) * (y1 - y0) + 1)
        for (y in y0 until y1) for (x in x0 until x1) {
            val start = y * w + x
            if (!ink[start] || seen[start]) continue
            val blob = Blob(x, y, x, y)
            var top = 0
            stack[top++] = start
            seen[start] = true
            while (top > 0) {
                val i = stack[--top]
                val cx = i % w; val cy = i / w
                blob.add(cx, cy)
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = cx + dx; val ny = cy + dy
                    if (nx < x0 || ny < y0 || nx >= x1 || ny >= y1) continue
                    val j = ny * w + nx
                    if (ink[j] && !seen[j]) { seen[j] = true; stack[top++] = j }
                }
            }
            out += blob
        }
        return out
    }

    /** Grows ink by one pixel, closing small gaps in thin printed lines. */
    fun dilate(ink: BooleanArray, w: Int, h: Int): BooleanArray {
        val out = BooleanArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            if (!ink[y * w + x]) continue
            for (dy in -1..1) for (dx in -1..1) {
                val nx = x + dx; val ny = y + dy
                if (nx in 0 until w && ny in 0 until h) out[ny * w + nx] = true
            }
        }
        return out
    }
}

/** A projective transform as a 3×3 matrix, row by row. */
class Homography(val m: DoubleArray) {
    fun map(p: Pt): Pt {
        val z = m[6] * p.x + m[7] * p.y + m[8]
        return Pt((m[0] * p.x + m[1] * p.y + m[2]) / z, (m[3] * p.x + m[4] * p.y + m[5]) / z)
    }

    companion object {
        /** The transform taking each of the four [from] points to the matching [to] point. */
        fun of(from: List<Pt>, to: List<Pt>): Homography {
            require(from.size == 4 && to.size == 4)
            val a = Array(8) { DoubleArray(9) }
            for (i in 0 until 4) {
                val (x, y) = from[i]; val (u, v) = to[i]
                a[2 * i] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
                a[2 * i + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
            }
            // Gaussian elimination with partial pivoting.
            for (col in 0 until 8) {
                val pivot = (col until 8).maxBy { kotlin.math.abs(a[it][col]) }
                val t = a[col]; a[col] = a[pivot]; a[pivot] = t
                require(kotlin.math.abs(a[col][col]) > 1e-12) { "degenerate corners" }
                for (r in 0 until 8) if (r != col) {
                    val f = a[r][col] / a[col][col]
                    for (k in col until 9) a[r][k] -= f * a[col][k]
                }
            }
            val h = DoubleArray(9) { if (it < 8) a[it][8] / a[it][it] else 1.0 }
            return Homography(h)
        }
    }
}

/** [src] seen through the quad [corners] (tl, tr, br, bl), flattened to a [size]×[size] square. */
fun warp(src: Gray, corners: List<Pt>, size: Int): Gray {
    val square = listOf(Pt(0.0, 0.0), Pt(size.toDouble(), 0.0), Pt(size.toDouble(), size.toDouble()), Pt(0.0, size.toDouble()))
    val h = Homography.of(square, corners)
    val out = Gray(size, size)
    for (y in 0 until size) for (x in 0 until size) {
        val p = h.map(Pt(x + 0.5, y + 0.5))
        out[x, y] = src.sample(p.x, p.y)
    }
    return out
}
