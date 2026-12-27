package fi.nikosavola.wearforankidroid.wear

/** What the long-press menu is open for: one deck row, or a folder (with its pooled deck ids). */
internal sealed interface RowMenuTarget {
  data class Deck(val id: Long, val name: String) : RowMenuTarget

  data class Folder(val name: String, val deckIds: List<Long>) : RowMenuTarget

  /** Picking how many new cards of the deck [id] to fetch. */
  data class NewCards(val id: Long) : RowMenuTarget
}

/** A choice in a [DeckRowMenu], which closes before [run]. */
internal class MenuAction(
  val label: String,
  val destructive: Boolean = false,
  val run: () -> Unit,
)
