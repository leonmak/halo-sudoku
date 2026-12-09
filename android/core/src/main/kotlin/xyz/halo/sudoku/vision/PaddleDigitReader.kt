package xyz.halo.sudoku.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer

/**
 * Reads cells with PaddleOCR's PP-OCRv5 mobile text-line recogniser, trimmed to answer
 * only "blank" or a digit 1-9 (tools/slim_ppocr.py). Runs on ONNX Runtime: the same
 * Java API on the phone (onnxruntime-android) and on a computer (onnxruntime), so the
 * tests run this exact code.
 *
 * Input: each cell scaled to 48×48, grey copied to three channels, (v/255 - 0.5)/0.5.
 * Output: [N, T, 10] probabilities over time steps; greedy CTC decoding (best class per
 * step, repeats merged, blanks dropped) should leave exactly one digit.
 */
class PaddleDigitReader(model: ByteArray) : CellReader, AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = env.createSession(model, OrtSession.SessionOptions())
    private val input = session.inputNames.first()

    override suspend fun read(cells: List<Gray>): List<CellGuess> {
        if (cells.isEmpty()) return emptyList()
        val n = cells.size
        val data = FloatBuffer.allocate(n * 3 * S * S)
        for (cell in cells) {
            val plane = FloatArray(S * S)
            for (y in 0 until S) for (x in 0 until S) {
                val v = cell.sample((x + 0.5) * cell.w / S, (y + 0.5) * cell.h / S)
                plane[y * S + x] = (v / 255f - 0.5f) / 0.5f
            }
            repeat(3) { data.put(plane) }
        }
        data.rewind()
        OnnxTensor.createTensor(env, data, longArrayOf(n.toLong(), 3, S.toLong(), S.toLong())).use { t ->
            session.run(mapOf(input to t)).use { out ->
                @Suppress("UNCHECKED_CAST")
                val probs = out[0].value as Array<Array<FloatArray>> // [N][T][10]
                return probs.map { decode(it) }
            }
        }
    }

    override fun close() = session.close()

    companion object {
        const val S = 48

        /** Greedy CTC over [T][10] (class 0 = blank, k = digit k). */
        fun decode(steps: Array<FloatArray>): CellGuess {
            val best = steps.map { p -> p.indices.maxBy { p[it] } }
            val digits = best.filterIndexed { i, c -> c != 0 && (i == 0 || best[i - 1] != c) }
            if (digits.isEmpty()) return CellGuess(0, steps.maxOf { p -> (1..9).maxOf { p[it] } })
            val d = digits.groupingBy { it }.eachCount().maxBy { it.value }.key
            val peak = steps.maxOf { it[d] }
            // More than one digit in a single cell: something's off, so trust it less.
            return CellGuess(d, if (digits.distinct().size == 1) peak else peak * 0.5f)
        }
    }
}
