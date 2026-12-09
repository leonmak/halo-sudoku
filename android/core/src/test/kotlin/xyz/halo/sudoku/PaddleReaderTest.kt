package xyz.halo.sudoku

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.halo.sudoku.vision.DigitReader
import xyz.halo.sudoku.vision.PaddleDigitReader
import xyz.halo.sudoku.vision.SudokuReader

/** The PaddleOCR digit model the phone ships with, run through the same reader code. */
class PaddleReaderTest {
    companion object {
        val model by lazy { PaddleDigitReader(File("../app/src/main/assets/ppocr/rec_digits.onnx").readBytes()) }
    }

    /** No ML Kit fallback: the model alone, on real photos it was never tuned on. */
    @Test fun readsRealPhotosOnItsOwn() = runBlocking {
        val report = StringBuilder()
        var wrong = 0
        var missed = 0
        for (p in RealPhotosTest.PHOTOS.filter { it.knownHard == null }) {
            val reader = SudokuReader(DigitReader { emptyList() }, model)
            val started = System.currentTimeMillis()
            val r = reader.read(RealPhotosTest.load(p.file))!!
            val truth = Fixtures.ints(p.givens)
            val right = (0 until 81).count { truth[it] != 0 && r.givens[it] == truth[it] }
            val bad = (0 until 81).filter { r.givens[it] != 0 && r.givens[it] != truth[it] && it !in p.handwritten }
            wrong += bad.size
            missed += r.unread.size
            report.append("${p.file}: $right/${truth.count { it != 0 }} right, ${bad.size} wrong, ${r.unread.size} unsure, " +
                "rotation ${r.rotation}, ${System.currentTimeMillis() - started} ms (${reader.timings})\n")
        }
        println(report)
        assertEquals("wrong digits:\n$report", 0, wrong)
        assertEquals("unsure digits:\n$report", 0, missed)
    }

    @Test fun readsGeneratedPhotosTurnedAnyWay() = runBlocking {
        for ((deg, want) in listOf(0.0 to 0, 90.0 to 3, 180.0 to 2)) {
            val photo = Fixtures.photo(Fixtures.page(Fixtures.PUZZLE), Fixtures.placed(900, deg = deg, scale = 0.8))
            val r = SudokuReader(DigitReader { emptyList() }, model).read(photo)!!
            assertEquals("turned $deg°", Fixtures.PUZZLE, r.givens.joinToString(""))
            assertEquals("turned $deg°", want, r.rotation)
        }
    }

    @Test fun ctcDecoding() {
        fun steps(vararg best: Int) = Array(best.size) { t -> FloatArray(10).also { it[best[t]] = 0.9f } }
        assertEquals(7, PaddleDigitReader.decode(steps(0, 7, 7, 0)).digit)
        assertEquals(0, PaddleDigitReader.decode(steps(0, 0, 0)).digit)
        val two = PaddleDigitReader.decode(steps(3, 0, 3, 0, 5))
        assertEquals(3, two.digit)
        assertTrue(two.confidence < 0.5f)
    }
}
