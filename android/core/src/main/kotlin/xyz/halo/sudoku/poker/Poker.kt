package xyz.halo.sudoku.poker

import kotlin.random.Random

/**
 * A card as 0..51: rank * 4 + suit. Ranks 0..12 are 2..A; suits 0..3 are ♠ ♥ ♦ ♣.
 * Codes are rank then suit letter: "As", "Td", "7c", "2h".
 */
object Cards {
    const val RANKS = "23456789TJQKA"
    const val SUITS = "shdc"
    val SUIT_SYMBOLS = listOf("♠", "♥", "♦", "♣")

    fun rank(c: Int) = c / 4
    fun suit(c: Int) = c % 4
    fun of(rank: Int, suit: Int) = rank * 4 + suit

    fun code(c: Int) = "${RANKS[rank(c)]}${SUITS[suit(c)]}"

    /** "As", "AS", "10h", "Th" all parse. */
    fun parse(code: String): Int {
        val s = code.trim().replace("10", "T")
        require(s.length == 2) { "not a card: $code" }
        val r = RANKS.indexOf(s[0].uppercaseChar()); val u = SUITS.indexOf(s[1].lowercaseChar())
        require(r >= 0 && u >= 0) { "not a card: $code" }
        return of(r, u)
    }

    fun parseAll(codes: String): List<Int> = codes.split(Regex("[\\s,]+")).filter { it.isNotBlank() }.map(::parse)

    /** "A♠" style, for screens with the symbols. */
    fun pretty(c: Int) = "${if (rank(c) == 8) "10" else RANKS[rank(c)].toString()}${SUIT_SYMBOLS[suit(c)]}"

    fun isRed(c: Int) = suit(c) == 1 || suit(c) == 2
}

/**
 * Best five-card poker hand out of five to seven cards, as one comparable Int:
 * category in the top bits, then the deciding ranks, highest first. Bigger wins.
 */
object HandEvaluator {
    val CATEGORIES = listOf("High card", "Pair", "Two pair", "Three of a kind", "Straight", "Flush",
        "Full house", "Four of a kind", "Straight flush")

    fun category(value: Int) = value ushr 20

    fun evaluate(cards: IntArray, n: Int = cards.size): Int {
        val counts = IntArray(13)
        val suitMasks = IntArray(4)
        var mask = 0
        for (i in 0 until n) {
            val r = cards[i] / 4; val s = cards[i] % 4
            counts[r]++
            suitMasks[s] = suitMasks[s] or (1 shl r)
            mask = mask or (1 shl r)
        }
        // Straight flush / flush
        for (s in 0 until 4) {
            if (Integer.bitCount(suitMasks[s]) >= 5) {
                val sf = straightHigh(suitMasks[s])
                if (sf >= 0) return pack(8, sf)
                return pack(5, *topRanks(suitMasks[s], 5))
            }
        }
        var quad = -1; var trips1 = -1; var trips2 = -1; var pair1 = -1; var pair2 = -1
        for (r in 12 downTo 0) {
            when (counts[r]) {
                4 -> if (quad < 0) quad = r
                3 -> if (trips1 < 0) trips1 = r else if (trips2 < 0) trips2 = r
                2 -> if (pair1 < 0) pair1 = r else if (pair2 < 0) pair2 = r
            }
        }
        if (quad >= 0) return pack(7, quad, highestExcept(mask, quad))
        if (trips1 >= 0 && (trips2 >= 0 || pair1 >= 0)) return pack(6, trips1, maxOf(trips2, pair1))
        val st = straightHigh(mask)
        if (st >= 0) return pack(4, st)
        if (trips1 >= 0) {
            val k = topRanks(mask and (1 shl trips1).inv(), 2)
            return pack(3, trips1, k[0], k[1])
        }
        if (pair1 >= 0 && pair2 >= 0) return pack(2, pair1, pair2, highestExcept(mask, pair1, pair2))
        if (pair1 >= 0) {
            val k = topRanks(mask and (1 shl pair1).inv(), 3)
            return pack(1, pair1, k[0], k[1], k[2])
        }
        return pack(0, *topRanks(mask, 5))
    }

    /** Highest card of a straight in this rank mask (A-5 counts, with 5 high), or -1. */
    private fun straightHigh(m: Int): Int {
        for (hi in 12 downTo 4) {
            val run = 0x1F shl (hi - 4)
            if (m and run == run) return hi
        }
        val wheel = (1 shl 12) or 0xF // A 2 3 4 5
        return if (m and wheel == wheel) 3 else -1
    }

    private fun topRanks(m: Int, k: Int): IntArray {
        val out = IntArray(k); var n = 0
        for (r in 12 downTo 0) if (m and (1 shl r) != 0) { out[n++] = r; if (n == k) break }
        return out
    }

    private fun highestExcept(m: Int, vararg skip: Int): Int {
        var mm = m
        for (s in skip) mm = mm and (1 shl s).inv()
        return if (mm == 0) 0 else 31 - Integer.numberOfLeadingZeros(mm)
    }

    private fun pack(cat: Int, vararg ranks: Int): Int {
        var v = cat shl 20
        for ((i, r) in ranks.withIndex()) v = v or (r shl (16 - 4 * i))
        return v
    }

    fun describe(value: Int) = CATEGORIES[category(value)]
}

/** How a hand stands against [opponents] random hands. Fractions 0..1. */
data class Odds(val win: Double, val tie: Double, val lose: Double, val trials: Int, val exact: Boolean) {
    /** Share of the pot you'd expect: wins plus your share of ties. */
    var equity: Double = win + tie / 2
        internal set
}

object Equity {
    /**
     * Your chances with [hole] (2 cards) and [board] (0, 3, 4 or 5 cards) against
     * [opponents] players holding unknown cards, every unknown card equally likely.
     * Counts exactly when it's cheap (one opponent on the river or turn), otherwise
     * deals [trials] random run-outs.
     */
    fun of(hole: List<Int>, board: List<Int>, opponents: Int, trials: Int = 20_000, seed: Long = 1): Odds {
        require(hole.size == 2) { "two hole cards" }
        require(board.size <= 5) { "at most five board cards" }
        require(opponents in 1..9) { "1 to 9 opponents" }
        val known = hole + board
        require(known.distinct().size == known.size) { "a card appears twice" }
        val deck = (0 until 52).filter { it !in known }.toIntArray()
        if (opponents == 1 && board.size >= 4) return exactHeadsUp(hole, board, deck)

        val rnd = Random(seed)
        val need = 5 - board.size
        val mine = IntArray(7); val theirs = IntArray(7)
        var win = 0; var tie = 0.0; var tieCount = 0
        var equity = 0.0
        val d = deck.copyOf()
        repeat(trials) {
            // Partial Fisher-Yates: only as many cards as this run-out uses.
            val used = need + 2 * opponents
            for (i in 0 until used) { val j = i + rnd.nextInt(d.size - i); val t = d[i]; d[i] = d[j]; d[j] = t }
            for (i in 0 until 5) mine[i] = if (i < board.size) board[i] else d[i - board.size]
            mine[5] = hole[0]; mine[6] = hole[1]
            val me = HandEvaluator.evaluate(mine)
            var best = 0; var sharing = 1; var beaten = false
            for (o in 0 until opponents) {
                for (i in 0 until 5) theirs[i] = mine[i]
                theirs[5] = d[need + 2 * o]; theirs[6] = d[need + 2 * o + 1]
                val v = HandEvaluator.evaluate(theirs)
                if (v > me) { beaten = true; break }
                if (v == me) sharing++
                if (v > best) best = v
            }
            if (!beaten) {
                if (sharing == 1) { win++; equity += 1.0 } else { tieCount++; equity += 1.0 / sharing }
            }
        }
        val n = trials.toDouble()
        return Odds(win / n, tieCount / n, 1 - (win + tieCount) / n, trials, exact = false).also { it.equity = equity / n }
    }

    /** One opponent, board of four or five: every remaining combination, exactly. */
    private fun exactHeadsUp(hole: List<Int>, board: List<Int>, deck: IntArray): Odds {
        var win = 0L; var tie = 0L; var total = 0L
        val mine = IntArray(7); val theirs = IntArray(7)
        val rivers = if (board.size == 5) intArrayOf(-1) else deck
        for (river in rivers) {
            val b = if (river < 0) board else board + river
            for (i in 0 until 5) { mine[i] = b[i]; theirs[i] = b[i] }
            mine[5] = hole[0]; mine[6] = hole[1]
            val me = HandEvaluator.evaluate(mine)
            for (x in deck.indices) {
                if (deck[x] == river) continue
                for (y in x + 1 until deck.size) {
                    if (deck[y] == river) continue
                    theirs[5] = deck[x]; theirs[6] = deck[y]
                    val v = HandEvaluator.evaluate(theirs)
                    total++
                    if (me > v) win++ else if (me == v) tie++
                }
            }
        }
        val t = total.toDouble()
        return Odds(win / t, tie / t, 1 - (win + tie) / t, total.toInt(), exact = true)
    }
}
