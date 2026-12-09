package xyz.halo.sudoku.service

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import xyz.halo.sudoku.ble.SudokuProtocol
import xyz.halo.sudoku.poker.Cards
import xyz.halo.sudoku.poker.Equity
import xyz.halo.sudoku.poker.HandEvaluator
import xyz.halo.sudoku.poker.Odds

/** What the app is doing: which screen, and what the glasses' button means. */
enum class Mode { Sudoku, Poker }

object Modes {
    private val _mode = MutableStateFlow(Mode.Sudoku)
    val mode: StateFlow<Mode> = _mode.asStateFlow()
    private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences("table", Context.MODE_PRIVATE)
        _mode.value = runCatching { Mode.valueOf(prefs!!.getString("mode", "Sudoku")!!) }.getOrDefault(Mode.Sudoku)
    }

    fun set(m: Mode) {
        _mode.value = m
        prefs?.edit()?.putString("mode", m.name)?.apply()
        if (m == Mode.Poker) PokerSession.showOnGlasses() else Session.link?.show(SudokuProtocol.CLEAR)
    }
}

/** A Texas Hold'em hand being worked out: your two cards, the board, how many opponents. */
data class PokerHand(
    val hole: List<Int?> = listOf(null, null),
    val board: List<Int?> = List(5) { null },
    val opponents: Int = 2,
) {
    /** Slots 0-1 are your hand, 2-6 the board. */
    fun slot(i: Int) = if (i < 2) hole[i] else board[i - 2]
    fun with(i: Int, card: Int?) = if (i < 2) copy(hole = hole.toMutableList().also { it[i] = card }) else copy(board = board.toMutableList().also { it[i - 2] = card })
    val used get() = (hole + board).filterNotNull().toSet()
    /** The board cards dealt so far, in order (flop, turn, river), stopping at the first gap. */
    val dealt get() = board.takeWhile { it != null }.filterNotNull()
}

data class PokerResult(val odds: Odds, val made: String?, val ms: Long)

object PokerSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    private val _hand = MutableStateFlow(PokerHand())
    val hand: StateFlow<PokerHand> = _hand.asStateFlow()
    private val _result = MutableStateFlow<PokerResult?>(null)
    val result: StateFlow<PokerResult?> = _result.asStateFlow()
    private val _problem = MutableStateFlow<String?>(null)
    val problem: StateFlow<String?> = _problem.asStateFlow()

    private val _scan = MutableStateFlow<String?>(null)
    /** What the last photo was read as, for the screen. */
    val scan: StateFlow<String?> = _scan.asStateFlow()

    @Volatile private var appContext: Context? = null
    fun init(context: Context) { appContext = context.applicationContext }

    /** The corner detector (assets/cards/cards.onnx), or null if the app ships without it. */
    private val detector by lazy {
        runCatching { appContext!!.assets.open("cards/cards.onnx").use { xyz.halo.sudoku.poker.CardDetector(it.readBytes()) } }
            .onFailure { Session.note("card detector not available: ${it.message}") }.getOrNull()
    }

    /**
     * Cards read from a photo. The first photo of a hand gives your two cards (the two the
     * detector is surest of, if it sees more; the rest go on the board); later photos add
     * any new cards to the board.
     */
    fun fromPhoto(bmp: android.graphics.Bitmap) {
        scope.launch {
            val det = detector ?: run { _scan.value = "Card reading isn't in this build yet."; return@launch }
            _scan.value = "Reading cards..."
            val started = System.currentTimeMillis()
            val g = xyz.halo.sudoku.ocr.Images.toColor(bmp, 1600)
            val seen = runCatching { det.detect(g) }.getOrElse { _scan.value = "Couldn't read the photo: ${it.message}"; return@launch }
            val ms = System.currentTimeMillis() - started
            Session.note("cards ${ms} ms: " + seen.joinToString { "${Cards.code(it.card)} ${"%.2f".format(it.confidence)}" })
            var roles = ""
            if (seen.isEmpty()) { _scan.value = "No cards found. Get the corners (rank and suit) in view."; showOnGlasses(); return@launch }
            var h = _hand.value
            val new = seen.filter { it.card !in h.used }
            // Whose cards: nearer (bigger, lower) cards are yours, a row further away is the board.
            val split = xyz.halo.sudoku.poker.CardRoles.split(new, holeKnown = h.hole.any { it != null }, photoHeight = g.h.toDouble())
            split.hole.take(2).forEachIndexed { i, c -> h = h.with(i, c.card) }
            var slot = 2 + h.dealt.size
            for (c in split.board) if (slot <= 6) { h = h.with(slot, c.card); slot++ }
            roles = split.why + if (split.sure) "" else " (check)"
            _hand.value = h
            val unsure = seen.filter { it.confidence < 0.6f }
            _scan.value = "Read " + seen.joinToString(" ") { Cards.pretty(it.card) } + " in $ms ms: $roles" +
                (if (unsure.isNotEmpty()) ". Not sure of " + unsure.joinToString(" ") { Cards.pretty(it.card) } + ": check them." else ".")
            recompute()
        }
    }

    fun set(slot: Int, card: Int?) { _hand.value = _hand.value.with(slot, card); recompute() }
    fun setOpponents(n: Int) { _hand.value = _hand.value.copy(opponents = n.coerceIn(1, 9)); recompute() }
    fun newHand() {
        _scan.value = null
        _hand.value = PokerHand(opponents = _hand.value.opponents)
        recompute()
    }

    private fun recompute() {
        job?.cancel()
        val h = _hand.value
        val hole = h.hole.filterNotNull()
        val board = h.dealt
        _problem.value = when {
            hole.size < 2 -> null
            board.size in 1..2 -> "The flop is three cards: add ${3 - board.size} more."
            h.board.filterNotNull().size != board.size -> "Fill the board left to right (flop, turn, river)."
            else -> null
        }
        if (hole.size < 2 || _problem.value != null) {
            _result.value = null
            showOnGlasses()
            return
        }
        job = scope.launch {
            val started = System.currentTimeMillis()
            val odds = Equity.of(hole, board, h.opponents, trials = 30_000)
            val made = if (board.size >= 3) HandEvaluator.describe(HandEvaluator.evaluate((hole + board).toIntArray())) else null
            _result.value = PokerResult(odds, made, System.currentTimeMillis() - started)
            showOnGlasses()
        }
    }

    /** Two lines on the glasses (ASCII only): the cards, then the odds. */
    fun showOnGlasses() {
        if (Modes.mode.value != Mode.Poker) return
        val link = Session.link ?: return
        val h = _hand.value
        val hole = h.hole.filterNotNull()
        val r = _result.value
        if (hole.size < 2) {
            link.show(SudokuProtocol.message(SudokuProtocol.COLOR_INFO, "Poker", "enter your cards on the phone", 0))
            return
        }
        val cards = hole.joinToString(" ") { Cards.code(it) } + (if (h.dealt.isNotEmpty()) " | " + h.dealt.joinToString(" ") { Cards.code(it) } else "")
        val line2 = if (r == null) (_problem.value ?: "working...") else
            "Win %d%%  tie %d%%  vs %d".format((r.odds.win * 100).toInt(), (r.odds.tie * 100).toInt(), h.opponents)
        val pct = r?.odds?.equity ?: 0.0
        val color = when {
            r == null -> SudokuProtocol.COLOR_INFO
            pct >= 1.0 / (h.opponents + 1) * 1.3 -> SudokuProtocol.COLOR_OK   // well above a fair share
            pct >= 1.0 / (h.opponents + 1) * 0.8 -> 0xFFB000                  // about a fair share
            else -> SudokuProtocol.COLOR_BAD
        }
        link.show(SudokuProtocol.message(color, cards, line2, 0))
    }
}
