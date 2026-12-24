package fi.nikosavola.wearforankidroid.phone

import fi.nikosavola.ankidroid.provider.CardPosition
import fi.nikosavola.ankidroid.provider.DeckSelector
import fi.nikosavola.ankidroid.provider.ProviderCard
import kotlin.math.abs
import uniffi.wearos_core.DeckScheduleConfig
import uniffi.wearos_core.Subdeck
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.WearosDueBatch

/** How many days past today the phone ships cards, so the watch can review offline for a week. */
internal const val POOL_HORIZON_DAYS = 7

/** Upper bound on the whole pool, so a dense collection can't overflow the batch Asset. */
internal const val MAX_POOL_CARDS = 400

/**
 * Most cards fetched from AnkiDroid's own queue for today. Each one costs a rendered card query
 * while the watch waits on its download timeout, so a huge backlog is shipped in part. Anki's
 * default limits (200 reviews and 20 new cards) fit.
 */
internal const val MAX_TODAY_QUEUE = 250

/** How far a card's stored retention can be from the one it was rounded from. */
private const val RETENTION_ROUNDING = 0.0051

/** Anki's `NewCardGatherPriority` for lowest position first. The default goes deck by deck. */
private const val GATHER_LOWEST_POSITION = 1

/**
 * The deck a pool is for and those below it, in Anki's deck order and with the options each one
 * follows. [presetDecks] lists every deck of the collection by the id of its options.
 */
internal data class PoolDecks(
  val rootId: Long,
  val names: Map<Long, String>,
  val configs: Map<Long, DeckScheduleConfig?>,
  val presetDecks: Map<Long, List<Long>>,
) {
  val selector: DeckSelector = DeckSelector(names.keys)
  val name: String = names.getValue(rootId)
  val config: DeckScheduleConfig? = configs[rootId]

  /** The subdeck [card] belongs to, null for the pool's own deck. */
  fun subdeckOf(card: ProviderCard): Long? = card.homeDeckId?.takeIf { it != rootId && it in names }

  fun configOf(card: ProviderCard): DeckScheduleConfig? = configs[subdeckOf(card) ?: rootId]

  /** Whether [card] is studied in these decks, and not in a filtered deck elsewhere. */
  fun studies(card: ProviderCard): Boolean = card.deckId?.let { it in names } ?: true

  fun subdecks(): List<Subdeck> =
    names.filterKeys { it != rootId }.map { (id, name) -> Subdeck(id, name, configs[id]) }

  /**
   * With each deck's own desired retention, which goes before the preset's. AnkiDroid doesn't
   * expose it, but the deck's reviewed [cards] carry it, rounded to two decimals.
   */
  fun withOwnRetention(cards: List<WearosCard>): PoolDecks {
    val stored =
      cards.groupBy({ it.deckId ?: rootId }, { it.state?.fsrsRetention }).mapValues { (_, values) ->
        values.filterNotNull().distinct().singleOrNull()
      }
    return copy(
      configs =
        configs.mapValues { (id, config) ->
          val own = stored[id]
          if (
            config == null ||
              own == null ||
              abs(own - config.desiredRetention) <= RETENTION_ROUNDING
          ) {
            config
          } else {
            config.copy(desiredRetention = own)
          }
        },
    )
  }

  /** [deckId] and the decks above it, all of whose daily limits its cards count against. */
  fun withParents(deckId: Long): List<Long> {
    val name = names.getValue(deckId)
    return names.filterValues { name == it || name.startsWith("$it::") }.keys.toList()
  }
}

/**
 * Whether a schedule fetch of [requested] cards that returned [fetched] holds AnkiDroid's whole
 * queue for today. Needs the deck's [dueToday] counts: an empty result is otherwise
 * indistinguishable from a failed query, and only a complete queue may stand in for the day.
 */
internal fun isCompleteQueue(fetched: Int, requested: Int, dueToday: List<Int>?): Boolean {
  if (dueToday == null) return false
  return fetched >= dueToday.sum() || fetched in 1 until requested
}

/**
 * The deck's real daily new-card limit. The provider only exposes the preset's `new.perDay`, not a
 * deck-level override, but AnkiDroid's count of new cards queued today already reflects it: when
 * more new cards are available than were queued, the limit is what was queued plus what was
 * introduced earlier today. Otherwise the limit is not binding and cannot be read off, so keep the
 * preset unless today shows more. A day that filled the review limit cannot be read either, because
 * new cards count against that too by default (`newCardsIgnoreReviewLimit` off).
 */
internal fun effectiveNewPerDay(
  presetNewPerDay: Int,
  newQueuedToday: Int?,
  introducedToday: Int?,
  newAvailable: Int,
  reviewLimitReached: Boolean = false,
): Int {
  if (newQueuedToday == null || introducedToday == null) return presetNewPerDay
  val today = newQueuedToday + introducedToday
  val binding = newAvailable > newQueuedToday && !reviewLimitReached
  return if (binding) today else maxOf(presetNewPerDay, today)
}

/**
 * The new cards Anki would show over the next [days] days, in the order it gathers them and within
 * the daily limit of each card's deck and the decks above it. [extra] cards are allowed on top.
 * [firstNew] lists the first new cards of some decks by position, which AnkiDroid has to render,
 * and [deckOf] tells the deck of one. A deck without options has an unknown limit and gives none.
 */
internal fun pickNewCards(
  decks: PoolDecks,
  days: Int,
  extra: Int,
  deckOf: (cardId: Long) -> Long?,
  firstNew: (deckIds: List<Long>, wanted: Int) -> List<CardPosition>,
): List<Long> {
  val room =
    decks.names.keys.associateWithTo(HashMap()) {
      decks.configs[it]?.let { config -> config.newPerDay * days + extra } ?: 0
    }
  val limiting = decks.names.keys.associateWith(decks::withParents)

  fun roomIn(deckId: Long) = limiting.getValue(deckId).minOf(room::getValue)

  fun take(deckId: Long, card: CardPosition): Long? {
    if (roomIn(deckId) <= 0) return null
    limiting.getValue(deckId).forEach { room[it] = room.getValue(it) - 1 }
    return card.cardId
  }
  if (decks.config?.newGatherPriority == GATHER_LOWEST_POSITION) {
    val taken = LinkedHashSet<Long>()
    var open = decks.names.keys.filter { roomIn(it) > 0 }
    while (open.isNotEmpty()) {
      val wanted = taken.size + room.getValue(decks.rootId)
      val found = firstNew(open, wanted)
      for (card in found.filter { it.cardId !in taken }) {
        deckOf(card.cardId)?.let { take(it, card) }?.let(taken::add)
      }
      // The others fill the place of a deck that has reached its own limit.
      val stillOpen = open.filter { roomIn(it) > 0 }
      if (found.size < wanted || stillOpen.size == open.size) break
      open = stillOpen
    }
    return taken.toList()
  }
  return decks.names.keys.flatMap { deckId ->
    val wanted = roomIn(deckId)
    if (wanted <= 0) return@flatMap emptyList()
    firstNew(listOf(deckId), wanted).mapNotNull { take(deckId, it) }
  }
}

/** Card ids for the pool beyond today's queue, by where they come from. */
internal class PoolCandidates(
  /** Shown today whatever the limits: intraday learning cards and extra new cards. */
  val today: List<Long>,
  /** Buried until tomorrow. */
  val buried: List<Long>,
  /** The most overdue of those over today's limit. */
  val heldBack: List<Long>,
  /** Due in the given number of days. */
  val upcoming: Map<Int, List<Long>>,
  /** In the order they are introduced. */
  val new: List<Long>,
)

/**
 * The candidates by the first day the watch may need them, nearest first, up to [limit]. So a dense
 * deck gets fewer days, each with all of its reviews and new cards.
 */
internal fun nearestFirst(
  candidates: PoolCandidates,
  config: DeckScheduleConfig?,
  limit: Int,
): List<Long> {
  fun dayByDay(ids: List<Long>, perDay: Int?) = ids.mapIndexed { index, id ->
    index / (perDay ?: 0).coerceAtLeast(1) + 1 to id
  }
  return buildList {
      candidates.today.mapTo(this) { 0 to it }
      candidates.buried.mapTo(this) { 1 to it }
      addAll(dayByDay(candidates.heldBack, config?.reviewsPerDay))
      candidates.upcoming.forEach { (day, ids) -> ids.mapTo(this) { day to it } }
      addAll(dayByDay(candidates.new, config?.newPerDay))
    }
    .sortedBy { (day, _) -> day }
    .map { (_, id) -> id }
    .distinct()
    .take(limit.coerceAtLeast(0))
}

/**
 * A copy of [batch] holding only the cards worth rendering rich bitmaps for: today's queue,
 * learning cards, a day's worth of the reviews due by tomorrow and of the pooled new cards.
 * Rendering is the expensive leg over Bluetooth, so a week of bitmaps up front would flood the Data
 * Layer for cards the watch won't reach for days.
 */
internal fun bitmapHorizonBatch(batch: WearosDueBatch, todayIndex: Long): WearosDueBatch {
  var newBudget = batch.scheduleConfig?.newPerDay ?: 0
  var reviewBudget = batch.scheduleConfig?.reviewsPerDay ?: Int.MAX_VALUE
  val cards =
    batch.cards.filter { card ->
      val dueDay = card.dueDay
      when {
        card.dueAtSecs != null || card.queuedDay != null -> true
        dueDay != null -> dueDay <= todayIndex + 1 && reviewBudget-- > 0
        else -> newBudget-- > 0
      }
    }
  return if (cards.size == batch.cards.size) batch else batch.copy(cards = cards)
}
