package fi.nikosavola.wearforankidroid.phone

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.wearable.DataMapItem
import fi.nikosavola.wearforankidroid.uitest.FakeWearable
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import uniffi.wearos_core.WearosAnswer
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.deserializeDecks
import uniffi.wearos_core.deserializeDueBatch
import uniffi.wearos_core.serializeAnswers

private const val AUTHORITY = "com.ichi2.anki.flashcards"
private const val TODAY = 1000L

/** What the phone does with what the watch asks for and sends, and what it sends back. */
@RunWith(RobolectricTestRunner::class)
class WatchLinkTest {
  @get:Rule val link = FakeWearable()

  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val service by lazy {
    Robolectric.buildService(WearSyncService::class.java).create().get()
  }

  private fun ankiDroid(vararg decks: Pair<Long, String>) =
    Robolectric.setupContentProvider(FakeAnkiDroid::class.java, AUTHORITY).apply {
      today = TODAY
      this.decks = decks.map { (id, name) -> FakeDeck(id, name, OPTIONS) }
      cards = decks.map { (id, _) -> review(id * 100, id) }
      queue = cards.map { FakeQueued(it.id) }
    }

  private fun review(id: Long, deckId: Long) =
    FakeCard(id, deckId = deckId, due = TODAY, lastReviewSecs = 1_790_000_000L)

  private fun scheduler(vararg notes: Long) =
    Robolectric.setupContentProvider(FakeAnkiSchedulerProvider::class.java, AUTHORITY).apply {
      seedDecks(mapOf(10L to notes.map { it to 0 }, 20L to listOf(999L to 0)))
    }

  private fun answer(id: String, noteId: Long) =
    WearosAnswer(id, noteId, ord = 0, ease = 3, timeTakenMs = 3_000, deckId = 10)

  private fun sendAnswers(vararg answers: WearosAnswer) =
    link.send(service, "/answers") {
      dataMap.putByteArray("answers_bytes", serializeAnswers(answers.toList()))
    }

  private fun sentBatch(deckId: Long) =
    deserializeDueBatch(link.asset("/due_batch/$deckId", "batch_asset"))

  private fun sentDecks() =
    deserializeDecks(
        requireNotNull(
          DataMapItem.fromDataItem(link.item("/decks")).dataMap.getByteArray("decks_proto_bytes"),
        ),
      )
      .map { it.fullName }

  private fun messages() = link.messages.map { it.path to it.text }

  private fun dedupeStore() =
    context.getSharedPreferences("writeback_applied", Context.MODE_PRIVATE)

  @Test
  fun `a deck the watch asks for is sent on a path of its own`() {
    ankiDroid(1L to "Japani", 2L to "Biology")

    link.sendMessage(service, "/request_deck", "1")
    link.sendMessage(service, "/request_deck", "2")

    assertEquals(setOf("/due_batch/1", "/due_batch/2"), link.paths)
    assertEquals("Japani", sentBatch(1).deckName)
    assertTrue(100L in sentBatch(1).cards.map { it.id })
  }

  @Test
  fun `asking again for an unchanged deck still sends it`() {
    ankiDroid(1L to "Japani")

    link.sendMessage(service, "/request_deck", "1")
    Thread.sleep(2)
    link.sendMessage(service, "/request_deck", "1")

    assertEquals(listOf("/due_batch/1", "/due_batch/1"), link.puts)
  }

  @Test
  fun `a request that makes no sense, or for a deck that is gone, sends nothing`() {
    ankiDroid(1L to "Japani")

    link.sendMessage(service, "/request_deck", "Japani")
    link.sendMessage(service, "/request_deck", "7")
    link.sendMessage(service, "/request_new", ":")
    link.sendMessage(service, "/unknown", "1")

    assertEquals(emptySet<String>(), link.paths)
  }

  @Test
  fun `the watch hears only of the decks chosen for it`() {
    ankiDroid(1L to "Japani", 2L to "Biology", 3L to "Spanish")
    DeckSync.setDeckSynced(context, DeckId(2), synced = false)

    link.sendMessage(service, "/request_decks")

    assertEquals(listOf("Japani", "Spanish"), sentDecks())
  }

  @Test
  fun `a watch that asks again hears the same list again`() {
    ankiDroid(1L to "Japani")

    link.sendMessage(service, "/request_decks")
    Thread.sleep(2)
    link.sendMessage(service, "/request_decks")

    assertEquals(listOf("/decks", "/decks"), link.puts)
  }

  @Test
  fun `an AnkiDroid that can't list its decks doesn't empty the watch`() {
    ankiDroid(1L to "Japani").exposeDecks = false

    link.sendMessage(service, "/request_decks")

    assertEquals(emptySet<String>(), link.paths)
  }

  @Test
  fun `more new cards come when asked for`() {
    val ankiDroid = ankiDroid(1L to "Japani")
    val new = { id: Long -> FakeCard(id, deckId = 1, queue = 0, type = 0, due = id, interval = 0) }
    ankiDroid.cards = (1L..9L).map(new)
    ankiDroid.queue = emptyList()

    link.sendMessage(service, "/request_new", "1:5")

    assertEquals(
      (1L..5L).toList(),
      sentBatch(1).cards.filter { it.queuedDay != null }.map { it.id },
    )
  }

  @Test
  fun `reviews reach AnkiDroid and the watch may forget them`() {
    val scheduler = scheduler(111, 222)

    sendAnswers(answer("a1", 111), answer("a2", 222))

    assertEquals(listOf(111L, 222L), scheduler.applied.map { it.noteId })
    assertEquals(listOf("/clear_answers" to "a1,a2"), messages())
    assertTrue("the upload is taken off the link", "/answers" !in link.paths)
  }

  @Test
  fun `the same upload delivered twice is applied once and confirmed twice`() {
    val scheduler = scheduler(111, 222)

    repeat(2) { sendAnswers(answer("a1", 111)) }

    assertEquals(1, scheduler.applied.size)
    assertEquals(List(2) { "/clear_answers" to "a1" }, messages())
  }

  @Test
  fun `reviews AnkiDroid fails to take stay on the watch`() {
    scheduler(111).throwOnAnswerUpdate = true

    sendAnswers(answer("a1", 111))

    assertEquals(emptyList<Any>(), messages())
  }

  @Test
  fun `a review AnkiDroid can't place is reported, not confirmed`() {
    scheduler(111, 222).failingCard = 111L to 0

    sendAnswers(answer("a1", 111), answer("a2", 222))

    assertEquals(listOf("/clear_answers" to "a2", "/unplaced_answers" to "a1"), messages())
  }

  @Test
  fun `in read-only mode reviews are confirmed and never written`() {
    val scheduler = scheduler(111)
    context
      .getSharedPreferences(PhoneSettings.PREFS, Context.MODE_PRIVATE)
      .edit()
      .putBoolean(PhoneSettings.KEY_READ_ONLY, true)
      .commit()

    sendAnswers(answer("a1", 111))

    assertTrue(scheduler.applied.isEmpty())
    assertEquals(listOf("/clear_answers" to "a1"), messages())
    assertTrue(dedupeStore().all.isEmpty())
  }

  @Test
  fun `an upload that can't be read is not confirmed`() {
    scheduler(111)

    link.send(service, "/answers") { dataMap.putByteArray("answers_bytes", byteArrayOf(9, 9, 9)) }

    assertEquals(emptyList<Any>(), messages())
  }

  @Test
  fun `a watch that drops out doesn't keep the confirmation from another`() {
    scheduler(111)
    link.nodes = listOf("gone", "near")
    link.unreachable = setOf("gone")

    sendAnswers(answer("a1", 111))

    assertEquals(listOf("near"), link.messages.map { it.node })
  }

  @Test
  fun `a full sync sends the deck list and every deck with cards`() {
    val ankiDroid = ankiDroid(1L to "Japani", 2L to "Empty", 3L to "Spanish")
    ankiDroid.cards = ankiDroid.cards.filter { it.deckId != 2L }
    ankiDroid.queue = ankiDroid.cards.map { FakeQueued(it.id) }
    val steps = mutableListOf<Int>()

    val summary = runBlocking { DeckSync.run(context) { _, percent -> steps += percent } }

    assertEquals(listOf("Japani", "Empty", "Spanish"), sentDecks())
    assertTrue(link.paths.containsAll(setOf("/due_batch/1", "/due_batch/3")))
    assertEquals(0, summary?.decksRemaining)
    assertEquals("progress never goes back", steps.sorted(), steps)
    val lastSync =
      context
        .getSharedPreferences(PhoneSettings.PREFS, Context.MODE_PRIVATE)
        .getLong(DeckSync.KEY_LAST_SYNC_MS, 0)
    assertTrue(lastSync > 0)
  }

  @Test
  fun `a full sync stops at the chosen number of decks and says how many are left`() {
    ankiDroid(*(1L..8L).map { it to "Deck $it" }.toTypedArray())
    context
      .getSharedPreferences(PhoneSettings.PREFS, Context.MODE_PRIVATE)
      .edit()
      .putInt(PhoneSettings.KEY_PREPUSH_CAP, 5)
      .commit()

    val summary = requireNotNull(runBlocking { DeckSync.run(context) })

    assertEquals(5, summary.decksPushed)
    assertEquals(3, summary.decksRemaining)
    assertEquals(5, link.paths.count { it.startsWith("/due_batch/") })
    assertEquals(8, sentDecks().size)
  }

  @Test
  fun `a full sync without AnkiDroid sends nothing`() {
    assertNull(runBlocking { DeckSync.run(context) })
    assertEquals(emptySet<String>(), link.paths)
  }

  private fun batchOf(vararg cards: WearosCard) = WearosDueBatch(1, "Deck", cards.toList())

  private fun card(front: String) = WearosCard(11, 7, 0, front, "back", 4, listOf("1m"))

  /** Draws every side as [png], and remembers the text size it was asked for. */
  private inner class FakeRenderer(var png: ByteArray? = byteArrayOf(1, 2)) :
    CardBitmapRenderer(context) {
    val textZooms = mutableListOf<Int>()
    val drawn = mutableListOf<String>()

    override suspend fun render(
      html: String,
      ord: Int,
      css: String?,
      width: Int,
      textZoom: Int,
    ): ByteArray? {
      textZooms += textZoom
      drawn += html
      return png
    }
  }

  @Test
  fun `a side that needs a picture gets one, and the plain side doesn't`() = runBlocking {
    FakeRenderer().syncBitmapsForBatch(batchOf(card(BORDERED)))

    assertEquals(setOf("/card_image/11/front"), link.paths)
    assertArrayEquals(byteArrayOf(1, 2), link.asset("/card_image/11/front", "image_asset"))
  }

  @Test
  fun `the picture of an answer doesn't repeat the question`() = runBlocking {
    val renderer = FakeRenderer()
    val answer = """<b style="border: 1px solid">answer</b>"""

    renderer.syncBitmapsForBatch(
      batchOf(card("plain").copy(back = "$BORDERED<hr id=answer>$answer")),
    )

    assertEquals(listOf(answer), renderer.drawn)
  }

  @Test
  fun `a picture is drawn again only when something about it changed`() = runBlocking {
    val renderer = FakeRenderer()
    val cards = batchOf(card(BORDERED))

    repeat(2) { renderer.syncBitmapsForBatch(cards) }
    assertEquals(listOf(100), renderer.textZooms)

    renderer.syncBitmapsForBatch(cards) { ".card { color: red }" }
    link.hold("/text_scale") { dataMap.putInt("percent", 150) }
    renderer.syncBitmapsForBatch(cards) { ".card { color: red }" }

    assertEquals(listOf(100, 100, 150), renderer.textZooms)
  }

  @Test
  fun `a card edited down to plain text loses its picture`() = runBlocking {
    val renderer = FakeRenderer()
    renderer.syncBitmapsForBatch(batchOf(card(BORDERED)))

    renderer.syncBitmapsForBatch(batchOf(card("plain")))

    assertEquals(emptySet<String>(), link.paths)
  }

  @Test
  fun `a picture that couldn't be drawn is tried again at the next sync`() = runBlocking {
    val renderer = FakeRenderer(png = null)
    renderer.syncBitmapsForBatch(batchOf(card(BORDERED)))
    assertEquals(emptySet<String>(), link.paths)

    renderer.png = byteArrayOf(3)
    renderer.syncBitmapsForBatch(batchOf(card(BORDERED)))

    assertEquals(setOf("/card_image/11/front"), link.paths)
  }

  private companion object {
    const val OPTIONS =
      """{"id":1,"new":{"delays":[1.0,10.0],"ints":[1,4],"perDay":2},"rev":{},"lapse":{}}"""
    const val BORDERED = """<div style="border: 1px solid">front</div>"""
  }
}
