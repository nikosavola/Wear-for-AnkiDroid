package fi.nikosavola.wearforankidroid.phone

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import uniffi.wearos_core.DueSibling
import uniffi.wearos_core.dayIndex
import uniffi.wearos_core.defaultRolloverHour

/**
 * Drives [AnkiDroidBridge.fetchDuePool] against a fake AnkiDroid provider that answers the cards
 * search endpoint. Robolectric routes real ContentResolver queries to it, so the search selections,
 * the per-card fetch, and the fall-back to today's batch all run for real.
 */
@RunWith(RobolectricTestRunner::class)
class DuePoolProviderTest {
  private lateinit var context: Context
  private lateinit var ankiDroid: FakeAnkiDroid

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    ankiDroid =
      Robolectric.setupContentProvider(FakeAnkiDroid::class.java, "com.ichi2.anki.flashcards")
    ankiDroid.today = COLLECTION_DAY
    ankiDroid.decks = listOf(FakeDeck(DECK_ID, "Japani", options()))
    ankiDroid.cards = listOf(TODAY)
    ankiDroid.queue = listOf(FakeQueued(TODAY.id))
  }

  private fun options(newPerDay: Int = 2, id: Long = 1, rest: String = "") =
    """{"id":$id,"new":{"delays":[1.0,10.0],"ints":[1,4],"perDay":$newPerDay},"rev":{},"lapse":{}$rest}"""

  private fun counts(counts: String, newPerDay: Int = 2) {
    ankiDroid.decks = listOf(FakeDeck(DECK_ID, "Japani", options(newPerDay), counts))
  }

  private fun due(id: Long, inDays: Long, deckId: Long = DECK_ID) =
    FakeCard(id, due = COLLECTION_DAY + inDays, deckId = deckId)

  private fun new(id: Long, position: Long, deckId: Long = DECK_ID) =
    FakeCard(id, queue = 0, type = 0, due = position, interval = 0, deckId = deckId)

  private fun pool() = checkNotNull(bridge().fetchDuePool(DeckId(DECK_ID), todayLimit = 20))

  private fun bridge() =
    AnkiDroidBridge(
      context,
      clock = { FIXED_NOW_MS },
      timeZone = TimeZone.getTimeZone("UTC"),
    )

  private fun todayIndex(): Long = dayIndex(FIXED_NOW_MS, 0, defaultRolloverHour())

  @Test
  fun `upcoming cards carry the day they are due`() {
    ankiDroid.cards += listOf(due(31L, inDays = 1), due(33L, inDays = 3), due(39L, inDays = 9))

    val cards = pool().cards.associateBy { it.id }

    assertEquals(todayIndex() + 1, cards.getValue(31L).dueDay)
    assertEquals(todayIndex() + 3, cards.getValue(33L).dueDay)
    assertEquals(todayIndex() + 3, cards.getValue(33L).state?.dueDay)
    assertNull(cards.getValue(31L).dueAtSecs)
    assertNull("past the week", cards[39L])
    assertTrue("pool cards carry no interval labels", cards.getValue(31L).nextReviewTimes.isEmpty())
    assertEquals(4, cards.getValue(31L).buttonCount)
  }

  @Test
  fun `type-in answers show the expected answer on the back, like AnkiDroid`() {
    ankiDroid.cards =
      listOf(
        TODAY.copy(
          front = "Capital of France?<br>[[type:Back]]",
          back = "Capital of France?<hr id=answer>[[type:Back]]",
        ),
      )
    ankiDroid.noteFields = 7L to "Capital of France?\u001f<b>Paris</b>"
    ankiDroid.fieldNames = "Front\u001fBack"

    val card = pool().cards.single()

    assertEquals("Capital of France?<br>", card.front)
    assertEquals("Capital of France?<hr id=answer><code id=typeans>Paris</code>", card.back)
  }

  @Test
  fun `type-in cloze answers narrow to the card's own deletion`() {
    ankiDroid.cards =
      listOf(
        TODAY.copy(
          front = "{{c1::[...]}} [[type:cloze:Text]]",
          back = "Paris<hr id=answer>[[type:cloze:Text]]",
        ),
      )
    ankiDroid.noteFields = 7L to "{{c1::Paris}} is in {{c2::France}}\u001f"
    ankiDroid.fieldNames = "Text\u001fBack Extra"

    val card = pool().cards.single()

    assertEquals("Paris<hr id=answer><code id=typeans>Paris</code>", card.back)
  }

  @Test
  fun `the note type's class rules are written inline, night mode first`() {
    ankiDroid.cards =
      listOf(
        TODAY.copy(
          front = "<span class=\"cloze\">[...]</span> is in France",
          back = "<span class=\"cloze\">Paris</span> is in France",
        ),
      )
    ankiDroid.noteTypeCss =
      ".cloze { font-weight: bold; color: blue } .nightMode .cloze { color: lightblue }"

    val card = pool().cards.single()

    assertEquals(
      "<span class=\"cloze\" style=\"color:#add8e6\"><b>[...]</b></span> is in France",
      card.front,
    )
  }

  @Test
  fun `an unknown type-in field just drops the placeholder`() {
    ankiDroid.cards =
      listOf(TODAY.copy(front = "Q [[type:Missing]]", back = "Q<hr id=answer>[[type:Missing]]"))

    val card = pool().cards.single()

    assertEquals("Q ", card.front)
    assertEquals("Q<hr id=answer>", card.back)
  }

  @Test
  fun `a placeholder on the answer alone goes too`() {
    ankiDroid.cards = listOf(TODAY.copy(front = "Q", back = "Q<hr id=answer>[[type:Back]]"))

    assertEquals("Q<hr id=answer>", pool().cards.single().back)
  }

  @Test
  fun `elapsed days count Anki day rollovers, not wall-clock time`() {
    // A minute before the rollover 19 Anki days ago: barely 18 days of wall clock, 19 for Anki.
    val todayStartSecs = todayIndex() * 86_400L + defaultRolloverHour() * 3_600L
    val lastReview = todayStartSecs - 18 * 86_400L - 60L
    ankiDroid.cards += due(31L, inDays = 1).copy(lastReviewSecs = lastReview)

    val card = pool().cards.single { it.id == 31L }

    assertEquals(19.0, card.state!!.elapsedDays, 0.0)
  }

  @Test
  fun `intraday learning cards carry their due time`() {
    ankiDroid.cards += FakeCard(21L, queue = 1, type = 1, due = 1_700_000_600L)

    val card = pool().cards.single { it.id == 21L }

    assertEquals(1_700_000_600L, card.dueAtSecs)
    assertNull(card.dueDay)
    assertEquals(1, card.state?.queue)
  }

  @Test
  fun `new cards are ordered by their scheduler position`() {
    ankiDroid.cards += listOf(new(41L, position = 5), new(42L, position = 1))

    val pool = pool()
    val newIds = pool.cards.filter { it.newPosition != null }.map { it.id }

    assertEquals(listOf(42L, 41L), newIds)
    assertEquals("today's card still leads the pool", TODAY.id, pool.cards.first().id)
  }

  @Test
  fun `only the cards the pool ships are rendered`() {
    ankiDroid.cards += (100L until 600L).map { new(it, position = it) }
    ankiDroid.cards += (1000L until 1500L).map { due(it, inDays = 200) }

    val shipped = pool().cards.map { it.id }.filter { it in 100L until 600L }

    assertEquals("2 a day for the week", (100L until 114L).toList(), shipped)
    assertTrue("rendered ${ankiDroid.renderedRows}", ankiDroid.renderedRows < 100)
  }

  @Test
  fun `a deck with no new cards per day ships none`() {
    ankiDroid.decks = listOf(FakeDeck(DECK_ID, "Japani", options(newPerDay = 0)))
    ankiDroid.cards += new(100L, position = 1)

    assertTrue(pool().cards.none { it.id == 100L })
  }

  @Test
  fun `a provider without the cards endpoint returns today's batch only`() {
    ankiDroid.exposeCardsEndpoint = false

    val pool = pool()

    assertEquals(listOf(TODAY.id), pool.cards.map { it.id })
  }

  @Test
  fun `the whole of today's queue is fetched and marked complete when the deck counts cover it`() {
    counts("[0,1,0]")

    val pool = pool()

    assertEquals(20, ankiDroid.scheduleLimit)
    assertEquals(todayIndex(), pool.queueDay)
    assertEquals(todayIndex(), pool.cards.first { it.id == TODAY.id }.queuedDay)
  }

  @Test
  fun `a big day asks AnkiDroid for all of it, up to the cap`() {
    counts("[2,150,30]")
    assertEquals(
      182,
      run {
        pool()
        ankiDroid.scheduleLimit
      },
    )

    counts("[0,900,30]")
    pool()
    assertEquals(MAX_TODAY_QUEUE, ankiDroid.scheduleLimit)
  }

  @Test
  fun `without deck counts today's cards are marked but the day is not claimed complete`() {
    val pool = pool()

    assertEquals(20, ankiDroid.scheduleLimit)
    assertNull(pool.queueDay)
    assertEquals(todayIndex(), pool.cards.first { it.id == TODAY.id }.queuedDay)
  }

  @Test
  fun `a deck-level new limit is read off today's queue for later days`() {
    // The preset says none, yet AnkiDroid queued 3 of the 10 available new cards today.
    counts("[0,1,3]", newPerDay = 0)
    ankiDroid.cards += (100L until 110L).map { new(it, position = it) }

    val pool = pool()

    assertEquals(3, pool.scheduleConfig?.newPerDay)
    assertEquals(10, pool.cards.count { it.id >= 100L })
  }

  @Test
  fun `the most overdue cards over today's limit are shipped`() {
    ankiDroid.decks =
      listOf(
        FakeDeck(DECK_ID, "Japani", options().replace(""""rev":{}""", """"rev":{"perDay":1}""")),
      )
    ankiDroid.cards += (0L until 20L).map { due(100L + it, inDays = -it) }
    ankiDroid.cards += due(31L, inDays = 2)

    val cards = pool().cards

    val heldBack = cards.map { it.id }.filter { it >= 100L }.toSet()
    assertEquals("one a day for the week, and today's", (112L..119L).toSet(), heldBack)
    assertEquals(todayIndex() - 19, cards.single { it.id == 119L }.dueDay)
    assertTrue("nearest day first", cards.indexOfFirst { it.id == 31L } < cards.size - 1)
  }

  @Test
  fun `buried cards come back with the queue they return to`() {
    ankiDroid.cards += due(51L, inDays = 0).copy(queue = -3)
    ankiDroid.cards += new(52L, position = 9).copy(queue = -2)
    ankiDroid.cards += due(53L, inDays = 0).copy(type = 1, due = 1_790_000_000L, queue = -2)

    val cards = pool().cards.associateBy { it.id }

    assertEquals(2, cards.getValue(51L).state?.queue)
    assertEquals(todayIndex(), cards.getValue(51L).dueDay)
    assertEquals(0, cards.getValue(52L).state?.queue)
    assertEquals(9L, cards.getValue(52L).newPosition)
    assertEquals(1_790_000_000L, cards.getValue(53L).dueAtSecs)
    assertEquals(
      mapOf(
        TODAY.id to null,
        51L to todayIndex() + 1,
        52L to todayIndex() + 1,
        53L to todayIndex() + 1,
      ),
      cards.mapValues { it.value.buriedUntilDay },
    )
  }

  @Test
  fun `suspended cards and those in a filtered deck stay out`() {
    ankiDroid.cards += due(51L, inDays = 1).copy(queue = -1)
    ankiDroid.cards += due(52L, inDays = 1).copy(deckId = 99L, originalDeckId = DECK_ID)

    assertEquals(listOf(TODAY.id), pool().cards.map { it.id })
  }

  @Test
  fun `subdeck cards follow their own options and limits`() {
    ankiDroid.decks =
      listOf(
        FakeDeck(DECK_ID, "Japani", options(newPerDay = 3)),
        FakeDeck(SUBDECK_ID, "Japani::Kanji", options(newPerDay = 1, id = 2)),
        FakeDeck(77L, "Japanese", options(newPerDay = 9, id = 3)),
      )
    ankiDroid.cards += (100L until 140L).map { new(it, position = it) }
    ankiDroid.cards += (200L until 240L).map { new(it, position = it, deckId = SUBDECK_ID) }
    ankiDroid.cards += due(31L, inDays = 1, deckId = SUBDECK_ID)

    val pool = pool()

    assertEquals(listOf("Japani::Kanji"), pool.subdecks.map { it.name })
    assertEquals(1, pool.subdecks.single().scheduleConfig?.newPerDay)
    assertEquals(SUBDECK_ID, pool.cards.single { it.id == 31L }.deckId)
    assertNull(pool.cards.single { it.id == TODAY.id }.deckId)
    // Anki gathers the parent's own cards first, and they use up its limit of 3 a day.
    assertEquals(21, pool.cards.count { it.id in 100L until 140L })
    assertEquals(0, pool.cards.count { it.id in 200L until 240L })
  }

  @Test
  fun `most of the cards reviewed lately having a memory state means FSRS`() {
    assertEquals(false, pool().scheduleConfig?.fsrsEnabled())

    // Imported with their progress into a collection without FSRS.
    val imported = (900L..910L).map { due(it, inDays = 50, deckId = 77L).copy(stability = 12.0) }
    ankiDroid.cards += imported
    assertEquals(false, pool().scheduleConfig?.fsrsEnabled())

    ankiDroid.cards = listOf(TODAY.copy(stability = 3.0)) + due(31L, inDays = 1)
    assertEquals(true, pool().scheduleConfig?.fsrsEnabled())
    assertEquals("for older watch apps", true, pool().scheduleConfig?.fsrsCardsInDeck)
  }

  @Test
  fun `the days of cards outside the pool are counted per preset`() {
    val burying = options(id = 5, rest = "").replace(""""rev":{}""", """"rev":{"bury":true}""")
    ankiDroid.decks =
      listOf(
        FakeDeck(DECK_ID, "Japani", burying),
        FakeDeck(77L, "Other deck, same options", burying),
        FakeDeck(78L, "Other options", options(id = 6)),
      )
    ankiDroid.cards +=
      listOf(
        due(31L, inDays = 3),
        due(61L, inDays = 20),
        due(62L, inDays = 20, deckId = 77L),
        due(63L, inDays = FORECAST_DAYS - 1L).copy(queue = -1),
        due(64L, inDays = FORECAST_DAYS.toLong()),
        new(65L, position = COLLECTION_DAY + 40, deckId = 77L),
        due(66L, inDays = 20, deckId = 78L),
        due(67L, inDays = 30).copy(noteId = TODAY.noteId, ord = 1),
      )

    val pool = pool()

    val counts = pool.dueCounts.single()
    assertEquals(5L, counts.configId)
    assertEquals(todayIndex(), counts.firstDay)
    val days = counts.counts.withIndex().filter { it.value > 0 }.associate { it.index to it.value }
    assertEquals(mapOf(20 to 2, 40 to 1, FORECAST_DAYS - 1 to 1), days)
    assertEquals(listOf(DueSibling(5L, TODAY.noteId, todayIndex() + 30)), pool.dueSiblings)
  }

  @Test
  fun `extra new cards join today's queue`() {
    ankiDroid.cards += (100L until 140L).map { new(it, position = it) }

    val batch = checkNotNull(bridge().fetchNewCards(DeckId(DECK_ID), limit = 5))

    val queued = batch.cards.filter { it.queuedDay == todayIndex() }.map { it.id }
    assertEquals(listOf(TODAY.id) + (100L until 105L), queued)
    assertTrue("labels are worked out", batch.cards.last().nextReviewTimes.isEmpty())
  }

  @Test
  fun `cards that come without an id stay apart`() {
    ankiDroid.exposeCardsEndpoint = false
    ankiDroid.exposeCardIds = false
    ankiDroid.cards =
      listOf(TODAY, TODAY.copy(id = 12L, noteId = 1002L), TODAY.copy(id = 13L, ord = 1))
    ankiDroid.queue = ankiDroid.cards.map { FakeQueued(it.id) }

    val ids = pool().cards.map { it.id }

    assertEquals("ids $ids", 3, ids.toSet().size)
    assertEquals("the same at the next sync", ids, pool().cards.map { it.id })
    assertTrue("never a real card's id", ids.all { it < 0 })
  }

  @Test
  fun `a deck that couldn't be read gives nothing to send`() {
    ankiDroid.answersSchedule = false
    assertNull("no answer about today's queue", bridge().fetchDuePool(DeckId(DECK_ID), 20))

    ankiDroid.answersSchedule = true
    ankiDroid.decks = emptyList()
    assertNull("an empty deck list", bridge().fetchDeckList())
    assertNull("a deck missing from the list", bridge().fetchDuePool(DeckId(DECK_ID), 20))
  }

  @Test
  fun `a deck with nothing due still replaces the watch's cards`() {
    ankiDroid.queue = emptyList()
    ankiDroid.cards = emptyList()
    assertTrue(pool().cards.isEmpty())
  }

  @Test
  fun `the pool records the rollover hour and fetch time`() {
    val pool = pool()

    assertEquals(defaultRolloverHour(), pool.rolloverHour)
    assertEquals(FIXED_NOW_MS, pool.fetchedAtMs)
  }

  private companion object {
    const val DECK_ID = 42L
    const val SUBDECK_ID = 43L
    const val COLLECTION_DAY = 1000L
    val TODAY = FakeCard(11L, noteId = 1001L, due = COLLECTION_DAY, lastReviewSecs = 1_790_000_000L)

    /** 2026-10-07T00:00:00Z; a fixed instant so the day numbers are deterministic. */
    const val FIXED_NOW_MS = 1_791_331_200_000L
  }
}
