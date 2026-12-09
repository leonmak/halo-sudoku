package xyz.halo.sudoku.ble

import java.util.UUID

/**
 * Wire-level details of talking to Halo (docs.brilliant.xyz/halo/halo-sdk-bluetooth-specs),
 * and of sudoku.lua's messages. Pure: unit tested.
 */
object SudokuProtocol {
    val SERVICE: UUID = UUID.fromString("7a230001-5475-a6a4-654c-8431f6ad49c4")
    val TX: UUID = UUID.fromString("7a230002-5475-a6a4-654c-8431f6ad49c4") // we write Lua / data
    val RX: UUID = UUID.fromString("7a230003-5475-a6a4-654c-8431f6ad49c4") // Halo notifies
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val DATA: Byte = 0x01
    const val BREAK: Byte = 0x03

    /** brilliant-msg camera.lua's photo flags (after the 0x01 marker). */
    const val IMAGE_CHUNK: Byte = 0x07
    const val IMAGE_END: Byte = 0x08

    const val COLOR_INFO = 0x64D2FF
    const val COLOR_OK = 0x30D158
    const val COLOR_BAD = 0xFF453A

    // ---------- uploading the Lua app ----------

    /** Same escaping as the official SDK's upload_file_from_string. */
    fun luaEscape(content: String): String = content
        .replace("\r", "")
        .replace("\\", "\\\\")
        .replace("\n", "\\n")
        .replace("\t", "\\t")
        .replace("'", "\\'")
        .replace("\"", "\\\"")

    /** Splits escaped text so no chunk ends in the middle of an escape sequence. */
    fun chunks(escaped: String, max: Int): List<String> {
        require(max >= 2)
        val out = mutableListOf<String>()
        var i = 0
        while (i < escaped.length) {
            var end = minOf(i + max, escaped.length)
            if (end < escaped.length) {
                var slashes = 0
                var j = end - 1
                while (j >= i && escaped[j] == '\\') { slashes++; j-- }
                if (slashes % 2 == 1) end--
            }
            out += escaped.substring(i, end)
            i = end
        }
        return out
    }

    /** Lua REPL lines that write `name` on the device. Each one prints 1 when done. */
    fun uploadLines(name: String, content: String, maxLua: Int): List<String> {
        val budget = maxLua - "f:write(\"\");print(1)".length
        return listOf("f=frame.file.open('$name','w');print(1)") +
            chunks(luaEscape(content), budget).map { "f:write(\"$it\");print(1)" } +
            listOf("f:close();print(1)")
    }

    // ---------- screens (phone -> glasses) ----------

    /** Halo's font is ASCII; '|' is the field separator. */
    fun clean(s: String, max: Int): String {
        val ascii = java.text.Normalizer.normalize(s.replace("°", " deg"), java.text.Normalizer.Form.NFKD)
            .replace(Regex("[^\\x20-\\x7E]"), "")
            .replace('|', '/')
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (ascii.length <= max) ascii else ascii.take(max - 3) + "..."
    }

    /** A message: two short lines, cleared after [seconds] (0 = keep). */
    fun message(color: Int, line1: String, line2: String = "", seconds: Int = 0) =
        "M|$color|${clean(line1, 26)}|${clean(line2, 26)}|$seconds"

    /**
     * The solved grid: [givens] and [solution] are 81 cells each, row by row,
     * 0 for empty. Givens are drawn grey, the digits we filled in green.
     */
    fun grid(givens: IntArray, solution: IntArray): String {
        require(givens.size == 81 && solution.size == 81)
        return "G|${givens.joinToString("")}|${solution.joinToString("")}"
    }

    const val CLEAR = "C"
    const val CAPTURE = "P"

    // ---------- events (glasses -> phone) ----------

    sealed interface Event {
        data object Ready : Event
        /** The button was pressed: a photo is on its way. */
        data object Capturing : Event
        data object DoublePress : Event
        data object LongPress : Event
        data class Error(val message: String) : Event
    }

    /** Parses a data notification (after the 0x01 marker has been removed). */
    fun parseEvent(payload: ByteArray): Event? {
        val s = String(payload, Charsets.UTF_8)
        return when (s.firstOrNull()) {
            'R' -> Event.Ready
            'P' -> Event.Capturing
            'W' -> Event.DoublePress
            'L' -> Event.LongPress
            'E' -> Event.Error(s.drop(1))
            else -> null
        }
    }
}

/** brilliant-msg message framing for data.lua. */
object BrilliantMsg {
    const val MSG_TEXT = 0x10
    const val HALO_RECEIVE_BUFFER = 4096
    const val MAX_MESSAGE = 65_535

    /** data.lua's per-packet ACK, after the notification's 0x01 marker: 01 00 <status>. */
    fun ackStatus(n: ByteArray): Int? =
        if (n.size == 4 && n[0] == SudokuProtocol.DATA && n[1].toInt() == 1 && n[2].toInt() == 0) n[3].toInt() else null

    fun bleWriteSize(maxWrite: Int): Int {
        val packets = (maxWrite + 7) / 251
        return if (packets == 0) maxWrite else packets * 251 - 7
    }

    fun packetSize(mtu: Int): Int = bleWriteSize(minOf(mtu - 3, 512)) - 1

    fun window(packetSize: Int, receiveBuffer: Int = HALO_RECEIVE_BUFFER): Int = maxOf(1, receiveBuffer / (packetSize + 2))

    /** Each packet: 0x01, code, [size hi, size lo on the first], data. */
    fun packets(code: Int, payload: ByteArray, packetSize: Int): List<ByteArray> {
        require(code in 0..255)
        require(payload.size <= MAX_MESSAGE)
        require(packetSize > 3)
        val out = mutableListOf<ByteArray>()
        val first = minOf(packetSize - 3, payload.size)
        out += byteArrayOf(SudokuProtocol.DATA, code.toByte(), (payload.size shr 8).toByte(), payload.size.toByte()) +
            payload.copyOfRange(0, first)
        var sent = first
        while (sent < payload.size) {
            val n = minOf(packetSize - 1, payload.size - sent)
            out += byteArrayOf(SudokuProtocol.DATA, code.toByte()) + payload.copyOfRange(sent, sent + n)
            sent += n
        }
        return out
    }
}
