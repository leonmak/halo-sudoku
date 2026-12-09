package xyz.halo.sudoku.vision

/** A digit read from one cell, and how sure the reader is (0..1). Digit 0 = nothing read. */
data class CellGuess(val digit: Int, val confidence: Float)

/** Reads the digit in each of a batch of cell images (any size, dark digit on light paper). */
fun interface CellReader {
    suspend fun read(cells: List<Gray>): List<CellGuess>
}
