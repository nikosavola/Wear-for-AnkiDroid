package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.testing.WorkManagerTestInitHelper
import fi.nikosavola.wearforankidroid.uitest.Journey
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
    writeDecksCache(activity.filesDir, serializeDecks(known + DeckInfo(90, "Chemistry")))
    rule.runOnUiThread { activity.vm.loadDecks() }
    rule.waitUntil(20_000) { activity.vm.cachedDecks.size == decks.size }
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
      activity.reviewSession?.getCurrentCard() != null &&
      activity.reviewSession?.isRevealed() == false
  }

  private fun awaitSession(deckId: Long) {
    rule.waitUntil(20_000) { activity.reviewSession != null && activity.activeDeckId == deckId }
    awaitCard()
  }

  // The side is blank until the check for a phone-rendered image is done.
  private fun awaitCard() {
    val front = activity.reviewSession?.getCurrentCard()?.front ?: return
    rule.waitUntil(20_000) { rule.onAllNodesWithText(front).fetchSemanticsNodes().isNotEmpty() }
  }

  private fun openFromTile(deckId: Long) {
    val intent = Intent(activity, MainActivity::class.java)
    intent.putExtra(MainActivity.EXTRA_OPEN_DECK_ID, deckId)
    rule.runOnUiThread {
      InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, intent)
    }
    awaitSession(deckId)
  }

  private fun grade(label: String) {
    val before = activity.cardCompletedTrigger
    journey.tapCenter()
    journey.tap(Regex("\\b$label\\b"))
    rule.waitUntil(20_000) { activity.cardCompletedTrigger > before }
    awaitCard()
  }

  private fun assertCost(name: String, taps: Int, swipes: Int) {
    journey.finish(name)
    assertTrue("$name took ${journey.taps} taps", journey.taps <= taps)
    assertTrue("$name took ${journey.swipes} swipes", journey.swipes <= swipes)
  }

  @Test
  fun `start the deck with the most due`() {
    journey.tap(Regex("^Spanish"))
    awaitSession(4)
    assertTrue(onQuestion())
    assertCost("start-top-deck", taps = 1, swipes = 1)
  }

  @Test
  fun `start a deck inside a folder`() {
    journey.tap(Regex("^Japanese"))
    journey.tap(Regex("^Core 2k"))
    awaitSession(1)
    assertTrue(onQuestion())
    assertCost("start-deck-in-folder", taps = 2, swipes = 0)
  }

  @Test
  fun `start a deck from the tile`() {
    openFromTile(4)
    assertTrue(onQuestion())
    assertCost("start-from-tile", taps = 0, swipes = 0)
  }

  @Test
  fun `a double tap on the question only shows the answer`() {
    openFromTile(4)
    val before = activity.cardCompletedTrigger
    rule.mainClock.autoAdvance = false
    journey.tapCenter()
    rule.mainClock.advanceTimeBy(100)
    // Touches are only looked at when the clock goes on, so this calls what the button does.
    val good = hasClickAction() and hasContentDescription("Good", substring = true)
    rule.onNode(good).performSemanticsAction(SemanticsActions.OnClick)
    rule.mainClock.advanceTimeBy(100)
    rule.mainClock.autoAdvance = true

    // Grading goes through another thread, so give a wrong grade time to show up.
    repeat(20) {
      rule.waitForIdle()
      Thread.sleep(25)
    }
    assertEquals(before, activity.cardCompletedTrigger)
    assertTrue(activity.reviewSession?.isRevealed() == true)
    journey.tap(Regex("\\bGood\\b"))
    rule.waitUntil(20_000) { activity.cardCompletedTrigger > before }
  }

  @Test
  fun `review a deck to the end`() {
    openFromTile(3)
    repeat(DUE[2]) { grade("Easy") }
    rule.waitUntil(20_000) { activity.reviewSession?.getCurrentCard() == null }
    assertCost("review-to-the-end", taps = 4, swipes = 0)
  }

  private fun pinch() {
    rule.waitForIdle()
    val action = rule.pinchActions().single()
    rule.runOnUiThread { runBlocking { action() } }
    rule.waitForIdle()
  }

  @Test
  fun `review a deck and go on to the next with pinches alone`() {
    openFromTile(3)
    repeat(DUE[2]) {
      val before = activity.cardCompletedTrigger
      pinch()
      assertTrue(activity.reviewSession?.isRevealed() == true)
      pinch()
      rule.waitUntil(20_000) { activity.cardCompletedTrigger > before }
      awaitCard()
    }
    assertEquals(DUE[2], activity.reviewSession?.getSummary()?.good?.toInt())
    rule.waitUntil(20_000) { journey.isShown(Regex("^Next: Spanish")) }
    pinch()
    awaitSession(4)
    assertCost("pinches-alone", taps = 0, swipes = 0)
  }

  @Test
  fun `go on to another deck after finishing one`() {
    openFromTile(3)
    repeat(DUE[2]) { grade("Easy") }
    journey = newJourney()
    rule.waitUntil(20_000) { journey.isShown(Regex("^Next: Spanish")) }
    journey.tap(Regex("^Next: Spanish"))
    awaitSession(4)
    assertTrue(onQuestion())
    assertCost("next-deck", taps = 1, swipes = 0)
  }

  @Test
  fun `take back a wrong grade`() {
    openFromTile(4)
    val first = activity.reviewSession?.getCurrentCard()?.id
    grade("Easy")
    journey = newJourney()
    journey.tap(Regex("^Undo"))
    rule.waitUntil(20_000) { activity.reviewSession?.getCurrentCard()?.id == first }
    assertCost("undo", taps = 1, swipes = 0)
  }

  @Test
  fun `take back the last grade of a deck`() {
    openFromTile(3)
    repeat(DUE[2]) { grade("Easy") }
    journey = newJourney()
    journey.tap(Regex("^Undo"))
    rule.waitUntil(20_000) { activity.reviewSession?.getCurrentCard() != null }
    awaitCard()
    assertTrue(onQuestion())
    assertCost("undo-last", taps = 1, swipes = 0)
  }

  @Test
  fun `return to a review left by accident`() {
    openFromTile(4)
    grade("Easy")
    journey = newJourney()
    journey.back()
    journey.tap(Regex("^Spanish"))
    assertTrue(onQuestion())
    assertEquals("1/24", activity.reviewSession?.getProgressString())
    assertTrue(journey.isShown(Regex("^Undo")))
    assertCost("return-to-review", taps = 1, swipes = 2)
  }

  @Test
  fun `learn new cards of a deck that still has cards due`() {
    journey.hold(Regex("^Spanish"))
    journey.tap(Regex("^Learn new cards"))
    assertTrue(journey.isShown(Regex("^10 cards")))
    assertCost("learn-new", taps = 2, swipes = 1)
  }

  @Test
  fun `sync an empty watch for the first time`() {
    forget()
    rule.runOnUiThread { activity.vm.loadDecks() }
    rule.waitUntil(20_000) { activity.vm.allDecks().isEmpty() }
    journey.tap(Regex("^Sync"))
    assertCost("first-sync", taps = 1, swipes = 0)
  }

  @Test
  fun `have cards read aloud from the middle of a review`() {
    openFromTile(4)
    journey = newJourney()
    journey.tap(Regex("^Read aloud"))
    assertTrue(activity.settings.ttsEnabled && onQuestion())
    assertCost("voice-on", taps = 1, swipes = 0)
  }

  @Test
  fun `hide the clock during reviews`() {
    journey.tap(Regex("^Settings"))
    journey.tap(Regex("^Clock"))
    assertTrue(activity.settings.hideClock)
    assertCost("hide-clock", taps = 2, swipes = 10)
  }

  @Test
  fun `a double tap on the last grade does not start the next deck`() {
    openFromTile(3)
    grade("Good")
    journey.tapCenter()
    rule.mainClock.autoAdvance = false
    journey.tap(Regex("^Good"))
    rule.mainClock.advanceTimeBy(100)
    journey.tap(Regex("^Next: "), atOnce = true)
    rule.mainClock.autoAdvance = true
    // A deck opens in the background, so give a wrong one time to show up.
    repeat(20) {
      rule.waitForIdle()
      Thread.sleep(25)
    }
    assertEquals(3L, activity.activeDeckId)

    journey.tap(Regex("^Next: "))
    awaitSession(4)
  }

  /** The phone sent [deckId]'s cards. Gives a wrong deck time to open. */
  private fun batchArrives(deckId: Long) {
    val intent =
      Intent(WearSyncService.ACTION_BATCH_UPDATED).putExtra(WearSyncService.EXTRA_DECK_ID, deckId)
    rule.runOnUiThread { activity.syncReceiver.onReceive(activity, intent) }
    repeat(20) {
      rule.waitForIdle()
      Thread.sleep(25)
    }
  }

  @Test
  fun `a download opens with its own batch, not another deck's`() {
    val wanted = Download(3, newCards = true)
    rule.runOnUiThread { activity.download = wanted }

    batchArrives(4)
    assertEquals(null, activity.reviewSession)
    assertEquals(wanted, activity.download)

    batchArrives(3)
    awaitSession(3)
    assertEquals(null, activity.download)
  }

  @Test
  fun `a late download leaves the review on screen alone`() {
    rule.runOnUiThread { activity.download = Download(3, newCards = false) }
    openFromTile(4)

    batchArrives(3)
    assertEquals(4L, activity.activeDeckId)
  }

  @Test
  fun `the demo deck opens from the tile`() {
    storeDeck(DEMO_DECK_ID, "Demo deck", count = 1)
    openFromTile(DEMO_DECK_ID)
    assertTrue(onQuestion())
  }

  @Test
  fun `decks that arrive on an empty list start at its top`() {
    fun titleTop(title: String) = rule.onNodeWithText(title).fetchSemanticsNode().positionInRoot.y

    val decksTop = titleTop("Decks")
    forget()
    rule.runOnUiThread { activity.vm.loadDecks() }
    rule.waitUntil(20_000) { activity.vm.cachedDecks.isEmpty() }
    rule.waitForIdle()
    val emptyTop = titleTop("No decks yet")

    seed()
    rule.waitForIdle()

    assertEquals(emptyTop, titleTop("Decks"), 1f)
    assertEquals(emptyTop, decksTop, 1f)
  }
}

private val DUE = listOf(12, 5, 2, 24, 0)
