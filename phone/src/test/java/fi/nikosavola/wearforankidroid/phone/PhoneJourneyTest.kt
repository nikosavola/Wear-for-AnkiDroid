package fi.nikosavola.wearforankidroid.phone

import android.app.Application
import android.content.pm.PackageInfo
import android.content.pm.PermissionInfo
import android.os.Looper
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import fi.nikosavola.wearforankidroid.uitest.FakeWearable
import fi.nikosavola.wearforankidroid.uitest.Journey
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val PERMISSION = "com.ichi2.anki.permission.READ_WRITE_DATABASE"

/** The phone app by touch, with an AnkiDroid that has decks and a watch in reach. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-notlong-notround-any-xhdpi")
class PhoneJourneyTest {
  @get:Rule(order = 0) val link = FakeWearable()

  private lateinit var ankiDroid: FakeAnkiDroid

  @get:Rule(order = 1)
  val installed: ExternalResource =
    object : ExternalResource() {
      // The sync belongs to the process, which the tests share.
      override fun after() = forgetSync()

      override fun before() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        installAnkiDroid(app)
        shadowOf(app).grantPermissions(PERMISSION, android.Manifest.permission.POST_NOTIFICATIONS)
      }
    }

  @get:Rule(order = 2) val rule = createAndroidComposeRule<MainActivity>()

  private val journey by lazy { Journey(rule, File("build/journeys/phone")) }

  private val app
    get() = rule.activity.application

  private fun installAnkiDroid(app: Application) {
    val packages = shadowOf(app.packageManager)
    packages.installPackage(PackageInfo().apply { packageName = "com.ichi2.anki" })
    packages.addPermissionInfo(
      PermissionInfo().apply {
        name = PERMISSION
        packageName = "com.ichi2.anki"
      },
    )
    ankiDroid =
      Robolectric.setupContentProvider(FakeAnkiDroid::class.java, "com.ichi2.anki.flashcards")
    ankiDroid.decks = listOf(FakeDeck(1, "Japani", "{}"), FakeDeck(2, "Biology", "{}"))
    ankiDroid.cards = listOf(FakeCard(11, deckId = 1), FakeCard(21, deckId = 2))
    ankiDroid.queue = listOf(FakeQueued(11), FakeQueued(21))
  }

  /** Runs the sync the app asked for, as the system would. */
  private fun runSync() {
    val started = requireNotNull(shadowOf(app).nextStartedService) { "no sync was started" }
    assertEquals(SyncService::class.java.name, started.component?.className)
    Robolectric.buildService(SyncService::class.java, started).create().startCommand(0, 1)
  }

  @Test
  fun `the chosen decks go to the watch with one tap`() {
    journey.await(Regex("Japani"))

    journey.tap(Regex("^Sync"))
    runSync()

    journey.await(Regex("Done: 2 decks"))
    assertTrue(link.paths.containsAll(setOf("/decks", "/due_batch/1", "/due_batch/2")))
    journey.finish("sync")
  }

  @Test
  fun `a deck taken off the watch stays behind`() {
    journey.await(Regex("Biology"))

    journey.tap(Regex("Biology"))
    assertFalse(DeckSync.isDeckSynced(app, DeckId(2)))
    journey.tap(Regex("^Sync"))
    runSync()

    journey.await(Regex("Done: 1 deck,"))
    assertFalse("/due_batch/2" in link.paths)
  }

  @Test
  fun `the decks stay when AnkiDroid doesn't answer a reload`() {
    journey.await(Regex("Japani"))
    ankiDroid.exposeDecks = false
    val answers = mutableListOf<Boolean>()

    rule.runOnUiThread { rule.activity.vm.loadDecks(asked = true, onReloaded = answers::add) }

    rule.waitUntil(20_000) {
      shadowOf(Looper.getMainLooper()).idle()
      answers.isNotEmpty()
    }
    assertEquals(listOf(false), answers)
    assertTrue(journey.isShown(Regex("Japani")))
  }

  @Test
  fun `a failed sync is said in the app and can be tried again`() {
    journey.await(Regex("Japani"))
    link.acceptsItems = false
    journey.tap(Regex("^Sync"))
    runSync()
    journey.await(Regex("Sync failed"))

    link.acceptsItems = true
    rule.waitUntil(20_000) { journey.isShown(Regex("^(Sync|Retry|Try)")) }
    journey.tap(Regex("^(Sync|Retry|Try)"))
    runSync()

    journey.await(Regex("Done: 2 decks"))
  }

  @Test
  fun `the set-up is over after the first sync`() {
    journey.await(Regex("Choose your decks and tap Sync"))
    journey.await(Regex("other-node is connected"))

    journey.tap(Regex("^Sync"))
    runSync()

    journey.await(Regex("Connected to other-node"))
    rule.onNodeWithText("Set up").assertDoesNotExist()
  }

  @Test
  fun `a watch that lacks the app or comes into reach is noticed by itself`() {
    link.hasCompanion = false
    journey.await(Regex("other-node is connected, but the app there is missing"))
    journey.await(Regex("Open Play Store on watch"))

    link.nodes = emptyList()
    journey.await(Regex("None in reach"))

    link.nodes = listOf("other-node")
    link.hasCompanion = true
    journey.await(Regex("other-node is connected"))
  }
}
