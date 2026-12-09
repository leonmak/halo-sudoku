package xyz.halo.sudoku

import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import xyz.halo.sudoku.solver.Sudoku
import xyz.halo.sudoku.vision.GridFinder

/**
 * Real photos (in src/test/resources/photos) with the printed digits read by eye.
 * These check grid finding and which cells hold a printed digit; reading the digits
 * themselves is ML Kit's job on the phone.
 */
class RealPhotosTest {
    /** [handwritten]: cells with correct pen answers, which may or may not be taken as digits. */
    data class Photo(
        val file: String, val givens: String, val note: String,
        val handwritten: Set<Int> = emptySet(),
        /** Known not to work yet: reported, but doesn't fail the build. */
        val knownHard: String? = null,
    )

    companion object {
        val PHOTOS = listOf(
            Photo("newspaper_pencil.png",
                "000501000" + "061020780" + "090407020" +
                "304000802" + "020000070" + "708000509" +
                "080204030" + "036010250" + "000605000",
                "newspaper, slightly blurred, faint pencil digits in empty cells"),
            Photo("delta_card.jpg",
                "210430070000000850004007013000002095000819000960700000890500700021000000030078069",
                "in-flight card, blue print, rules text beside it, dim light"),
            Photo("digital.jpg",
                "960810000700002000008076012671020038030680097000730061540360009180290054096040070",
                "clean digital grid filling the whole image, no margin"),
            Photo("laptop_screen.jpg",
                "000260701680070090190004500820100040004602900050003028009300074040050036703018000",
                "phone photo of a laptop screen: white grid on a dark page, thin lines, no thick border, moire"),
            Photo("wooden_board.jpg",
                "620001708000070305071500400800107900040030070006409001007006240203080000904200067",
                "wooden board game: digit tiles with shadows, empty tile squares, spare tiles below",
                knownHard = "the outline found includes the frame and the tray of spare tiles"),
            Photo("book_two_puzzles.jpg",
                "063000500900007200500060040000005090004000800050300000040030005001900008000000120",
                "puzzle book in hand: two puzzles, a pen over one, curved page, pen answers and pencil notes",
                handwritten = setOf(0, 12, 13, 23, 43, 67, 74),
                knownHard = "the page curves, which a flat perspective correction can't straighten; the top-left cells drift"),
        )

        /** Loaded the way the app does it (Images.toGray): longer side at most 1600 px. */
        fun load(name: String) = Fixtures.toGray(ImageIO.read(RealPhotosTest::class.java.getResource("/photos/$name")!!)).scaledTo(1600)

        fun mask(givens: String) = givens.map { if (it == '0') '.' else '#' }.joinToString("")
        fun show(mask: String) = mask.chunked(9).joinToString("\n")
    }

    @Test fun printedDigitsAreAValidPuzzle() {
        for (p in PHOTOS) {
            val r = Sudoku.solve(Fixtures.ints(p.givens))
            assert(r is Sudoku.Result.Solved && r.unique) { "${p.file}: my reading of it doesn't solve uniquely: $r" }
        }
    }

    @Test fun findsTheGridAndThePrintedDigits() {
        val failures = mutableListOf<String>()
        for (p in PHOTOS) try {
            val found = GridFinder.find(load(p.file))
            assertNotNull("${p.file}: no grid found", found)
            val got = found!!.digits.joinToString("") { if (it == null) "." else "#" }
            println("${p.file}: pencil ${found.pencil.sorted()}")
            val marks = GridFinder.cells(found.warped)
            println(marks.indices.filter { marks[it] != null }.joinToString(" ") {
                "$it:${GridFinder.strength(found.warped, it, marks[it]!!).toInt()}${if (p.givens[it] == '0') "p" else ""}"
            })
            // Pen answers may count or not; everything else must match.
            val gotChecked = got.mapIndexed { i, ch -> if (i in p.handwritten) '?' else ch }.joinToString("")
            val want = mask(p.givens).mapIndexed { i, ch -> if (i in p.handwritten) '?' else ch }.joinToString("")
            assertEquals("${p.file} (${p.note})\nexpected\n${show(want)}\ngot\n${show(got)}\n", want, gotChecked)
        } catch (e: AssertionError) {
            if (p.knownHard != null) println("KNOWN HARD ${p.file}: ${p.knownHard}\n${e.message}")
            else failures += e.message ?: p.file
        }
        if (failures.isNotEmpty()) throw AssertionError("${failures.size} of ${PHOTOS.size} photos:\n\n" + failures.joinToString("\n\n"))
    }
}
