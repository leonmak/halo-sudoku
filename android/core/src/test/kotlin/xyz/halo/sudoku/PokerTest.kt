package xyz.halo.sudoku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.halo.sudoku.poker.Cards
import xyz.halo.sudoku.poker.Equity
import xyz.halo.sudoku.poker.HandEvaluator

class PokerTest {
    private fun v(s: String) = HandEvaluator.evaluate(Cards.parseAll(s).toIntArray())
    private fun cat(s: String) = HandEvaluator.describe(v(s))

    @Test fun parsesCards() {
        assertEquals("As", Cards.code(Cards.parse("AS")))
        assertEquals("Th", Cards.code(Cards.parse("10h")))
        assertEquals("10♦", Cards.pretty(Cards.parse("Td")))
        assertEquals(52, (0 until 52).map(Cards::code).distinct().size)
    }

    @Test fun categories() {
        assertEquals("Straight flush", cat("As Ks Qs Js Ts 2c 3d"))
        assertEquals("Four of a kind", cat("9s 9h 9d 9c 2s 3h 4d"))
        assertEquals("Full house", cat("Ks Kh Kd 2c 2s 7h 8d"))
        assertEquals("Flush", cat("2h 5h 9h Jh Kh As Ad"))
        assertEquals("Straight", cat("5s 6h 7d 8c 9s Ks Kh"))
        assertEquals("Straight", cat("As 2h 3d 4c 5s Ks Qh")) // the wheel
        assertEquals("Three of a kind", cat("7s 7h 7d Ac Ks 2h 4d"))
        assertEquals("Two pair", cat("As Ah 2d 2c 9s 8h 4d"))
        assertEquals("Pair", cat("Js Jh 2d 5c 9s Kh 4d"))
        assertEquals("High card", cat("As Jh 2d 5c 9s Kh 4d"))
    }

    @Test fun ordering() {
        assertTrue(v("6s 2h 3d 4c 5s Kd Qh") > v("As 2h 3d 4c 5s Kd Qh"))  // 6-high straight beats the wheel
        assertTrue(v("As Ah Kd Kc 9s 2h 3d") > v("As Ah Kd Kc 8s 2h 3d"))  // two pair, kicker decides
        assertTrue(v("Ks Kh Kd 2c 2s") > v("Qs Qh Qd Ac As"))              // full house: trips first
        assertTrue(v("2h 3h 4h 5h 7h") > v("As Kd Qh Js Tc"))              // any flush beats a straight
        assertTrue(v("Ks Kh Kd Qc Qs Qh 2d") == v("Ks Kh Kd Qc Qs 3h 2d")) // KKKQQ either way
        assertEquals(v("As Kd 9h 7s 5c 3d 2h"), v("As Kd 9h 7s 5c 4d 2h")) // only the best five count
    }

    @Test fun knownPreflopOddsHeadsUp() {
        // Well-known all-in equities against one random hand.
        val aa = Equity.of(Cards.parseAll("As Ah"), emptyList(), 1, trials = 60_000)
        assertEquals(0.852, aa.equity, 0.01)
        val aks = Equity.of(Cards.parseAll("As Ks"), emptyList(), 1, trials = 60_000)
        assertEquals(0.670, aks.equity, 0.01)
        val sevenTwo = Equity.of(Cards.parseAll("7c 2d"), emptyList(), 1, trials = 60_000)
        assertEquals(0.346, sevenTwo.equity, 0.012)
    }

    @Test fun moreOpponentsLowerTheOdds() {
        val one = Equity.of(Cards.parseAll("As Ah"), emptyList(), 1)
        val five = Equity.of(Cards.parseAll("As Ah"), emptyList(), 5)
        assertTrue(five.win < one.win)
        assertEquals(0.49, five.equity, 0.03) // AA against five players wins about half the time
    }

    @Test fun riverIsCountedExactly() {
        val nuts = Equity.of(Cards.parseAll("As Ks"), Cards.parseAll("Qs Js Ts 2c 3d"), 1)
        assertTrue(nuts.exact)
        assertEquals(1.0, nuts.win, 0.0)
        assertEquals(990, nuts.trials) // 45 choose 2 opponent hands
        // A split pot: the board is a royal flush everybody shares.
        val board = Equity.of(Cards.parseAll("2c 3d"), Cards.parseAll("As Ks Qs Js Ts"), 1)
        assertEquals(1.0, board.tie, 0.0)
        assertEquals(0.5, board.equity, 1e-9)
    }

    @Test fun turnIsCountedExactly() {
        // Ace-high flush draw on the turn against one random hand: ahead of most hands
        // already, plus 9 flush outs. Every river and every opponent hand is counted.
        val o = Equity.of(Cards.parseAll("Ah Kh"), Cards.parseAll("2h 7h 9c Js"), 1)
        println("AhKh on 2h7h9cJs vs one random hand: equity %.4f (win %.4f, tie %.4f)".format(o.equity, o.win, o.tie))
        assertTrue(o.exact)
        assertEquals(46 * 990, o.trials) // 46 unseen rivers x (45 choose 2) opponent hands
        // Cross-check the exact count against simulation.
        val mc = run {
            var eq = 0.0; val n = 200_000
            val rnd = kotlin.random.Random(3)
            val known = Cards.parseAll("Ah Kh 2h 7h 9c Js")
            val deck = (0 until 52).filter { it !in known }
            repeat(n) {
                val d = deck.shuffled(rnd)
                val board = Cards.parseAll("2h 7h 9c Js") + d[0]
                val me = xyz.halo.sudoku.poker.HandEvaluator.evaluate((board + Cards.parseAll("Ah Kh")).toIntArray())
                val them = xyz.halo.sudoku.poker.HandEvaluator.evaluate((board + d[1] + d[2]).toIntArray())
                eq += if (me > them) 1.0 else if (me == them) 0.5 else 0.0
            }
            eq / n
        }
        assertEquals(mc, o.equity, 0.005)
    }

    @Test fun rejectsBadInput() {
        assertTrue(runCatching { Equity.of(Cards.parseAll("As As"), emptyList(), 1) }.isFailure)
        assertTrue(runCatching { Equity.of(Cards.parseAll("As"), emptyList(), 1) }.isFailure)
    }

    @Test fun fastEnoughForAPhone() {
        val started = System.nanoTime()
        Equity.of(Cards.parseAll("Qs Jh"), Cards.parseAll("Ts 9d 2c"), 5, trials = 20_000)
        val ms = (System.nanoTime() - started) / 1e6
        println("20,000 run-outs against 5 players: %.0f ms".format(ms))
        assertTrue(ms < 2000)
    }
}

class CardRolesTest {
    private fun c(code: String, x: Double, y: Double, h: Double) = xyz.halo.sudoku.poker.SeenCard(Cards.parse(code), 0.9f, x, y, h * 0.6, h)
    private val split = xyz.halo.sudoku.poker.CardRoles::split

    @Test fun nearCardsAreYoursAndTheRowIsTheBoard() {
        // Board of four far away, two big cards held low in the frame.
        val seen = listOf(c("Qs", 200.0, 200.0, 30.0), c("Jd", 260.0, 202.0, 31.0), c("2c", 320.0, 199.0, 30.0), c("7h", 380.0, 201.0, 29.0),
            c("As", 250.0, 420.0, 70.0), c("Ks", 330.0, 430.0, 72.0))
        val s = split(seen, false, 480.0)
        assertTrue(s.sure)
        assertEquals(listOf("As", "Ks"), s.hole.map { Cards.code(it.card) })
        assertEquals(listOf("Qs", "Jd", "2c", "7h"), s.board.map { Cards.code(it.card) })
    }

    @Test fun twoCardsAloneAreYourHand() {
        val s = split(listOf(c("9c", 300.0, 300.0, 60.0), c("Tc", 360.0, 310.0, 60.0)), false, 480.0)
        assertEquals(2, s.hole.size); assertTrue(s.board.isEmpty())
    }

    @Test fun onceYourHandIsKnownEverythingGoesOnTheBoard() {
        val s = split(listOf(c("9c", 300.0, 300.0, 60.0), c("Tc", 360.0, 310.0, 60.0)), true, 480.0)
        assertTrue(s.hole.isEmpty()); assertEquals(2, s.board.size)
    }

    @Test fun sameSizeCardsAreNotGuessedAt() {
        val seen = listOf(c("Qs", 200.0, 200.0, 40.0), c("Jd", 260.0, 202.0, 41.0), c("2c", 320.0, 199.0, 40.0), c("As", 380.0, 205.0, 43.0), c("Ks", 440.0, 210.0, 42.0))
        val s = split(seen, false, 480.0)
        assertTrue(!s.sure)
        assertTrue(s.hole.isEmpty())
        assertEquals(5, s.board.size)
    }
}
