package xyz.halo.sudoku.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import xyz.halo.sudoku.vision.Box
import xyz.halo.sudoku.vision.DigitReader
import xyz.halo.sudoku.vision.Glyph
import xyz.halo.sudoku.vision.Gray

/** ML Kit's on-device Latin text recognizer, one glyph per character it reads. */
class MlKitReader : DigitReader {
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    override suspend fun read(sheet: Gray): List<Glyph> {
        // Twice the size: ML Kit reads characters of 30+ px much more reliably than 15-20 px ones.
        val bitmap = Images.toBitmap(sheet).let { Bitmap.createScaledBitmap(it, it.width * UP, it.height * UP, true) }
        val text = suspendCancellableCoroutine { cont ->
            recognizer.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { cont.resume(it) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }
        val out = mutableListOf<Glyph>()
        for (block in text.textBlocks) for (line in block.lines) for (element in line.elements) {
            val symbols = element.symbols
            if (symbols.isNotEmpty()) {
                for (s in symbols) s.boundingBox?.let { out += Glyph(s.text, Box(it.left / UP, it.top / UP, it.right / UP, it.bottom / UP), s.angle.toDouble()) }
            } else {
                element.boundingBox?.let { out += Glyph(element.text, Box(it.left / UP, it.top / UP, it.right / UP, it.bottom / UP), element.angle.toDouble()) }
            }
        }
        return out
    }

    private companion object { const val UP = 2 }
}

object Images {
    fun toBitmap(g: Gray): Bitmap {
        val argb = IntArray(g.w * g.h) { val v = g.px[it]; (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
        return Bitmap.createBitmap(argb, g.w, g.h, Bitmap.Config.ARGB_8888)
    }

    /** A bitmap as RGB, scaled so the longer side is at most [maxSide]. */
    fun toColor(b: Bitmap, maxSide: Int = 1600): xyz.halo.sudoku.vision.ColorImage {
        val f = maxOf(b.width, b.height).toDouble() / maxSide
        val src = if (f > 1) Bitmap.createScaledBitmap(b, (b.width / f).toInt(), (b.height / f).toInt(), true) else b
        val px = IntArray(src.width * src.height)
        src.getPixels(px, 0, src.width, 0, 0, src.width, src.height)
        return xyz.halo.sudoku.vision.ColorImage(src.width, src.height,
            IntArray(px.size) { (px[it] shr 16) and 255 }, IntArray(px.size) { (px[it] shr 8) and 255 }, IntArray(px.size) { px[it] and 255 })
    }

    /** Luminance of a bitmap, scaled so the longer side is at most [maxSide]. */
    fun toGray(b: Bitmap, maxSide: Int = 1600): Gray {
        val f = maxOf(b.width, b.height).toDouble() / maxSide
        val src = if (f > 1) Bitmap.createScaledBitmap(b, (b.width / f).toInt(), (b.height / f).toInt(), true) else b
        val px = IntArray(src.width * src.height)
        src.getPixels(px, 0, src.width, 0, 0, src.width, src.height)
        return Gray(src.width, src.height, IntArray(px.size) {
            val c = px[it]
            (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000
        })
    }
}
