package xyz.halo.sudoku

import java.io.File
import javax.imageio.ImageIO
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.halo.sudoku.vision.ColorImage
import xyz.halo.sudoku.poker.CardDetector
import xyz.halo.sudoku.poker.Cards

/** The card detector the phone ships, run through the phone's own code, on real photos. */
class CardDetectorTest {
    private val truth = mapOf(
        "Royal_flush.jpg" to "As Ks Qs Js Ts",
        "Two_Pair_Aces_and_Twos_Poker_Hand_15094740846.jpg" to "Ac As 2h 2s 9d",
        "Full_house_poker_cards_20190408.jpg" to "3h 3s 3d 2c 2d",
        "Texas_Hold_em_Hole_Cards.jpg" to "Kc 4c",
        "french_7h.jpg" to "7h",
        "french_9s_a.jpg" to "9s",
        "french_9s_b.jpg" to "9s",
    )

    private fun load(name: String): ColorImage {
        val img = ImageIO.read(File(CardDetectorTest::class.java.getResource("/cards/$name")!!.toURI()))
        val n = img.width * img.height
        val r = IntArray(n); val g = IntArray(n); val b = IntArray(n)
        for (y in 0 until img.height) for (x in 0 until img.width) {
            val c = img.getRGB(x, y); val i = y * img.width + x
            r[i] = (c shr 16) and 255; g[i] = (c shr 8) and 255; b[i] = c and 255
        }
        return ColorImage(img.width, img.height, r, g, b)
    }

    @Test fun readsRealPhotos() {
        val det = CardDetector(File("../app/src/main/assets/cards/cards.onnx").readBytes())
        var found = 0; var total = 0; var wrong = 0
        val report = StringBuilder()
        for ((name, cards) in truth) {
            val want = Cards.parseAll(cards).toSet()
            val started = System.currentTimeMillis()
            val seen = det.detect(load(name))
            val got = seen.map { it.card }.toSet()
            found += (got intersect want).size; total += want.size; wrong += (got - want).size
            report.append("$name: ${(got intersect want).size}/${want.size}, wrong ${(got - want).map(Cards::code)}, " +
                "missed ${(want - got).map(Cards::code)}, ${System.currentTimeMillis() - started} ms\n")
        }
        println(report); println("found $found/$total, wrong $wrong")
        // Today: 10/20 here, 0 wrong. The misses are extreme close-ups (corner symbols a fifth of
        // the photo tall), which the model misreads at every scale; the voting rule turns those
        // misreadings into misses rather than wrong cards. Wrong cards are what must stay rare.
        assertTrue("found $found/$total, wrong $wrong\n$report", wrong <= 1 && found >= 10)
    }
}
