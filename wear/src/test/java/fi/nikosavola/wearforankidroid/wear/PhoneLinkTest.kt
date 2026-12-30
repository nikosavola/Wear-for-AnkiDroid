package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.DataMapItem
import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.collection.SyncServerUrl
import fi.nikosavola.wearforankidroid.uitest.FakeWearable
import fi.nikosavola.wearforankidroid.wear.server.ServerAccountStore
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import uniffi.wearos_core.DeckInfo
import uniffi.wearos_core.WearosAnswer
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.deserializeAnswers
import uniffi.wearos_core.getBufferedAnswers
import uniffi.wearos_core.poolCardIds
import uniffi.wearos_core.poolForgetDecks
import uniffi.wearos_core.removeBufferedAnswers
import uniffi.wearos_core.saveAnswer
import uniffi.wearos_core.serializeDecks
import uniffi.wearos_core.serializeDueBatch

/** What the watch does with what the phone sends, and what it sends back. */
@RunWith(RobolectricTestRunner::class)
internal class PhoneLinkTest {
  @get:Rule val link = FakeWearable()

  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val service by lazy {
    Robolectric.buildService(WearSyncService::class.java).create().get()
  }

  // The other suites in this JVM share the pool and the buffer.
  @Before
  @After
  fun clear() {
    poolForgetDecks(emptyList())
    removeBufferedAnswers(getBufferedAnswers().map { it.id })
    CardImageCache.pruneImages(context, emptySet())
    File(context.filesDir, "decks_cache.pb").delete()
  }

  private fun card(id: Long) =
    WearosCard(id, id, 0, "question $id", "answer $id", 4, listOf("1m", "6m", "1d", "4d"))

  private fun batch(deckId: Long, vararg cardIds: Long, name: String = "Deck $deckId") =
    serializeDueBatch(
      WearosDueBatch(
        deckId,
        name,
        cardIds.map(::card),
        fetchedAtMs = System.currentTimeMillis(),
      ),
    )

  private fun sendBatch(deckId: Long, vararg cardIds: Long) =
    link.send(service, "/due_batch/$deckId") {
      dataMap.putAsset("batch_asset", Asset.createFromBytes(batch(deckId, *cardIds)))
    }

  private fun sendDecks(vararg decks: Pair<Long, String>) =
    link.send(service, "/decks") {
      val bytes = serializeDecks(decks.map { (id, name) -> DeckInfo(id, name) })
      dataMap.putByteArray("decks_proto_bytes", bytes)
    }

  private fun sendImage(cardId: Long, side: String, bytes: ByteArray) =
    link.send(service, "/card_image/$cardId/$side") {
      dataMap.putAsset("image_asset", Asset.createFromBytes(bytes))
    }

  private fun image(cardId: Long, side: String) = CardImageCache.getImagePath(context, cardId, side)

  private fun broadcasts(): List<Intent> =
    shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).broadcastIntents

  private fun dueNow() = poolSummariesNow().associate { it.name to it.dueNow }

  private fun grade(id: String, deckId: Long = 1L) =
    saveAnswer(
      WearosAnswer(id, noteId = 7, ord = 0, ease = 3, timeTakenMs = 4_000, deckId = deckId),
    )

  private fun buffered() = getBufferedAnswers().map { it.id }

  @Test
  fun `a deck from the phone is ready to review`() {
    sendBatch(1, 11, 12)

    assertEquals(mapOf("Deck 1" to 2), dueNow())
    val told = broadcasts().single { it.action == WearSyncService.ACTION_BATCH_UPDATED }
    assertEquals(1L, told.getLongExtra(WearSyncService.EXTRA_DECK_ID, 0))
    assertEquals(context.packageName, told.`package`)
  }

  @Test
  fun `a phone is ignored while the watch has a sync server of its own`() {
    val server = SyncServerUrl.parse("nas:8080") as SyncServerUrl.Parsed.Valid
    ServerAccountStore(context).save(SyncAccount(server.url, "user", "key"))

    sendBatch(1, 11)
    sendDecks(1L to "Biology")

    assertEquals(emptyList<Long>(), poolCardIds())
    assertEquals(emptyList<Any>(), loadKnownDecks(context.filesDir))
  }

  @Test
  fun `several decks arrive one after another`() {
    sendBatch(1, 11)
    sendBatch(2, 21, 22)

    assertEquals(mapOf("Deck 1" to 1, "Deck 2" to 2), dueNow())
  }

  @Test
  fun `a deck that can't be read leaves the one on the watch alone`() {
    sendBatch(1, 11, 12)

    link.send(service, "/due_batch/1") {
      dataMap.putAsset("batch_asset", Asset.createFromBytes(byteArrayOf(1, 2, 3)))
    }
    link.assetBytesUntilCut = 10
    sendBatch(1, 13)

    assertEquals(mapOf("Deck 1" to 2), dueNow())
  }

  @Test
  fun `decks no longer chosen on the phone leave the watch with their pictures`() {
    sendBatch(1, 11)
    sendBatch(2, 21)
    sendImage(11, "front", PNG)
    sendImage(21, "front", PNG)

    sendDecks(2L to "Deck 2", 3L to "Deck 3")

    assertEquals(listOf(21L), poolCardIds())
    assertEquals(
      listOf(DeckInfo(2, "Deck 2"), DeckInfo(3, "Deck 3")),
      loadKnownDecks(context.filesDir),
    )
    assertFalse(image(11, "front").exists())
    assertTrue(image(21, "front").exists())
    assertTrue(broadcasts().any { it.action == WearSyncService.ACTION_DECKS_UPDATED })
  }

  @Test
  fun `a deck list that can't be read changes nothing`() {
    sendBatch(1, 11)
    sendDecks(1L to "Deck 1")

    link.send(service, "/decks") { dataMap.putByteArray("decks_proto_bytes", byteArrayOf(7, 2, 1)) }

    assertEquals(listOf(DeckInfo(1, "Deck 1")), loadKnownDecks(context.filesDir))
    assertEquals(listOf(11L), poolCardIds())
  }

  @Test
  fun `a new picture replaces the one on screen`() {
    sendImage(11, "front", PNG)
    val first = CardBitmaps.load(context, 11, "front", 100)

    sendImage(11, "front", png(width = 8))

    assertNotEquals(first, CardBitmaps.load(context, 11, "front", 100))
    assertArrayEquals(png(width = 8), image(11, "front").readBytes())
  }

  @Test
  fun `a picture cut short leaves the old one in place`() {
    sendImage(11, "front", PNG)

    link.assetBytesUntilCut = 20
    sendImage(11, "front", png(width = 8))
    sendImage(12, "front", PNG)

    assertArrayEquals(PNG, image(11, "front").readBytes())
    assertFalse("half a picture", CardImageCache.hasImage(context, 12, "front"))
  }

  @Test
  fun `a picture the phone takes back gives way to text`() {
    sendImage(11, "front", PNG)
    sendImage(11, "back", PNG)

    link.withdraw(service, "/card_image/11/front")

    assertEquals(SideImage.None, CardBitmaps.load(context, 11, "front", 100))
    assertTrue(image(11, "back").exists())
  }

  @Test
  fun `a card that comes back gets its picture back`() {
    sendBatch(1, 11)
    sendImage(11, "front", PNG)
    sendBatch(1, 12)
    assertFalse(image(11, "front").exists())

    sendBatch(1, 11)

    assertArrayEquals(PNG, image(11, "front").readBytes())
  }

  @Test
  fun `a malformed picture path is ignored`() {
    for (path in listOf("/card_image/", "/card_image/x/front", "/card_image/11")) {
      link.send(service, path) { dataMap.putAsset("image_asset", Asset.createFromBytes(PNG)) }
    }

    assertEquals(
      emptyList<String>(),
      File(context.filesDir, "card_images").list().orEmpty().toList(),
    )
  }

  @Test
  fun `reviews stay until the phone says it has them`() {
    listOf("a", "b", "c").forEach { grade(it) }

    link.sendMessage(service, "/clear_answers", "a,c")

    assertEquals(listOf("b"), buffered())
    assertTrue(broadcasts().any { it.action == WearSyncService.ACTION_ANSWERS_CLEARED })
  }

  @Test
  fun `an empty or unknown confirmation clears nothing`() {
    grade("a")

    link.sendMessage(service, "/clear_answers", "")
    link.sendMessage(service, "/clear_answers", "z")
    link.sendMessage(service, "/something_else", "a")

    assertEquals(listOf("a"), buffered())
  }

  @Test
  fun `a fresh review the phone can't place is kept, however often it says so`() {
    grade("a")

    repeat(10) { link.sendMessage(service, "/unplaced_answers", "a") }

    assertEquals(listOf("a"), buffered())
  }

  @Test
  fun `uploading hands every review to the phone and keeps it`() {
    grade("a")
    grade("b")

    runBlocking { uploadBufferedAnswers(context) }

    val sent = DataMapItem.fromDataItem(link.item(PATH_ANSWERS)).dataMap
    val answers = deserializeAnswers(requireNotNull(sent.getByteArray(KEY_ANSWERS_BYTES)))
    assertEquals(getBufferedAnswers(), answers)
    assertEquals(listOf("a", "b"), answers.map { it.id })
  }

  @Test
  fun `reviews of the demo deck are dropped, not uploaded`() {
    grade("demo", deckId = DEMO_DECK_ID)

    runBlocking { uploadBufferedAnswers(context) }

    assertEquals(emptyList<String>(), buffered())
    assertTrue(link.puts.isEmpty())
  }

  @Test
  fun `an upload that fails is tried again with nothing lost`() {
    grade("a")
    val worker = TestListenableWorkerBuilder<AnswerUploadWorker>(context).build()

    link.acceptsItems = false
    assertEquals(Result.retry(), runBlocking { worker.doWork() })
    assertEquals(listOf("a"), buffered())

    link.acceptsItems = true
    assertEquals(Result.success(), runBlocking { worker.doWork() })
    assertEquals(listOf(PATH_ANSWERS), link.puts)
  }

  @Test
  fun `undoing the only review takes the upload back`() {
    grade("a")
    runBlocking { uploadBufferedAnswers(context) }

    removeBufferedAnswers(listOf("a"))
    runBlocking { withdrawUndoneAnswer(context) }

    assertFalse(PATH_ANSWERS in link.paths)
  }

  @Test
  fun `undoing the last review takes the upload back, and the others go again`() {
    WorkManagerTestInitHelper.initializeTestWorkManager(context)
    grade("a")
    grade("b")
    runBlocking { uploadBufferedAnswers(context) }

    removeBufferedAnswers(listOf("b"))
    runBlocking { withdrawUndoneAnswer(context) }

    assertFalse(PATH_ANSWERS in link.paths)
    val upload = WorkManager.getInstance(context).getWorkInfosForUniqueWork("answer-upload").get()
    assertEquals(WorkInfo.State.ENQUEUED, upload.single().state)
  }

  @Test
  fun `the phone hears of the text size only when it changes`() {
    runBlocking { repeat(2) { sendTextScale(context) } }
    assertEquals(listOf("/text_scale"), link.puts)

    WatchSettings(context).fontScale = 1.5f
    runBlocking { sendTextScale(context) }

    assertEquals(2, link.puts.size)
    assertEquals(150, DataMapItem.fromDataItem(link.item("/text_scale")).dataMap.getInt("percent"))
  }

  @Test
  fun `the companion counts as missing only on a phone in reach`() = runBlocking {
    assertEquals(true, phoneCompanionInstalled(context))
    link.hasCompanion = false
    assertEquals(false, phoneCompanionInstalled(context))
    link.nodes = emptyList()
    assertEquals(null, phoneCompanionInstalled(context))
  }

  private companion object {
    fun png(width: Int): ByteArray =
      ByteArrayOutputStream()
        .also {
          Bitmap.createBitmap(width, 4, Bitmap.Config.ARGB_8888)
            .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        .toByteArray()

    val PNG by lazy { png(width = 4) }
  }
}
