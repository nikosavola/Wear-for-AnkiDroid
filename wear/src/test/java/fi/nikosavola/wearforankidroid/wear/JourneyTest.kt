package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.File
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import uniffi.wearos_core.DeckInfo
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.poolForgetDecks
import uniffi.wearos_core.poolStoreBatch
import uniffi.wearos_core.serializeDecks

private val START = Regex("^(Start|Continue)")

/**
 * The tasks people open the watch app for, with the most taps and swipes each may take. Raise a
 * budget only on purpose. The storyboards land in build/journeys, to look at.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class JourneyTest(private val screenDp: Int) {
  companion object {
    @JvmStatic
    @ParameterizedRobolectricTestRunner.Parameters(name = "{0}dp")
    fun sizes(): List<Array<Any>> = listOf(arrayOf(192), arrayOf(227))
  }

  @get:Rule(order = 0)
  val environment: ExternalResource =
    object : ExternalResource() {
      override fun before() {
        RuntimeEnvironment.setQualifiers(
          "w${screenDp}dp-h${screenDp}dp-small-notlong-round-watch-xhdpi",
        )
        WorkManagerTestInitHelper.initializeTestWorkManager(
          ApplicationProvider.getApplicationContext<Context>(),
        )
      }
    }

  @get:Rule(order = 1) val rule = createAndroidComposeRule<MainActivity>()

  // Replaced where the measured task starts later than the test.
  private var journey = newJourney()

  private fun newJourney() = Journey(rule, File("build/journeys/${screenDp}dp"))

  private val activity
    get() = rule.activity

  private val decks =
    listOf("Japanese::Core 2k", "Japanese::Kanji", "Geography", "Spanish", "Biology")

  @Before
  fun seed() {
    shadowOf(activity).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    decks.forEachIndexed { index, name -> storeDeck(index + 1L, name, count = DUE[index]) }
    val known = decks.mapIndexed { index, name -> DeckInfo(index + 1L, name) }
    writeDecksCacheProto(activity.filesDir, serializeDecks(known + DeckInfo(90, "Chemistry")))
    rule.runOnUiThread { activity.vm.loadDecks() }
    rule.waitUntil(5_000) { activity.vm.cachedDecks.size == decks.size }
  }

  // The other suites in this JVM share the pool.
  @After
  fun forget() {
    poolForgetDecks(emptyList())
    File(activity.filesDir, "decks_cache.pb").delete()
  }

  private fun storeDeck(deckId: Long, name: String, count: Int) {
    val cards =
      (1..count).map { n ->
        WearosCard(
          id = deckId * 100 + n,
          noteId = deckId * 100 + n,
          ord = 0,
          front = "question $n of ${name.substringAfterLast("::")}",
          back = "The answer to it, which takes a line or two.",
          buttonCount = 4,
          nextReviewTimes = listOf("1m", "6m", "1d", "4d"),
        )
      }
    poolStoreBatch(
      WearosDueBatch(deckId, name, cards, fetchedAtMs = System.currentTimeMillis()),
    )
  }

  private fun onQuestion(): Boolean {
    rule.waitForIdle()
    return activity.backStack.lastOrNull() == WatchScreen.Review &&
      activity.reviewSession?.isRevealed() == false
  }

  private fun awaitSession(deckId: Long) =
    rule.waitUntil(5_000) { activity.reviewSession != null && activity.activeDeckId == deckId }

  private fun openFromTile(deckId: Long) {
    val intent = Intent(activity, MainActivity::class.java)
    intent.putExtra(MainActivity.EXTRA_OPEN_DECK_ID, deckId)
    rule.runOnUiThread {
      InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, intent)
    }
    awaitSession(deckId)
  }

  private fun startIfAsked() {
    rule.waitForIdle()
    if (!onQuestion()) journey.tap(START)
  }

  private fun grade(label: String) {
    val before = activity.cardCompletedTrigger
    journey.tapCard()
    journey.tap(Regex("^$label"))
    rule.waitUntil(5_000) { activity.cardCompletedTrigger > before }
  }

  private fun assertCost(name: String, taps: Int, swipes: Int) {
    journey.finish(name)
    println("JOURNEY ${screenDp}dp $name: ${journey.taps} taps, ${journey.swipes} swipes")
    assertTrue("$name took ${journey.taps} taps", journey.taps <= taps)
    assertTrue("$name took ${journey.swipes} swipes", journey.swipes <= swipes)
  }

  @Test
  fun `start the deck with the most due`() {
    journey.tap(Regex("^Spanish"))
    awaitSession(4)
    startIfAsked()
    assertTrue(onQuestion())
    assertCost("start-top-deck", taps = 2, swipes = 3)
  }

  @Test
  fun `start a deck inside a folder`() {
    journey.tap(Regex("^Japanese"))
    journey.tap(Regex("^Core 2k"))
    awaitSession(1)
    startIfAsked()
    assertTrue(onQuestion())
    assertCost("start-deck-in-folder", taps = 3, swipes = 0)
  }

  @Test
  fun `start a deck from the tile`() {
    openFromTile(4)
    startIfAsked()
    assertTrue(onQuestion())
    assertCost("start-from-tile", taps = 1, swipes = 0)
  }

  @Test
  fun `review a deck to the end`() {
    openFromTile(3)
    startIfAsked()
    repeat(DUE[2]) { grade("Easy") }
    rule.waitUntil(5_000) { activity.reviewSession?.getCurrentCard() == null }
    assertCost("review-to-the-end", taps = 5, swipes = 0)
  }

  @Test
  fun `go on to another deck after finishing one`() {
    openFromTile(3)
    startIfAsked()
    repeat(DUE[2]) { grade("Easy") }
    journey = newJourney()
    journey.tap(Regex("Sync and back"))
    journey.tap(Regex("^Spanish"))
    awaitSession(4)
    startIfAsked()
    assertTrue(onQuestion())
    assertCost("next-deck", taps = 3, swipes = 5)
  }

  @Test
  fun `take back a wrong grade`() {
    openFromTile(4)
    startIfAsked()
    val first = activity.reviewSession?.getCurrentCard()?.id
    grade("Easy")
    journey = newJourney()
    journey.tap(Regex("^Undo"))
    rule.waitUntil(5_000) { activity.reviewSession?.getCurrentCard()?.id == first }
    assertCost("undo", taps = 1, swipes = 0)
  }

  @Test
  fun `have cards read aloud from the middle of a review`() {
    openFromTile(4)
    startIfAsked()
    // Back to the deck screen, where the switch is.
    rule.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
    journey = newJourney()
    journey.tap(Regex("^Voice"))
    assertTrue(activity.ttsEnabled)
    startIfAsked()
    assertCost("voice-on", taps = 2, swipes = 5)
  }
}

private val DUE = listOf(12, 5, 2, 24, 0)
