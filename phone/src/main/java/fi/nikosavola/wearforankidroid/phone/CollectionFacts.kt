package fi.nikosavola.wearforankidroid.phone

import fi.nikosavola.ankidroid.provider.AnkiDroidProvider
import fi.nikosavola.ankidroid.provider.DeckSelector
import java.util.concurrent.ConcurrentHashMap

/** Anki's load balancer looks 99 days ahead, also on the last day the pool is good for. */
internal const val FORECAST_DAYS = 99 + POOL_HORIZON_DAYS

/** Reading a card's `due` makes AnkiDroid render it, so only this many suspended ones are read. */
private const val MAX_SUSPENDED = 200

/** Further off than any card can be due, in days. */
private const val MAX_DUE_DAYS = 40_000L

/**
 * What the whole collection tells about scheduling. AnkiDroid exposes none of it directly, so it is
 * worked out from card searches, all of them id-only because AnkiDroid renders every card of any
 * other search. Good for one sync, since an answer moves a card to another day.
 */
internal class CollectionFacts(private val provider: AnkiDroidProvider, val readAtMs: Long) {
  private val forecasts = ConcurrentHashMap<Long, Map<Long, Int>>()

  /**
   * Whether FSRS is on. Anki then keeps a memory state with every card it schedules. Without it a
   * few can still have one, such as cards imported with their progress, so most of the cards
   * decide, and those reviewed lately before the others. Null when there are none to tell by.
   */
  val usesFsrs: Boolean? by lazy {
    mostHaveMemoryState("rated:30") ?: mostHaveMemoryState("-is:new")
  }

  private fun mostHaveMemoryState(search: String): Boolean? {
    val cards = provider.countCards(search)?.takeIf { it > 0 } ?: return null
    // The negation of prop:s>0 finds nothing, as Anki compares a missing state with null.
    return provider.countCards("$search prop:s>0")?.let { it * 2 > cards }
  }

  /**
   * The collection's age in days, which the `due` of a review counts in. Null when it has no
   * reviews yet to tell it by.
   */
  val collectionDay: Long? by lazy {
    // Learning cards with a due time only ever match a day up to today.
    val sample = firstOf("prop:due>=1") ?: firstOf("prop:due<=0 -is:learn")
    sample?.let { card ->
      provider.searchCardPositions("cid:$card").singleOrNull()?.let { it.position - dueIn(card) }
    }
  }

  private fun firstOf(search: String): Long? =
    provider.searchCardIds("$search -deck:filtered")?.firstOrNull()

  private fun dueIn(cardId: Long): Long {
    var tooEarly = -MAX_DUE_DAYS
    var day = MAX_DUE_DAYS
    while (day - tooEarly > 1) {
      val middle = Math.floorDiv(tooEarly + day, 2L)
      if (provider.countCards("cid:$cardId prop:due<=$middle") == 1) {
        day = middle
      } else {
        tooEarly = middle
      }
    }
    return day
  }

  /**
   * The cards that Anki's load balancer counts for the options [presetId], used by [deckIds], with
   * the days until each is due.
   */
  fun forecast(presetId: Long, deckIds: List<Long>): Map<Long, Int> =
    forecasts.getOrPut(presetId) {
      val decks = DeckSelector(deckIds)
      buildMap {
        val days = 0..<FORECAST_DAYS
        spread(days, dueWithin(days, decks), decks, this)
        putAll(suspended(decks).filterValues { it in days })
      }
    }

  /** The balancer counts suspended reviews too, which `prop:due` leaves out. */
  private fun suspended(decks: DeckSelector): Map<Long, Int> {
    val today = collectionDay ?: return emptyMap()
    val cards =
      provider.searchCardIds(decks.scope("is:suspended is:review -deck:filtered")).orEmpty()
    if (cards.size !in 1..MAX_SUSPENDED) return emptyMap()
    return provider.searchCardPositions("cid:${cards.joinToString(",")}").associate {
      it.cardId to (it.position - today).coerceIn(-1L, FORECAST_DAYS.toLong()).toInt()
    }
  }

  /** Splits [days] until each of [cards] has its day. Empty stretches cost no search. */
  private fun spread(
    days: IntRange,
    cards: Set<Long>,
    decks: DeckSelector,
    into: MutableMap<Long, Int>,
  ) {
    if (cards.isEmpty()) return
    if (days.first == days.last) {
      cards.associateWithTo(into) { days.first }
      return
    }
    val middle = (days.first + days.last) / 2
    val early = dueWithin(days.first..middle, decks)
    spread(days.first..middle, early, decks, into)
    spread(middle + 1..days.last, cards - early, decks, into)
  }

  private fun dueWithin(days: IntRange, decks: DeckSelector): Set<Long> {
    val reviews = "(prop:due>=${days.first} prop:due<=${days.last} -(is:learn prop:due=0))"
    // The balancer reads the due column of any card, and for a new card that is its position.
    val counted =
      collectionDay?.let {
        "($reviews or (prop:pos>=${it + days.first} prop:pos<=${it + days.last}))"
      } ?: reviews
    return provider.searchCardIds(decks.scope("$counted -deck:filtered")).orEmpty().toSet()
  }
}
