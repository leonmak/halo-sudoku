package xyz.halo.sudoku.service

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import xyz.halo.sudoku.ble.GlassesState
import xyz.halo.sudoku.ble.HaloLink
import xyz.halo.sudoku.ble.SudokuProtocol
import xyz.halo.sudoku.ocr.Images
import xyz.halo.sudoku.ocr.MlKitReader
import xyz.halo.sudoku.solver.Sudoku
import xyz.halo.sudoku.vision.Pt
import xyz.halo.sudoku.vision.SudokuReader

/** The current puzzle: the photo it came from, the digits as read (and corrected), and the answer. */
data class Puzzle(
    val photo: Bitmap?,
    val corners: List<Pt>?,
    val givens: IntArray,
    /** Cells with a digit the reader couldn't make out. */
    val unread: Set<Int>,
    /** Cells you changed by hand. */
    val edited: Set<Int> = emptySet(),
    val result: Sudoku.Result? = null,
)

sealed interface Status {
    data object Idle : Status
    data class Receiving(val bytes: Int) : Status
    data class Working(val what: String) : Status
    /** Solved; [sure] is false when the puzzle as read has more than one answer. */
    data class Done(val message: String, val sure: Boolean = true) : Status
    data class Failed(val message: String) : Status
}

/** Photo → grid → answer, shared by the screen and the glasses service. */
object Session {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var appContext: android.content.Context? = null

    /** Call once from the activity or service, so the digit model can be loaded from the app's assets. */
    fun init(context: android.content.Context) { appContext = context.applicationContext }

    // PaddleOCR's digit model (assets/ppocr, run by ONNX Runtime) reads the cells;
    // ML Kit helps with any it isn't sure of.
    private val reader by lazy {
        val model = runCatching {
            appContext!!.assets.open("ppocr/rec_digits.onnx").use { xyz.halo.sudoku.vision.PaddleDigitReader(it.readBytes()) }
        }.onFailure { note("digit model failed to load, using ML Kit only: ${it.message}") }.getOrNull()
        SudokuReader(MlKitReader(), model)
    }

    internal val _glasses = MutableStateFlow(GlassesState.Off)
    val glasses: StateFlow<GlassesState> = _glasses.asStateFlow()
    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()
    private val _puzzle = MutableStateFlow<Puzzle?>(null)
    val puzzle: StateFlow<Puzzle?> = _puzzle.asStateFlow()
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    /** Set by the service while the glasses link exists. */
    @Volatile internal var link: HaloLink? = null

    fun note(s: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        _log.value = (_log.value + "$t $s").takeLast(60)
        android.util.Log.i("HaloSudoku", s)
    }

    /** Debug builds keep the last few photos and what was read from them, for `adb shell run-as`. */
    @Volatile internal var debugDir: java.io.File? = null

    private fun keepForDebugging(bmp: Bitmap, text: () -> String) {
        val dir = debugDir ?: return
        runCatching {
            dir.mkdirs()
            val stamp = java.text.SimpleDateFormat("HHmmss", java.util.Locale.US).format(java.util.Date())
            java.io.File(dir, "$stamp.jpg").outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            java.io.File(dir, "$stamp.txt").writeText(text())
            dir.listFiles()?.sortedBy { it.name }?.dropLast(10)?.forEach { it.delete() } // keep the last 5 photos
        }
    }

    /** Ask the glasses for a photo. */
    fun capture() {
        val l = link
        if (l == null || !l.isReady) { _status.value = Status.Failed("Connect the glasses first."); return }
        l.show(SudokuProtocol.CAPTURE)
    }

    internal fun receiving(bytes: Int?) {
        if (bytes != null) _status.value = Status.Receiving(bytes)
    }

    fun fromJpeg(jpeg: ByteArray) {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        if (bmp == null) {
            fail("The photo from the glasses couldn't be opened.")
            return
        }
        fromBitmap(bmp)
    }

    fun fromBitmap(bmp: Bitmap) {
        scope.launch {
            _status.value = Status.Working("Looking for the grid...")
            try {
                val started = System.currentTimeMillis()
                val gray = Images.toGray(bmp)
                val reading = reader.read(gray)
                keepForDebugging(bmp) {
                    if (reading == null) "no grid (${reader.timings})\n" else
                        "${reader.timings}\nrotation ${reading.rotation}\npencil ${reading.found.pencil}\n" +
                            "unread ${reading.unread.sorted()}\ncells " +
                            reading.found.digits.joinToString("") { if (it == null) "." else "#" } +
                            "\ndigits ${reading.givens.joinToString("")}\n"
                }
                if (reading == null) {
                    _puzzle.value = Puzzle(bmp, null, IntArray(81), emptySet())
                    fail("No sudoku grid found. Fill more of the view with the puzzle, flat and well lit.")
                    return@launch
                }
                note("read ${reading.givens.count { it != 0 }} digits, ${reading.unread.size} unclear, ${reading.upright} upright, " +
                    "rotation ${reading.rotation * 90}°, ${System.currentTimeMillis() - started} ms (${reader.timings})" +
                    (if (reading.found.pencil.isNotEmpty()) ", ${reading.found.pencil.size} pencil marks ignored" else "") +
                    "\ndigits ${reading.givens.joinToString("")}")
                val k = bmp.width.toDouble() / gray.w // corners back in the photo's own pixels
                val corners = reading.found.corners.map { Pt(it.x * k, it.y * k) }
                _puzzle.value = Puzzle(bmp, corners, reading.givens, reading.unread)
                solve()
            } catch (e: Throwable) {
                android.util.Log.e("HaloSudoku", "reading failed", e)
                fail("Reading failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /** Change one cell (0 clears it) and solve again. */
    fun setCell(i: Int, digit: Int) {
        val p = _puzzle.value ?: Puzzle(null, null, IntArray(81), emptySet())
        val g = p.givens.copyOf().also { it[i] = digit }
        _puzzle.value = p.copy(givens = g, unread = p.unread - i, edited = p.edited + i, result = null)
        solve()
    }

    fun clear() {
        _puzzle.value = null
        _status.value = Status.Idle
        link?.show(SudokuProtocol.CLEAR)
    }

    private fun solve() {
        val p = _puzzle.value ?: return
        val read = p.givens.count { it != 0 }
        if (p.edited.isEmpty() && p.unread.size > read) {
            // Mostly unreadable usually means the grid was placed wrong, so the digits that
            // were read aren't to be trusted either: say so instead of asking for fixes.
            _status.value = Status.Failed("Couldn't read this puzzle reliably (only $read of ${read + p.unread.size} digits). " +
                "Try a closer, flatter photo, or type the digits in by tapping cells.")
            link?.show(SudokuProtocol.message(SudokuProtocol.COLOR_BAD, "Couldn't read it", "try closer and flat", 8))
            return
        }
        if (p.unread.isNotEmpty()) {
            val n = p.unread.size
            _status.value = Status.Failed("$n ${if (n == 1) "digit" else "digits"} couldn't be read: tap the orange cells to fill them in.")
            link?.show(SudokuProtocol.message(SudokuProtocol.COLOR_BAD, "$n unclear", "fix them on the phone", 8))
            return
        }
        val result = Sudoku.solve(p.givens)
        _puzzle.value = p.copy(result = result)
        when (result) {
            is Sudoku.Result.Solved -> {
                link?.show(SudokuProtocol.grid(p.givens, result.grid))
                _status.value = if (result.unique) Status.Done("Solved.") else
                    Status.Done("This is one answer, but the digits as read allow more than one: a digit was probably " +
                        "missed or misread. Compare the bold digits with the photo.", sure = false)
            }
            is Sudoku.Result.Conflict -> {
                _status.value = Status.Failed("Some digits clash (red): probably misread. Tap one to fix it.")
                link?.show(SudokuProtocol.message(SudokuProtocol.COLOR_BAD, "Digits clash", "fix them on the phone", 8))
            }
            Sudoku.Result.NoSolution -> {
                _status.value = Status.Failed("No answer exists for these digits: one is probably misread. Compare with the photo.")
                link?.show(SudokuProtocol.message(SudokuProtocol.COLOR_BAD, "No solution", "check digits on phone", 8))
            }
            is Sudoku.Result.TooFewClues -> {
                _status.value = Status.Failed("Only ${result.clues} digits found; a sudoku needs at least ${Sudoku.MIN_CLUES}.")
                link?.show(SudokuProtocol.message(SudokuProtocol.COLOR_BAD, "Too few digits", "try another photo", 8))
            }
        }
    }

    /** A picked or shared image that couldn't be decoded. */
    fun couldNotOpen(reason: String) {
        note("couldn't open the image: $reason")
        _status.value = Status.Failed("Couldn't open that image ($reason). Try another photo, or a JPEG/PNG copy of it.")
    }

    private fun fail(message: String) {
        note("failed: $message")
        _status.value = Status.Failed(message)
        link?.show(SudokuProtocol.message(SudokuProtocol.COLOR_BAD, "No sudoku found", "try again closer", 6))
    }
}
