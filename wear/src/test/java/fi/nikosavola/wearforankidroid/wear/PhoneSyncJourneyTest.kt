package fi.nikosavola.wearforankidroid.wear

import android.Manifest
import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.DataMapItem
import fi.nikosavola.wearforankidroid.uitest.FakeWearable
import fi.nikosavola.wearforankidroid.uitest.Journey
import java.io.File
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import uniffi.wearos_core.DeckInfo
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.deserializeAnswers
import uniffi.wearos_core.getBufferedAnswers
import uniffi.wearos_core.poolForgetDecks
import uniffi.wearos_core.removeBufferedAnswers
import uniffi.wearos_core.serializeDecks
import uniffi.wearos_core.serializeDueBatch

/** The watch app by touch, next to a phone that answers, stays silent or is out of reach. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w227dp-h227dp-small-notlong-round-watch-xhdpi")
internal class PhoneSyncJourneyTest {
  @get:Rule(order = 0) val link = FakeWearable()

  @get:Rule(order = 1)
  val decks: ExternalResource =
    object : ExternalResource() {
      override fun before() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        forget()
        writeDecksCacheProto(context.filesDir, serializeDecks(listOf(DeckInfo(1, "Biology"))))
      }
    }

  @get:Rule(order = 2) val rule = createAndroidComposeRule<MainActivity>()

  private val journey by lazy { Journey(rule, File("build/journeys/phone-sync")) }
  private val service by lazy {
    Robolectric.buildService(WearSyncService::class.java).create().get()
  }

  private val activity
    get() = rule.activity

  @Before
  fun allowNotifications() {
    shadowOf(activity).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
  }

  // The other suites in this JVM share the pool and the buffer.
  @After
  fun forget() {
    poolForgetDecks(emptyList())
    removeBufferedAnswers(getBufferedAnswers().map { it.id })
    val files = ApplicationProvider.getApplicationContext<Context>().filesDir
    File(files, "decks_cache.pb").delete()
  }

  private fun phoneSends(deckId: Long, vararg cardIds: Long) {
    val cards = cardIds.map {
      WearosCard(it, it, 0, "question $it", "answer", 4, listOf("1m", "6m", "1d", "4d"))
    }
    val batch = WearosDueBatch(deckId, "Biology", cards, fetchedAtMs = System.currentTimeMillis())
    link.send(service, "/due_batch/$deckId") {
      dataMap.putAsset("batch_asset", Asset.createFromBytes(serializeDueBatch(batch)))
    }
  }

  private fun awaitMessage(path: String) =
    rule.waitUntil(20_000) {
      rule.waitForIdle()
      link.messages.any { it.path == path }
    }

  private fun download() {
    journey.await(Regex("Tap to download"))
    journey.tap(Regex("Biology"))
    awaitMessage(WearPaths.REQUEST_DECK)
  }

  @Test
  fun `tapping a deck that isn't on the watch fetches it and opens it`() {
    download()
    assertEquals("1", link.messages.last { it.path == WearPaths.REQUEST_DECK }.text)

    phoneSends(1, 11, 12)

    journey.await(Regex("question 1[12]"))
    journey.finish("download")
  }

  @Test
  fun `a deck that arrives after the user gave up doesn't open by itself`() {
    download()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
    journey.await(Regex("Phone didn't respond"))
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
    rule.waitForIdle()

    phoneSends(1, 11, 12)

    journey.await(Regex("2 cards ready"))
    assertTrue(WatchScreen.Review !in activity.backStack)
  }

  @Test
  fun `a phone out of reach is said at once`() {
    link.nodes = emptyList()

    journey.await(Regex("Tap to download"))
    journey.tap(Regex("Biology"))

    journey.await(Regex("Phone not connected"))
  }

  @Test
  fun `the sync button asks for the decks and shows the new list`() {
    // Material leaves the icon out of a button that is squeezed below this.
    val button = rule.onNodeWithContentDescription("Sync with phone").fetchSemanticsNode()
    assertTrue(button.boundsInRoot.height >= 36 * rule.density.density)
    journey.tap(Regex("Sync with phone"))
    awaitMessage(WearPaths.REQUEST_DECKS)
    rule.waitUntil(20_000) {
      rule.waitForIdle()
      ShadowToast.getTextOfLatestToast() == "Syncing with your phone..."
    }

    link.send(service, "/decks") {
      val bytes = serializeDecks(listOf(DeckInfo(1, "Biology"), DeckInfo(2, "Chemistry")))
      dataMap.putByteArray("decks_proto_bytes", bytes)
    }

    journey.await(Regex("Chemistry"))
  }

  @Test
  fun `a review goes to the phone and is forgotten once it is confirmed`() {
    phoneSends(1, 11, 12)
    journey.await(Regex("2 cards ready"))
    journey.tap(Regex("Biology"))
    journey.await(Regex("question 1[12]"))

    val session = requireNotNull(activity.reviewSession)
    journey.tapCenter()
    journey.tap(Regex("Good"))
    rule.waitUntil(20_000) {
      rule.waitForIdle()
      session.getProgressString() == "1/2"
    }
    rule.runOnUiThread { activity.syncWithPhone() }
    rule.waitUntil(20_000) {
      rule.waitForIdle()
      PATH_ANSWERS in link.paths
    }

    val sent = DataMapItem.fromDataItem(link.item(PATH_ANSWERS)).dataMap
    val answer = deserializeAnswers(requireNotNull(sent.getByteArray(KEY_ANSWERS_BYTES))).single()
    assertEquals(3, answer.ease)
    assertEquals(1L, answer.deckId)
    assertEquals(1, getBufferedAnswers().size)

    link.sendMessage(service, "/clear_answers", answer.id)

    rule.waitUntil(20_000) {
      rule.waitForIdle()
      activity.outstandingAnswersCount.toInt() == 0
    }
    assertEquals(emptyList<Any>(), getBufferedAnswers())
  }

  @Test
  fun `a phone without the companion gets a prompt to install it`() {
    link.hasCompanion = false
    rule.runOnUiThread { activity.refreshPhoneCompanion() }

    rule.waitUntil(20_000) {
      rule.waitForIdle()
      activity.phoneCompanionPresent == false
    }
  }
}
