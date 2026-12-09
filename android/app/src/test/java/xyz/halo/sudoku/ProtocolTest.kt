package xyz.halo.sudoku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import xyz.halo.sudoku.ble.SudokuProtocol

private const val PUZZLE = "530070000600195000098000060800060003400803001700020006060000280000419005000080079"
private const val SOLUTION = "534678912672195348198342567859761423426853791713924856961537284287419635345286179"
private fun ints(s: String) = s.map { it - '0' }.toIntArray()

class ProtocolTest {
    @Test fun gridCommand() {
        val s = SudokuProtocol.grid(ints(PUZZLE), ints(SOLUTION))
        assertEquals("G|$PUZZLE|$SOLUTION", s)
    }

    @Test fun messageIsCleanAscii() {
        assertEquals("M|16729402|No grid found|hold it closer|5",
            SudokuProtocol.message(SudokuProtocol.COLOR_BAD, "No grid found", "hold it closer", 5))
        assertFalse(SudokuProtocol.message(0, "a|b").contains("a|b"))
    }

    @Test fun events() {
        assertEquals(SudokuProtocol.Event.Capturing, SudokuProtocol.parseEvent("P".toByteArray()))
        assertEquals(SudokuProtocol.Event.Ready, SudokuProtocol.parseEvent("R".toByteArray()))
        assertEquals(SudokuProtocol.Event.Error("x"), SudokuProtocol.parseEvent("Ex".toByteArray()))
        assertNotNull(SudokuProtocol.parseEvent("L".toByteArray()))
    }
}
