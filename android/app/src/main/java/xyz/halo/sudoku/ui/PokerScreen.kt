package xyz.halo.sudoku.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import xyz.halo.sudoku.poker.Cards
import xyz.halo.sudoku.service.PokerHand
import xyz.halo.sudoku.service.PokerSession

private val CardRed = Color(0xFFD70015)
private val CardBlack = Color(0xFF1C1C1E)
private val Felt = Color(0xFF0F5132)

/** Texas Hold'em: tap your two cards and the board, get your odds against N players. */
@Composable
fun PokerScreen(onScan: () -> Unit) {
    val hand by PokerSession.hand.collectAsStateWithLifecycle()
    val scan by PokerSession.scan.collectAsStateWithLifecycle()
    val result by PokerSession.result.collectAsStateWithLifecycle()
    val problem by PokerSession.problem.collectAsStateWithLifecycle()
    var selected by rememberSaveable { mutableIntStateOf(firstEmpty(hand)) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onScan) { Text("Scan cards (photo)") }
        }
        scan?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().background(Felt).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Your hand", color = Color.White, style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (i in 0..1) CardSlot(hand.slot(i), i == selected, Modifier.width(52.dp)) { selected = i }
                }
                Text("Board  (flop · turn · river)", color = Color.White, style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (i in 2..6) {
                        if (i == 5 || i == 6) Spacer(Modifier.width(4.dp))
                        CardSlot(hand.slot(i), i == selected, Modifier.width(52.dp)) { selected = i }
                    }
                }
            }
        }

        // The deck: tap a card to put it in the highlighted slot.
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (suit in 0..3) Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    for (rank in 12 downTo 0) {
                        val c = Cards.of(rank, suit)
                        val usedElsewhere = c in hand.used && hand.slot(selected) != c
                        PickCard(c, usedElsewhere, Modifier.weight(1f)) {
                            PokerSession.set(selected, c)
                            selected = firstEmpty(PokerSession.hand.value, after = selected)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = { PokerSession.set(selected, null) }, enabled = hand.slot(selected) != null) { Text("Remove card") }
                    OutlinedButton(onClick = { PokerSession.newHand(); selected = 0 }) { Text("New hand") }
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Opponents", Modifier.weight(1f))
                    OutlinedButton(onClick = { PokerSession.setOpponents(hand.opponents - 1) }, enabled = hand.opponents > 1) { Text("−") }
                    Text("${hand.opponents}", Modifier.padding(horizontal = 16.dp), fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    OutlinedButton(onClick = { PokerSession.setOpponents(hand.opponents + 1) }, enabled = hand.opponents < 9) { Text("+") }
                }
                val r = result
                when {
                    problem != null -> Text(problem!!, color = CardRed)
                    hand.hole.any { it == null } -> Text("Pick your two cards to see your odds.")
                    r == null -> Text("Working it out...")
                    else -> {
                        val fair = 1.0 / (hand.opponents + 1)
                        val color = when { r.odds.equity >= fair * 1.3 -> Color(0xFF30A14E); r.odds.equity >= fair * 0.8 -> Color(0xFFB07800); else -> CardRed }
                        Text("Win ${pct(r.odds.win)}", fontSize = 34.sp, fontWeight = FontWeight.Bold, color = color)
                        Text("Tie ${pct(r.odds.tie)} · share of the pot ${pct(r.odds.equity)} · a fair share is ${pct(fair)}")
                        r.made?.let { Text("You have: $it", fontWeight = FontWeight.SemiBold) }
                        Text(if (r.odds.exact) "Counted exactly over every possible deal (${"%,d".format(r.odds.trials)})."
                            else "From ${"%,d".format(r.odds.trials)} random deals of the unseen cards, ${r.ms} ms.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                Text("On the glasses: press = photograph the cards (first your two, then the board), double press = show the odds, hold = new hand.",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun pct(x: Double) = "${(x * 100).roundToInt()}%"

private fun firstEmpty(h: PokerHand, after: Int = -1): Int {
    for (i in (after + 1)..6) if (h.slot(i) == null) return i
    for (i in 0..6) if (h.slot(i) == null) return i
    return after.coerceIn(0, 6)
}

@Composable
private fun CardSlot(card: Int?, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier.aspectRatio(0.7f).clip(RoundedCornerShape(6.dp))
            .background(if (card == null) Color.White.copy(alpha = 0.15f) else Color.White)
            .border(if (selected) 3.dp else 1.dp, if (selected) Color(0xFFFFD60A) else Color.White.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (card == null) Text("+", color = Color.White, fontSize = 22.sp)
        else Text(Cards.pretty(card), color = if (Cards.isRed(card)) CardRed else CardBlack, fontSize = 18.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    }
}

@Composable
private fun PickCard(card: Int, disabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val rank = Cards.RANKS[Cards.rank(card)].let { if (it == 'T') "10" else it.toString() }
    Box(
        modifier.aspectRatio(0.62f).clip(RoundedCornerShape(4.dp))
            .background(if (disabled) Color(0xFFE5E5EA) else Color.White)
            .border(1.dp, Color(0xFFC7C7CC), RoundedCornerShape(4.dp))
            .clickable(enabled = !disabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val color = if (disabled) Color(0xFFAEAEB2) else if (Cards.isRed(card)) CardRed else CardBlack
            Text(rank, color = color, fontSize = 12.sp, fontWeight = FontWeight.Bold, lineHeight = 12.sp)
            Text(Cards.SUIT_SYMBOLS[Cards.suit(card)], color = color, fontSize = 12.sp, lineHeight = 12.sp)
        }
    }
}
