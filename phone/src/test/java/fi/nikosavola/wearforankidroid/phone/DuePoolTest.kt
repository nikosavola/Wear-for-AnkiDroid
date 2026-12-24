package fi.nikosavola.wearforankidroid.phone

import fi.nikosavola.ankidroid.provider.CardPosition
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.wearos_core.CardScheduleState
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.parseDeckScheduleConfig

/** Pure ordering/capping rules of the multi-day pool, with no provider involved. */
class DuePoolTest {
  private fun card(
    id: Long,
    dueDay: Long? = null,
    dueAtSecs: Long? = null,
    labels: List<String> = emptyList(),
  ) =
    WearosCard(
      id = id,
      noteId = id,
      ord = 0,
      front = "front $id",
      back = "back $id",
      buttonCount = 4,
      nextReviewTimes = labels,
      dueDay = dueDay,
      dueAtSecs = dueAtSecs,
    )

  private fun config(perDay: Int, reviews: Int = 200, gather: Int = 0) =
    parseDeckScheduleConfig(
      """{"new":{"perDay":$perDay},"rev":{"perDay":$reviews},"newGatherPriority":$gather}""",
    )

  private fun decks(vararg perDay: Pair<String, Int>, gather: Int = 0): PoolDecks {
    val ids = perDay.indices.map { it + 1L }
    return PoolDecks(
      rootId = 1L,
      names = ids.zip(perDay.map { it.first }).toMap(),
      configs = ids.zip(perDay.map { config(it.second, gather = gather) }).toMap(),
      presetDecks = emptyMap(),
    )
  }

  /** The most cards asked for at once, since AnkiDroid renders each of them. */
  private var mostAsked = 0

  /** Ten new cards per deck, at positions that interleave: 100, 200, 101, 201 and so on. */
  private fun firstNew(deckIds: List<Long>, wanted: Int): List<CardPosition> {
    mostAsked = maxOf(mostAsked, wanted)
    return deckIds
      .flatMap { deckId ->
        (0L until 10L).map { CardPosition(deckId * 100 + it, it * 10 + deckId) }
      }
      .sortedBy { it.position }
      .take(wanted)
  }

  private fun pickNew(decks: PoolDecks, days: Int) =
    pickNewCards(decks, days, extra = 0, deckOf = { it / 100 }, ::firstNew)

  @Test
  fun `a day of the pool has its reviews, its held back cards and its new cards`() {
    val candidates =
      PoolCandidates(
        today = listOf(2),
        buried = listOf(3),
        heldBack = listOf(10, 11, 12),
        upcoming = mapOf(1 to listOf(20), 2 to listOf(21, 2)),
        new = listOf(30, 31, 32),
      )

    val order = nearestFirst(candidates, config(perDay = 1, reviews = 2), limit = 9)

    assertEquals(listOf<Long>(2, 3, 10, 11, 20, 30, 12, 21, 31), order)
  }

  @Test
  fun `new cards come deck by deck within every limit above them`() {
    val decks = decks("A" to 5, "A::B" to 2, "A::B::C" to 9, "A::D" to 9)

    // A's own ten cards leave none of its limit of 10. B and C share B's.
    assertEquals(
      (100L until 110L).toList(),
      pickNew(decks, days = 2),
    )
    val roomier = decks("A" to 10, "A::B" to 3, "A::B::C" to 9, "A::D" to 9)
    assertEquals(
      (100L until 110L) + (200L until 206L) + (400L until 404L),
      pickNew(roomier, days = 2),
    )
  }

  @Test
  fun `new cards gathered by position interleave the decks`() {
    val decks = decks("A" to 3, "A::B" to 1, gather = 1)

    assertEquals(
      listOf<Long>(100, 200, 101),
      pickNew(decks, days = 1),
    )
  }

  @Test
  fun `gathering by position asks for no more cards than the day takes`() {
    val decks = decks("A" to 6, "A::B" to 2, "A::C" to 2, "A::D" to 6, gather = 1)

    // B and C are full after two each, and A and D fill the rest.
    assertEquals(listOf<Long>(100, 200, 300, 400, 101, 201), pickNew(decks, days = 1))
    assertEquals(6, mostAsked)
    val tighter = decks("A" to 6, "A::B" to 1, "A::C" to 0, "A::D" to 6, gather = 1)
    assertEquals(listOf<Long>(100, 200, 400, 101, 401, 102), pickNew(tighter, days = 1))
    assertEquals(6, mostAsked)
  }

  @Test(timeout = 10_000)
  fun `new cards whose deck can't be told are left out`() {
    val decks = decks("A" to 3, "A::B" to 3, gather = 1)

    assertEquals(
      emptyList<Long>(),
      pickNewCards(decks, days = 1, extra = 0, deckOf = { null }, ::firstNew),
    )
  }

  @Test
  fun `a deck's own retention shows on its reviewed cards`() {
    val decks = decks("A" to 5, "A::B" to 5, "A::C" to 5)

    fun reviewed(id: Long, deckId: Long?, retention: Double) =
      card(id)
        .copy(
          deckId = deckId,
          state =
            CardScheduleState(
              queue = 2,
              cardType = 2,
              intervalDays = 10.0,
              learningStep = -1,
              stability = 10.0,
              easeFactor = 0.0,
              difficulty = 5.0,
              elapsedDays = 10.0,
              fsrsRetention = retention,
            ),
        )

    val own =
      decks.withOwnRetention(
        listOf(
          reviewed(1, null, 0.9),
          reviewed(2, 2, 0.8),
          reviewed(3, 2, 0.8),
          reviewed(4, 3, 0.8),
          reviewed(5, 3, 0.85),
        ),
      )

    assertEquals(listOf(0.9, 0.8, 0.9), own.configs.values.map { it?.desiredRetention })
  }

  @Test
  fun `bitmap rendering keeps today and the next day only`() {
    val batch =
      WearosDueBatch(
        deckId = 1,
        deckName = "deck",
        cards =
          listOf(
            card(1).copy(queuedDay = 100),
            card(2, dueAtSecs = 600),
            card(3, dueDay = 100),
            card(4, dueDay = 101),
            card(5, dueDay = 102),
          ),
      )
    val kept = bitmapHorizonBatch(batch, todayIndex = 100)
    assertEquals(listOf(1L, 2L, 3L, 4L), kept.cards.map { it.id })
  }

  @Test
  fun `bitmap rendering takes only one day of pooled new cards`() {
    val config = parseDeckScheduleConfig("""{"new":{"perDay":2}}""")
    val batch =
      WearosDueBatch(
        deckId = 1,
        deckName = "deck",
        cards = (1L..5L).map { card(it) },
        scheduleConfig = config,
      )
    val kept = bitmapHorizonBatch(batch, todayIndex = 100)
    assertEquals(listOf(1L, 2L), kept.cards.map { it.id })
  }

  @Test
  fun `a queue is complete only when the counts vouch for it`() {
    assertEquals(true, isCompleteQueue(fetched = 5, requested = 20, dueToday = listOf(1, 2, 2)))
    assertEquals(true, isCompleteQueue(fetched = 0, requested = 20, dueToday = listOf(0, 0, 0)))
    assertEquals(true, isCompleteQueue(fetched = 7, requested = 20, dueToday = listOf(0, 9, 0)))
    assertEquals(false, isCompleteQueue(fetched = 0, requested = 20, dueToday = listOf(0, 9, 0)))
    assertEquals(
      false,
      isCompleteQueue(fetched = 200, requested = 200, dueToday = listOf(0, 900, 0)),
    )
    assertEquals(false, isCompleteQueue(fetched = 5, requested = 20, dueToday = null))
  }

  @Test
  fun `the effective new limit comes from today's queue only when it binds`() {
    assertEquals(
      8,
      effectiveNewPerDay(0, newQueuedToday = 5, introducedToday = 3, newAvailable = 50),
    )
    assertEquals(
      20,
      effectiveNewPerDay(20, newQueuedToday = 2, introducedToday = 0, newAvailable = 2),
    )
    assertEquals(
      20,
      effectiveNewPerDay(20, newQueuedToday = null, introducedToday = 3, newAvailable = 9),
    )
    assertEquals(
      "a full review day says nothing about the new limit",
      20,
      effectiveNewPerDay(
        20,
        newQueuedToday = 0,
        introducedToday = 0,
        newAvailable = 50,
        reviewLimitReached = true,
      ),
    )
  }
}
