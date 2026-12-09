package xyz.halo.sudoku.poker

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import xyz.halo.sudoku.vision.ColorImage

/** A card found in a photo: which card, how sure, and where its corner index is (photo pixels). */
data class SeenCard(val card: Int, val confidence: Float, val x: Double, val y: Double, val w: Double, val h: Double)

/**
 * Finds playing cards by their corner indices (rank + suit) with the detector trained by
 * tools/cards/train_detector.py: MobileNetV3 + a CenterNet-style head, 52 heat maps at
 * 1/8 resolution. Peaks in a card's heat map are that card's visible corners.
 *
 * Each photo is looked at six ways: whole, shrunk (close-ups with big corner symbols), and
 * four overlapping quarters enlarged (small, far-away cards). A misreading usually turns
 * up in one view only, a real card in several, so a card counts if [VOTES] views see it
 * at [threshold] or more, or one view is very sure ([SURE]). On 167 held-out real photos of
 * one deck (706 cards) that rule finds 702 and reports none that aren't there; see
 * assets/cards/README.md.
 */
class CardDetector(model: ByteArray) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = env.createSession(model, OrtSession.SessionOptions())

    fun detect(photo: ColorImage, threshold: Float = 0.35f): List<SeenCard> {
        val best = HashMap<Int, SeenCard>()
        val votes = HashMap<Int, Int>()
        for (view in views(photo)) {
            val seen = HashMap<Int, SeenCard>()
            for (d in detectAt(view.image, view.fit, threshold)) {
                val inPhoto = d.copy(x = d.x + view.dx, y = d.y + view.dy)
                if ((seen[d.card]?.confidence ?: 0f) < d.confidence) seen[d.card] = inPhoto
            }
            for ((c, d) in seen) {
                votes[c] = (votes[c] ?: 0) + 1
                // Keep the whole-photo view's position when there is one: tiles see part of the scene.
                if ((best[c]?.confidence ?: 0f) < d.confidence) best[c] = d
            }
        }
        return best.values.filter { (votes[it.card] ?: 0) >= VOTES || it.confidence >= SURE }.sortedBy { it.x }
    }

    private class View(val image: ColorImage, val fit: Double, val dx: Double, val dy: Double)

    /** Whole, shrunk, and four overlapping quarters (55% of each side, starting at 0 and 45%). */
    private fun views(photo: ColorImage): List<View> {
        val out = mutableListOf(View(photo, 1.0, 0.0, 0.0), View(photo, 0.6, 0.0, 0.0))
        val tw = (photo.w * 0.55).toInt(); val th = (photo.h * 0.55).toInt()
        for (ty in 0..1) for (tx in 0..1) {
            val x0 = (tx * photo.w * 0.45).toInt(); val y0 = (ty * photo.h * 0.45).toInt()
            out += View(crop(photo, x0, y0, tw, th), 1.0, x0.toDouble(), y0.toDouble())
        }
        return out
    }

    private fun crop(p: ColorImage, x0: Int, y0: Int, w: Int, h: Int): ColorImage {
        val ww = min(w, p.w - x0); val hh = min(h, p.h - y0)
        val r = IntArray(ww * hh); val g = IntArray(ww * hh); val b = IntArray(ww * hh)
        for (y in 0 until hh) for (x in 0 until ww) {
            val i = (y0 + y) * p.w + x0 + x; val o = y * ww + x
            r[o] = p.r[i]; g[o] = p.g[i]; b[o] = p.b[i]
        }
        return ColorImage(ww, hh, r, g, b)
    }

    private fun detectAt(photo: ColorImage, fit: Double, threshold: Float): List<SeenCard> {
        // Letterbox into W x H, keeping the photo's shape; grey padding, as in training.
        // Average down to the target size first: point-sampling a 4000 px photo down to
        // 640 would alias away the small corner symbols.
        val s0 = min(W.toDouble() / photo.w, H.toDouble() / photo.h) * fit
        val src = photo.scaledTo(max(1, (max(photo.w, photo.h) * s0).toInt()))
        val k = photo.w.toDouble() / src.w // photo pixels per src pixel
        val s = s0 * k                      // src pixels -> letterbox pixels
        val nw = max(1, (src.w * s).toInt()); val nh = max(1, (src.h * s).toInt())
        val x0 = (W - nw) / 2; val y0 = (H - nh) / 2
        val data = FloatBuffer.allocate(3 * W * H)
        val px = IntArray(3)
        val plane = Array(3) { FloatArray(W * H) }
        for (y in 0 until H) for (x in 0 until W) {
            val i = y * W + x
            if (x < x0 || y < y0 || x >= x0 + nw || y >= y0 + nh) {
                for (c in 0..2) plane[c][i] = (114 / 255f - MEAN[c]) / STD[c]
            } else {
                // area-average downscale: sample the photo at this pixel's centre
                src.sample((x - x0 + 0.5) / s, (y - y0 + 0.5) / s, px)
                for (c in 0..2) plane[c][i] = (px[c] / 255f - MEAN[c]) / STD[c]
            }
        }
        for (c in 0..2) data.put(plane[c])
        data.rewind()
        OnnxTensor.createTensor(env, data, longArrayOf(1, 3, H.toLong(), W.toLong())).use { t ->
            session.run(mapOf("image" to t)).use { out ->
                @Suppress("UNCHECKED_CAST")
                val heat = (out[0].value as Array<Array<Array<FloatArray>>>)[0]
                @Suppress("UNCHECKED_CAST")
                val size = (out[1].value as Array<Array<Array<FloatArray>>>)[0]
                @Suppress("UNCHECKED_CAST")
                val off = (out[2].value as Array<Array<Array<FloatArray>>>)[0]
                return peaks(heat, size, off, threshold).map { (c, score, gx, gy) ->
                    val cx = (gx + off[0][gy][gx]) * STRIDE; val cy = (gy + off[1][gy][gx]) * STRIDE
                    // back to photo pixels (letterbox -> src -> photo)
                    SeenCard(c, score, (cx - x0) / s * k, (cy - y0) / s * k, size[0][gy][gx] * STRIDE / s * k, size[1][gy][gx] * STRIDE / s * k)
                }
            }
        }
    }

    override fun close() = session.close()

    companion object {
        const val W = 640
        const val H = 480
        const val STRIDE = 8
        /** Views that must agree, and the score at which one view is enough (tools/cards/eval_votes.py). */
        const val VOTES = 3
        const val SURE = 0.9f
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

        /** Local maxima (3x3) above [threshold]: (class, score, x, y) in grid cells. */
        fun peaks(heat: Array<Array<FloatArray>>, size: Array<Array<FloatArray>>, off: Array<Array<FloatArray>>, threshold: Float): List<Peak> {
            val out = mutableListOf<Peak>()
            val gh = heat[0].size; val gw = heat[0][0].size
            for (c in heat.indices) {
                val m = heat[c]
                for (y in 0 until gh) for (x in 0 until gw) {
                    val v = m[y][x]
                    if (v < threshold) continue
                    var isMax = true
                    loop@ for (dy in -1..1) for (dx in -1..1) {
                        val yy = y + dy; val xx = x + dx
                        if ((dy != 0 || dx != 0) && yy in 0 until gh && xx in 0 until gw && m[yy][xx] > v) { isMax = false; break@loop }
                    }
                    if (isMax) out += Peak(c, v, x, y)
                }
            }
            return out
        }

        /**
         * Training classes are rank * 4 + suit with suits in "shdc" order and ranks 2..A,
         * which is exactly [Cards]' numbering.
         */
        data class Peak(val card: Int, val score: Float, val x: Int, val y: Int)
    }
}
