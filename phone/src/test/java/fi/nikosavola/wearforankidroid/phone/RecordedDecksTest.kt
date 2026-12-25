package fi.nikosavola.wearforankidroid.phone

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import uniffi.wearos_core.CardScheduleState
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.dayIndex
import uniffi.wearos_core.serializeDueBatch

/**
 * Syncs the decks that `scripts/anki-oracle.py` recorded from the real Anki, and checks that the
 * watch gets every card Anki showed over the following week, with the state Anki had.
 *
 * With `ORACLE_BATCHES` set to a folder, the batches are saved there for the core's oracle test,
 * which then replays the week on what the phone sent. `ANKI_ORACLE` names another recording.
 */
@RunWith(RobolectricTestRunner::class)
class RecordedDecksTest {
  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val recording = JSONObject(File(System.getenv("ANKI_ORACLE") ?: FIXTURE).readText())
  private val differences = sortedMapOf<String, MutableList<String>>()

  @Test
  fun `recorded decks reach the watch as Anki had them`() {
    val decks = recording.getJSONArray("scenarios").objects()
    decks.forEach(::sync)

    val summary = differences.map { (what, cases) -> "$what: ${cases.size}, first: ${cases[0]}" }
    assertEquals("${decks.size} decks", "", summary.joinToString("\n"))
  }

  @Test
  fun `a load balancer the labels showed to be off stays off when they don't tell`() {
    val deck =
      recording.getJSONArray("scenarios").objects().first {
        forgetCollection()
        !it.getBoolean("load_balancer") && pool(it).dueCounts.isEmpty()
      }

    assertTrue("remembered", pool(deck, labels = UNREADABLE).dueCounts.isEmpty())
    forgetCollection()
    assertTrue("on by default", pool(deck, labels = UNREADABLE).dueCounts.isNotEmpty())
  }

  private fun forgetCollection() {
    context.getSharedPreferences("seen_settings", Context.MODE_PRIVATE).edit().clear().commit()
  }

  private fun dayOf(deck: JSONObject): Long =
    dayIndex(
      deck.getLong("synced_at") * 1000,
      recording.getInt("tz_offset"),
      deck.getInt("rollover"),
    )

  private fun pool(deck: JSONObject, labels: String? = null): WearosDueBatch {
    ankiDroidWith(deck, dayOf(deck), labels)
    val zone = TimeZone.getTimeZone("GMT+${recording.getInt("tz_offset") / 3600}")
    val bridge = AnkiDroidBridge(context, { deck.getLong("synced_at") * 1000 }, zone)
    val deckId = DeckId(deck.decks()[0].getLong("id"))
    return checkNotNull(bridge.fetchDuePool(deckId, todayLimit = 20))
  }

  private fun sync(deck: JSONObject) {
    forgetCollection()
    val today = dayOf(deck)
    val batch = pool(deck)

    val name = "deck ${deck.getInt("seed")}"
    check("queue day", today, batch.queueDay, name)
    checkCards(deck, batch, name)
    // Nothing tells the collection's age before it has its first review.
    val cards = deck.getJSONArray("cards").objects() + deck.getJSONArray("later").objects()
    if (cards.any { it.getInt("queue") >= 2 }) {
      check("first day", deck.getLong("first_day"), batch.firstDay, name)
      checkForecast(deck, batch, name)
    }
    System.getenv("ORACLE_BATCHES")?.let { folder ->
      File(folder, "${deck.getInt("seed")}.batch").writeBytes(serializeDueBatch(batch))
    }
  }

  private fun <T> check(what: String, expected: T, actual: T, where: String) {
    if (expected != actual) {
      differences.getOrPut(what) { mutableListOf() } += "$where: $actual, Anki $expected"
    }
  }

  private fun checkCards(deck: JSONObject, batch: WearosDueBatch, name: String) {
    val recorded = deck.getJSONArray("cards").objects().associateBy { it.getLong("id") }
    val shipped = batch.cards.associateBy { it.id }
    check("cards", emptySet<Long>(), shipped.keys - recorded.keys, name)
    val shown = deck.getJSONArray("sessions").objects().flatMap { it.getJSONArray("queue").longs() }
    check("missing", emptyList<Long>(), shown.distinct().filter { it !in shipped }, name)
    for ((id, card) in shipped) {
      val row = recorded[id] ?: continue
      val where = "$name card $id"
      check("state", stateOf(row), card.state?.copy(elapsedDays = 0.0, learningStep = 0), where)
      check("place", placeOf(row, deck), placeOf(card), where)
    }
  }

  private fun stateOf(row: JSONObject) =
    CardScheduleState(
      queue = row.getInt("queue"),
      cardType = row.getInt("type"),
      easeFactor = row.getInt("factor") / 1000.0,
      intervalDays = row.getDouble("ivl"),
      learningStep = 0,
      stability = row.optDouble("s", 0.0),
      difficulty = row.optDouble("d", 0.0),
      fsrsRetention = row.doubleOrNull("dr"),
      fsrsDecay = row.doubleOrNull("decay"),
      elapsedDays = 0.0,
      lastReviewSecs = row.getLong("last"),
      fuzzSeed = row.getLong("id") + row.getLong("reps"),
      lapses = row.getInt("lapses"),
      dueDay = row.getLong("due").takeIf { row.getInt("queue") >= 2 },
    )

  /** When and in which deck a card is due. */
  private fun placeOf(card: WearosCard) =
    listOf(card.deckId, card.dueDay, card.dueAtSecs, card.queuedDay, card.newPosition)

  private fun placeOf(row: JSONObject, deck: JSONObject): List<Long?> {
    val (queue, due) = row.getInt("queue") to row.getLong("due")
    val queuedDay = if (row.has("queued_day")) row.getLong("queued_day") else null
    return listOf(
      row.getLong("did").takeIf { it != deck.decks()[0].getLong("id") },
      due.takeIf { queue >= 2 && queuedDay == null },
      due.takeIf { queue == 1 },
      queuedDay,
      due.takeIf { queue == 0 },
    )
  }

  /** The balancer's counts and siblings add up to the cards Anki has due outside the pool. */
  private fun checkForecast(deck: JSONObject, batch: WearosDueBatch, name: String) {
    if (!deck.getBoolean("load_balancer")) return
    val presets = deck.decks().associate { it.getLong("id") to it.preset() }
    val shipped = batch.cards.mapTo(HashSet()) { it.id }
    val first = deck.getLong("first_day")
    val unshipped =
      deck
        .getJSONArray("cards")
        .objects()
        .filter { it.getLong("id") !in shipped }
        .map {
          val due = it.getLong("due") + if (it.getInt("queue") == 0) first else 0L
          presets.getValue(it.getLong("did")) to due - batch.queueDay!!
        }
    val later =
      deck.getJSONArray("later").objects().map {
        presets.getValue(it.getLong("did")) to it.getLong("day") - batch.queueDay!!
      }
    val expected = (unshipped + later).filter { (_, day) -> day in 0L until FORECAST_DAYS }
    val counted =
      batch.dueCounts.flatMap { preset ->
        preset.counts.flatMapIndexed { day, n -> List(n) { preset.configId to day.toLong() } }
      }
    val siblings = batch.dueSiblings.map { it.configId to it.dueDay - batch.queueDay!! }

    fun sorted(days: List<Pair<Long, Long>>) =
      days.sortedWith(compareBy({ it.first }, { it.second }))
    check("forecast", sorted(expected), sorted(counted + siblings), name)
  }

  /** The recorded deck as AnkiDroid's provider would list it. */
  private fun ankiDroidWith(deck: JSONObject, day: Long, labels: String?) {
    val firstDay = deck.getLong("first_day")
    val cards = deck.getJSONArray("cards").objects()
    val queued = cards.filter { it.has("queued_day") }
    Robolectric.setupContentProvider(FakeAnkiDroid::class.java, "com.ichi2.anki.flashcards").apply {
      today = day - firstDay
      decks =
        deck.decks().map { row ->
          val options = row.getJSONObject("options").toString()
          val counts = row.getJSONArray("counts").toString()
          FakeDeck(row.getLong("id"), row.getString("name"), options, counts)
        }
      queue = queued.map {
        FakeQueued(it.getLong("id"), labels ?: it.getJSONArray("provider_labels").toString())
      }
      this.cards =
        cards.map { stored(it, firstDay) } +
          deck.getJSONArray("later").objects().map {
            FakeCard(
              id = it.getLong("id"),
              noteId = it.getLong("nid"),
              deckId = it.getLong("did"),
              queue = it.getInt("queue"),
              type = it.getInt("type"),
              due = it.getLong("day") - firstDay,
              // Off the pool's own cards, whose notes and ords are looked up.
              ord = 9,
            )
          }
    }
  }

  private fun stored(row: JSONObject, firstDay: Long): FakeCard {
    val queue = row.getInt("queue")
    return FakeCard(
      id = row.getLong("id"),
      noteId = row.getLong("nid"),
      deckId = row.getLong("did"),
      ord = row.getInt("ord"),
      queue = if (row.has("buried")) -2 else queue,
      type = row.getInt("type"),
      due = row.getLong("due") - if (queue >= 2) firstDay else 0L,
      interval = row.getLong("ivl"),
      factor = row.getLong("factor"),
      left = row.getLong("left"),
      reps = row.getLong("reps"),
      lapses = row.getInt("lapses"),
      lastReviewSecs = row.getLong("last"),
      stability = row.doubleOrNull("s"),
      difficulty = row.doubleOrNull("d"),
      retention = row.doubleOrNull("dr"),
      decay = row.doubleOrNull("decay"),
    )
  }

  private fun JSONObject.decks() = getJSONArray("decks").objects()

  private fun JSONObject.preset() = getJSONObject("options").getLong("id")

  private fun JSONObject.doubleOrNull(name: String) = if (isNull(name)) null else getDouble(name)

  private fun JSONArray.objects() = List(length(), ::getJSONObject)

  private fun JSONArray.longs() = List(length(), ::getLong)

  private companion object {
    const val FIXTURE = "../core/src/tests/fixtures/anki-26.05.json"
    const val UNREADABLE = """["?","?","?","?"]"""
  }
}
