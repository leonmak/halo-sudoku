package xyz.halo.sudoku.solver

/**
 * A 9×9 sudoku: 81 cells row by row, 0 = empty. Pure Kotlin, no Android.
 *
 * Solving is backtracking with bitmasks, always filling the cell with the fewest
 * candidates first. It stops after finding two solutions, so it can tell you
 * whether the puzzle as read from the photo has exactly one answer.
 */
object Sudoku {
    sealed interface Result {
        data class Solved(val grid: IntArray, val unique: Boolean) : Result
        /** Two givens clash (same digit twice in a row, column or box): a misread digit. */
        data class Conflict(val cells: Set<Int>) : Result
        data object NoSolution : Result
        data class TooFewClues(val clues: Int) : Result
    }

    const val MIN_CLUES = 17 // no proper sudoku has fewer

    fun row(i: Int) = i / 9
    fun col(i: Int) = i % 9
    fun box(i: Int) = (row(i) / 3) * 3 + col(i) / 3

    fun parse(s: String): IntArray {
        val digits = s.filter { it.isDigit() || it == '.' }.map { if (it == '.') 0 else it - '0' }
        require(digits.size == 81) { "need 81 cells, got ${digits.size}" }
        return digits.toIntArray()
    }

    /** Cells whose digit also appears in the same row, column or box. */
    fun conflicts(g: IntArray): Set<Int> {
        val out = mutableSetOf<Int>()
        for (i in 0 until 81) {
            if (g[i] == 0) continue
            for (j in i + 1 until 81) {
                if (g[j] == g[i] && (row(i) == row(j) || col(i) == col(j) || box(i) == box(j))) {
                    out += i; out += j
                }
            }
        }
        return out
    }

    fun solve(givens: IntArray): Result {
        require(givens.size == 81 && givens.all { it in 0..9 })
        val clues = givens.count { it != 0 }
        conflicts(givens).takeIf { it.isNotEmpty() }?.let { return Result.Conflict(it) }
        if (clues < MIN_CLUES) return Result.TooFewClues(clues)

        val g = givens.copyOf()
        val rows = IntArray(9); val cols = IntArray(9); val boxes = IntArray(9)
        for (i in 0 until 81) if (g[i] != 0) {
            val bit = 1 shl g[i]
            rows[row(i)] = rows[row(i)] or bit; cols[col(i)] = cols[col(i)] or bit; boxes[box(i)] = boxes[box(i)] or bit
        }
        var first: IntArray? = null
        var count = 0
        var steps = 0L

        fun search(): Boolean { // true = stop
            if (++steps > MAX_STEPS) return true
            var best = -1
            var bestMask = 0
            var bestCount = 10
            for (i in 0 until 81) {
                if (g[i] != 0) continue
                val mask = ALL and (rows[row(i)] or cols[col(i)] or boxes[box(i)]).inv()
                val n = Integer.bitCount(mask)
                if (n < bestCount) { best = i; bestMask = mask; bestCount = n; if (n <= 1) break }
            }
            if (best == -1) {
                count++
                if (first == null) first = g.copyOf()
                return count >= 2
            }
            var mask = bestMask
            while (mask != 0) {
                val bit = mask and -mask
                mask = mask xor bit
                val d = Integer.numberOfTrailingZeros(bit)
                g[best] = d
                rows[row(best)] = rows[row(best)] or bit; cols[col(best)] = cols[col(best)] or bit; boxes[box(best)] = boxes[box(best)] or bit
                val stop = search()
                rows[row(best)] = rows[row(best)] xor bit; cols[col(best)] = cols[col(best)] xor bit; boxes[box(best)] = boxes[box(best)] xor bit
                g[best] = 0
                if (stop) return true
            }
            return false
        }
        search()
        val solution = first ?: return Result.NoSolution
        return Result.Solved(solution, unique = count == 1)
    }

    /** True if [g] is a complete, valid grid. */
    fun isSolved(g: IntArray) = g.size == 81 && g.all { it in 1..9 } && conflicts(g).isEmpty()

    private const val ALL = 0x3FE // bits 1-9
    private const val MAX_STEPS = 2_000_000L
}
