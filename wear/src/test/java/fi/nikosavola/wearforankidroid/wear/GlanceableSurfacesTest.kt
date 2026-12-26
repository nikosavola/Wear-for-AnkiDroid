package fi.nikosavola.wearforankidroid.wear

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.wear.protolayout.DeviceParametersBuilders.DeviceParameters
import androidx.wear.protolayout.DeviceParametersBuilders.SCREEN_SHAPE_ROUND
import androidx.wear.tiles.RequestBuilders.TileRequest
import androidx.wear.tiles.TileBuilders.Tile
import androidx.wear.tiles.testing.TestTileClient
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationText
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import uniffi.wearos_core.DeckInfo
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.poolForgetDecks
import uniffi.wearos_core.poolStoreBatch
import uniffi.wearos_core.serializeDecks

/** What the tile and the watch face show for the decks on the watch. */
@RunWith(RobolectricTestRunner::class)
internal class GlanceableSurfacesTest {
  private val app = ApplicationProvider.getApplicationContext<Application>()

  // The other suites in this JVM share the pool.
  @Before
  @After
  fun clear() {
    poolForgetDecks(emptyList())
    File(app.filesDir, "decks_cache.pb").delete()
  }

  private fun store(deckId: Long, name: String, cards: Int) =
    poolStoreBatch(
      WearosDueBatch(
        deckId,
        name,
        (1..cards).map {
          val id = deckId * 100 + it
          WearosCard(id, id, 0, "question", "answer", 4, listOf("1m", "6m", "1d", "4d"))
        },
        fetchedAtMs = System.currentTimeMillis(),
      ),
    )

  /** The tile as the system gets it, in the debug text of its layout. */
  private fun tile(): String {
    val screen =
      DeviceParameters.Builder()
        .setScreenWidthDp(227)
        .setScreenHeightDp(227)
        .setScreenDensity(2f)
        .setScreenShape(SCREEN_SHAPE_ROUND)
        .build()
    val request = TileRequest.Builder().setDeviceConfiguration(screen).build()
    val answer = TestTileClient(AnkiTileService(), Runnable::run).requestTile(request)
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!answer.isDone && System.nanoTime() < deadline) {
      shadowOf(android.os.Looper.getMainLooper()).idle()
      Thread.sleep(5)
    }
    val tile: Tile = answer.get(0, TimeUnit.SECONDS)
    return tile.toString()
  }

  private fun complication(type: ComplicationType): ComplicationData? {
    val service = Robolectric.buildService(AnkiComplicationService::class.java).create().get()
    return runBlocking {
      service.onComplicationRequest(ComplicationRequest(1, type, immediateResponseRequired = false))
    }
  }

  private fun ComplicationText?.read() = this?.getTextAt(app.resources, Instant.now())?.toString()

  @Test
  fun `the tile counts the cards of all decks and leads to the fullest one`() {
    store(1, "Japanese::Kanji", cards = 3)
    store(2, "Biology", cards = 1)

    val tile = tile()

    assertTrue(tile, "value=4," in tile)
    assertTrue("cards due today" in tile)
    assertTrue("the deck's own name", "value=Kanji," in tile)
    assertTrue("open_deck_1" in tile)
    assertFalse("open_deck_2" in tile)
  }

  @Test
  fun `the tile says one card, not cards`() {
    store(1, "Biology", cards = 1)

    assertTrue("card due today" in tile())
  }

  @Test
  fun `the tile of a watch with nothing due has no deck to open`() {
    writeDecksCacheProto(app.filesDir, serializeDecks(listOf(DeckInfo(1, "Biology"))))

    val tile = tile()

    assertTrue("cards due today" in tile)
    assertFalse("open_deck" in tile)
    assertFalse("Not synced yet" in tile)
  }

  @Test
  fun `the tile of a new watch says to sync`() {
    assertTrue("Not synced yet" in tile())
  }

  @Test
  fun `the watch face shows how many cards are due`() {
    store(1, "Biology", cards = 3)

    val short = complication(ComplicationType.SHORT_TEXT) as ShortTextComplicationData
    assertEquals("3", short.text.read())
    assertEquals("3 cards due", short.contentDescription.read())

    val long = complication(ComplicationType.LONG_TEXT) as LongTextComplicationData
    assertTrue(long.text.read().orEmpty().startsWith("3 due, "))

    val ring = complication(ComplicationType.RANGED_VALUE) as RangedValueComplicationData
    assertEquals(0f, ring.min)
    assertTrue(ring.max > ring.value)
    assertTrue(ring.contentDescription.read().orEmpty().startsWith("3 cards due, "))
  }

  @Test
  fun `the watch face offers nothing for a slot it can't fill, and a preview for the others`() {
    assertNull(complication(ComplicationType.SMALL_IMAGE))

    val service = Robolectric.buildService(AnkiComplicationService::class.java).create().get()
    val preview = service.getPreviewData(ComplicationType.SHORT_TEXT) as ShortTextComplicationData
    assertEquals("12", preview.text.read())
  }
}
