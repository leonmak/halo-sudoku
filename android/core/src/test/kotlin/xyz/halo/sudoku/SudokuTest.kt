package xyz.halo.sudoku

import kotlin.math.hypot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.halo.sudoku.Fixtures.PUZZLE
import xyz.halo.sudoku.Fixtures.SOLUTION
import xyz.halo.sudoku.Fixtures.ints
import xyz.halo.sudoku.solver.Sudoku
import xyz.halo.sudoku.vision.Box
import xyz.halo.sudoku.vision.Glyph
import xyz.halo.sudoku.vision.GridFinder
import xyz.halo.sudoku.vision.Gray
import xyz.halo.sudoku.vision.Pt
import xyz.halo.sudoku.vision.SudokuReader

class SolverTest {
    @Test fun solvesAndKnowsTheAnswerIsUnique() {
        val r = Sudoku.solve(ints(PUZZLE)) as Sudoku.Result.Solved
        assertEquals(SOLUTION, r.grid.joinToString(""))
        assertTrue(r.unique)
        assertTrue(Sudoku.isSolved(r.grid))
    }

    @Test fun solvesAHardOneQuickly() {
        val hard = "800000000003600000070090200050007000000045700000100030001000068008500010090000400"
        val started = System.nanoTime()
        val r = Sudoku.solve(ints(hard)) as Sudoku.Result.Solved
        assertTrue(Sudoku.isSolved(r.grid) && r.unique)
        assertTrue("took too long", System.nanoTime() - started < 2_000_000_000)
        hard.forEachIndexed { i, c -> if (c != '0') assertEquals(c - '0', r.grid[i]) }
    }

    @Test fun spotsMoreThanOneAnswer() {
        // Take clues away one at a time until the puzzle stops having a single answer.
        val g = ints(PUZZLE)
        var result: Sudoku.Result = Sudoku.solve(g)
        for (i in 0 until 81) {
            if (g[i] == 0 || g.count { it != 0 } <= Sudoku.MIN_CLUES) continue
            g[i] = 0
            result = Sudoku.solve(g)
            if (result is Sudoku.Result.Solved && !result.unique) break
        }
        assertTrue(result is Sudoku.Result.Solved && !result.unique)
        assertTrue(Sudoku.isSolved((result as Sudoku.Result.Solved).grid))
    }

    @Test fun clashingGivensAreReportedByCell() {
        val g = ints(PUZZLE).also { it[2] = 5 } // a second 5 in the first row
        val r = Sudoku.solve(g) as Sudoku.Result.Conflict
        assertEquals(setOf(0, 2), r.cells)
    }

    @Test fun noSolutionAndTooFewClues() {
        // 1 is allowed in cell 2 by its row, column and box, but the only answer has 4 there.
        val g = ints(PUZZLE).also { it[2] = 1 }
        assertTrue(Sudoku.conflicts(g).isEmpty())
        assertEquals(Sudoku.Result.NoSolution, Sudoku.solve(g))
        assertEquals(Sudoku.Result.TooFewClues(0), Sudoku.solve(IntArray(81)))
    }

    @Test fun parses() {
        assertArrayEquals(ints(PUZZLE), Sudoku.parse(PUZZLE.replace('0', '.').chunked(9).joinToString("\n")))
    }
}

class VisionTest {
    private fun assertCornersNear(expected: List<Pt>, actual: List<Pt>, tol: Double) {
        expected.zip(actual).forEach { (e, a) -> assertTrue("corner $a, expected $e", hypot(e.x - a.x, e.y - a.y) < tol) }
    }

    private fun filledMask(found: List<Box?>) = found.joinToString("") { if (it == null) "0" else "1" }
    private val expectedMask = PUZZLE.map { if (it == '0') '0' else '1' }.joinToString("")

    /** Grid corners in the photo, given where the page went. */
    private fun gridCorners(pageCorners: List<Pt>): List<Pt> {
        val h = xyz.halo.sudoku.vision.Homography.of(listOf(Pt(0.0, 0.0), Pt(900.0, 0.0), Pt(900.0, 900.0), Pt(0.0, 900.0)), pageCorners)
        return Fixtures.pageCorners().map(h::map)
    }

    @Test fun findsAFlatGridAndItsDigits() {
        val corners = Fixtures.placed(900)
        val found = GridFinder.find(Fixtures.photo(Fixtures.page(PUZZLE), corners))!!
        assertCornersNear(gridCorners(corners), found.corners, 12.0)
        assertEquals(expectedMask, filledMask(found.digits))
    }

    @Test fun findsATurnedAndTiltedGrid() {
        val corners = Fixtures.placed(900, deg = 18.0, scale = 0.85, tilt = 0.15)
        val found = GridFinder.find(Fixtures.photo(Fixtures.page(PUZZLE), corners, seed = 2))!!
        assertCornersNear(gridCorners(corners), found.corners, 14.0)
        assertEquals(expectedMask, filledMask(found.digits))
    }

    @Test fun findsASmallGridInAWidePhoto() {
        // Glasses see a lot of the room: the grid fills a third of a 640 px frame.
        val corners = Fixtures.placed(900, w = 640, h = 480, scale = 0.45, deg = -6.0)
        val found = GridFinder.find(Fixtures.photo(Fixtures.page(PUZZLE), corners, w = 640, h = 480, seed = 3))!!
        assertEquals(expectedMask, filledMask(found.digits))
    }

    @Test fun findsEveryDigitOnASidewaysPage() {
        // A sideways "1" is short and wide: it must still count as a digit.
        val found = GridFinder.find(Fixtures.photo(Fixtures.page(PUZZLE, font = "Serif"), Fixtures.placed(900, deg = 90.0)))!!
        assertEquals(PUZZLE.count { it != '0' }, found.digits.count { it != null })
    }

    @Test fun noGridNoResult() {
        val blank = Gray(640, 480).also { g -> for (i in g.px.indices) g.px[i] = 120 + (i % 7) }
        assertNull(GridFinder.find(blank))
    }

    @Test fun sheetKeepsOnlyTheDigits() {
        val found = GridFinder.find(Fixtures.photo(Fixtures.page(PUZZLE), Fixtures.placed(900)))!!
        // Empty cell centres are white on the sheet, filled ones have ink.
        val c = GridFinder.CELL
        for (i in 0 until 81) {
            val x0 = (i % 9) * c; val y0 = (i / 9) * c
            val dark = (y0 until y0 + c).sumOf { y -> (x0 until x0 + c).count { x -> found.sheet[x, y] < 100 } }
            if (PUZZLE[i] == '0') assertEquals("cell $i", 0, dark) else assertTrue("cell $i", dark > 20)
        }
    }

    @Test fun rotatesImages() {
        val g = Gray(3, 2, intArrayOf(1, 2, 3, 4, 5, 6))
        val r = g.rotated(1) // clockwise
        assertEquals(2, r.w); assertEquals(3, r.h)
        assertArrayEquals(intArrayOf(4, 1, 5, 2, 6, 3), r.px)
        assertArrayEquals(g.px, g.rotated(4).px)
    }
}

class ReaderTest {
    @Test fun readsThePuzzleFromAPhoto() = runBlocking {
        val photo = Fixtures.photo(Fixtures.page(PUZZLE), Fixtures.placed(900, deg = 8.0, tilt = 0.1))
        val r = SudokuReader(Fixtures.TemplateReader()).read(photo)!!
        assertEquals(PUZZLE, r.givens.joinToString(""))
        assertTrue(r.unread.isEmpty())
        assertEquals(0, r.rotation)
    }

    @Test fun readsASidewaysPhoto() = runBlocking {
        // The page lies turned a quarter: digits come out sideways until rotated back.
        val photo = Fixtures.photo(Fixtures.page(PUZZLE), Fixtures.placed(900, deg = 90.0, scale = 0.8))
        val reader = SudokuReader(Fixtures.TemplateReader())
        val r = reader.read(photo)!!
        assertEquals(PUZZLE, r.givens.joinToString(""))
        assertEquals(3, r.rotation) // turned back anticlockwise once
        assertEquals(3, reader.preferredRotation) // tried first next time
    }

    @Test fun glyphsGoToTheCellUnderThem() {
        val c = GridFinder.CELL
        val filled = List(81) { it in setOf(0, 1, 10, 80) }
        val glyphs = listOf(
            Glyph("53", Box(5, 5, 2 * c - 5, c - 5)),          // one word over cells 0 and 1
            Glyph("l", Box(c + 15, c + 5, c + 25, 2 * c - 5)),  // "1" read as a letter, cell 10
            Glyph("7", Box(4 * c + 10, 4 * c + 10, 4 * c + 30, 5 * c - 10)), // over an empty cell: ignored
            Glyph("B", Box(8 * c + 10, 8 * c + 5, 9 * c - 10, 9 * c - 5)),  // "8" read as B, cell 80
        )
        val g = SudokuReader.assign(glyphs, filled)
        assertEquals(5, g[0]); assertEquals(3, g[1]); assertEquals(1, g[10]); assertEquals(8, g[80])
        assertEquals(0, g[40])
    }

    @Test fun rotatingCellsMatchesRotatingTheImage() {
        val cells = List(81) { it == 0 } // top-left
        assertTrue(SudokuReader.rotateCells(cells, 1)[8])      // → top-right
        assertTrue(SudokuReader.rotateCells(cells, 2)[80])     // → bottom-right
        assertTrue(SudokuReader.rotateCells(cells, 3)[72])     // → bottom-left
    }

    @Test fun digitShapesTellSidewaysFromUpright() {
        val upright = listOf(Box(0, 0, 20, 32), Box(0, 0, 8, 32), Box(0, 0, 22, 30))
        val sideways = upright.map { Box(it.t, it.l, it.b, it.r) }
        assertFalse(SudokuReader.isSideways(upright))
        assertTrue(SudokuReader.isSideways(sideways))
    }

    /** A reader that reads digits whichever way they face, like ML Kit. */
    private class AnyWayReader(private val truth: String) : xyz.halo.sudoku.vision.DigitReader {
        var calls = mutableListOf<Int>()
        override suspend fun read(sheet: Gray): List<Glyph> {
            calls += 0
            // Returns every digit at its upright position no matter how the sheet is turned,
            // i.e. it would read a sideways grid "successfully" if allowed to.
            val c = GridFinder.CELL
            return truth.mapIndexedNotNull { i, ch -> if (ch == '0') null else Glyph("$ch", Box((i % 9) * c + 10, (i / 9) * c + 10, (i % 9) * c + 30, (i / 9) * c + 40)) }
        }
    }

    @Test fun neverTriesTheWrongAxis() = runBlocking {
        val photo = Fixtures.photo(Fixtures.page(PUZZLE), Fixtures.placed(900, deg = 90.0, scale = 0.8))
        val reader = AnyWayReader(PUZZLE)
        val r = SudokuReader(reader).read(photo)!!
        assertTrue("rotation ${r.rotation}", r.rotation == 1 || r.rotation == 3)
        assertTrue(reader.calls.size <= 2)
    }

    /**
     * Behaves like ML Kit on a clean grid: on the upright sheet it reads only a few
     * digits, but on the half-turned sheet it reads every digit correctly and says
     * the text runs at 180 degrees.
     */
    private class UpsideDownReader(private val truth: String) : xyz.halo.sudoku.vision.DigitReader {
        var turn = 0
        override suspend fun read(sheet: Gray): List<Glyph> {
            val c = GridFinder.CELL
            val upsideDown = turn++ == 0 // 180 degrees is tried first (preferredRotation = 2), then 0
            return truth.mapIndexedNotNull { i, ch ->
                if (ch == '0' || (!upsideDown && i % 4 != 0)) return@mapIndexedNotNull null
                val j = if (upsideDown) 80 - i else i // where the digit sits on the half-turned sheet
                Glyph("$ch", Box((j % 9) * c + 10, (j / 9) * c + 10, (j % 9) * c + 30, (j / 9) * c + 40), if (upsideDown) 180.0 else 0.0)
            }
        }
    }

    @Test fun upsideDownTextIsTurnedBackNotTakenAsAnotherPuzzle() = runBlocking {
        val photo = Fixtures.photo(Fixtures.page(PUZZLE), Fixtures.placed(900))
        val reader = SudokuReader(UpsideDownReader(PUZZLE)).also { it.preferredRotation = 2 }
        val r = reader.read(photo)!!
        assertEquals(0, r.rotation)
        assertEquals(PUZZLE, r.givens.joinToString(""))
    }

    @Test fun rotatingDigitGridsMatchesRotatingCells() {
        val g = IntArray(81).also { it[0] = 5 }
        assertEquals(5, SudokuReader.rotateGrid(g, 1)[8])
        assertEquals(5, SudokuReader.rotateGrid(g, 2)[80])
    }

    @Test fun noGridNoReading() = runBlocking {
        assertNull(SudokuReader(Fixtures.TemplateReader()).read(Gray(320, 240)))
    }
}

