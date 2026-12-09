package xyz.halo.sudoku.poker

/**
 * Which cards in a photo are yours and which are on the table.
 *
 * The detector only says which cards are there. Where they are says whose they are:
 * your hole cards are held close to the camera, so their corner symbols come out much
 * bigger and lower in the frame than the board's, which lie further away in a row of
 * similar size. When that isn't clear-cut the answer says so instead of guessing.
 */
object CardRoles {
    data class Split(val hole: List<SeenCard>, val board: List<SeenCard>, val sure: Boolean, val why: String)

    /** How much bigger your cards' corners must be than the board's to tell them apart. */
    const val NEARER = 1.25

    fun split(seen: List<SeenCard>, holeKnown: Boolean, photoHeight: Double): Split {
        if (seen.isEmpty()) return Split(emptyList(), emptyList(), true, "no cards")
        if (holeKnown) return Split(emptyList(), seen.sortedBy { it.x }, true, "your cards are already known: these go on the board")
        if (seen.size <= 2) return Split(seen.sortedBy { it.x }, emptyList(), true, "two cards: your hand")

        // Nearness: corner size, plus a little for being lower in the frame.
        fun near(c: SeenCard) = c.h * (1 + 0.3 * (c.y / photoHeight))
        val byNear = seen.sortedByDescending(::near)
        val mine = byNear.take(2)
        val rest = byNear.drop(2)
        val restSize = rest.map { it.h }.sorted()[rest.size / 2]
        val ratio = mine.minOf { it.h } / restSize
        return if (ratio >= NEARER && rest.size <= 5) {
            Split(mine.sortedBy { it.x }, rest.sortedBy { it.x }, true,
                "the two nearest cards (corners %.1f× bigger) are your hand".format(ratio))
        } else {
            // Can't tell: everything is about the same size. Most likely all on the table.
            Split(emptyList(), seen.sortedBy { it.x }.take(5), false,
                "all cards look about the same distance away: put on the board; photograph your own two separately")
        }
    }
}
