package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import androidx.activity.compose.setContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.core.app.ApplicationProvider
import androidx.wear.compose.material3.AppScaffold
import androidx.work.testing.WorkManagerTestInitHelper
import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.collection.SyncOutcome
import fi.nikosavola.wearforankidroid.collection.SyncServerUrl
import fi.nikosavola.wearforankidroid.uitest.ScreenSweep
import fi.nikosavola.wearforankidroid.uitest.spokenLabel
import fi.nikosavola.wearforankidroid.uitest.topWindow
import fi.nikosavola.wearforankidroid.uitest.tree
import fi.nikosavola.wearforankidroid.wear.server.ServerSyncState
import fi.nikosavola.wearforankidroid.wear.server.SyncServerActions
import fi.nikosavola.wearforankidroid.wear.server.SyncServerScreen
import java.io.File
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import uniffi.wearos_core.PoolDeckSummary
import uniffi.wearos_core.SessionSummary
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.poolForgetDecks
import uniffi.wearos_core.poolStoreBatch

private val PICTURE_COLOR = Color.rgb(0x30, 0x90, 0xE0)
private const val LONG_NAME = "Core vocabulary with a deliberately long deck name"

/**
 * Walks every screen the way a user would and checks each stop for text too close to the round
 * edge, controls that are too small to tap and controls a screen reader cannot name. Every stop is
 * also saved to build/screen-sweep, to look at, except dialogs.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenSweepTest(private val screenDp: Int, private val fontScale: Float) {
  companion object {
    @JvmStatic
    @ParameterizedRobolectricTestRunner.Parameters(name = "{0}dp, font {1}")
    fun sizes(): List<Array<Any>> =
      listOf(192, 227).flatMap { screen -> listOf(1f, 1.3f).map { arrayOf(screen, it) } }
  }

  @get:Rule(order = 0)
  val environment: ExternalResource =
    object : ExternalResource() {
      override fun before() {
        RuntimeEnvironment.setQualifiers(
          "w${screenDp}dp-h${screenDp}dp-small-notlong-round-watch-xhdpi",
        )
        RuntimeEnvironment.setFontScale(fontScale)
        WorkManagerTestInitHelper.initializeTestWorkManager(
          ApplicationProvider.getApplicationContext<Context>(),
        )
      }
    }

  @get:Rule(order = 1) val rule = createAndroidComposeRule<MainActivity>()

  private val sweep by lazy {
    ScreenSweep(
      rule,
      File("build/screen-sweep/${screenDp}dp-font$fontScale"),
      round = true,
      safeMarginDp = SAFE_MARGIN.value,
      mayBeCut = Regex(LONG_NAME),
    )
  }
  private val seededIds = mutableListOf<Long>()

  // The other suites in this JVM share the pool.
  @After
  fun forgetDecks() {
    poolForgetDecks(seededIds)
  }

  @Test
  fun `the empty deck list`() {
    sweep.walk("empty")
    assertNoProblems()
  }

  @Test
  fun `the prompt to install the phone app`() {
    rule.runOnUiThread { rule.activity.phoneCompanionPresent = false }
    sweep.walk("no-companion")
    assertNoProblems()
  }

  @Test
  fun `the deck lists`() {
    seedDecks()
    sweep.walk("decks")
    rule.runOnUiThread { rule.activity.pushScreen(WatchScreen.Decks("Japanese")) }
    sweep.walk("folder")
    assertNoProblems()
  }

  @Test
  fun `the row menu`() {
    seedDecks()
    rule.waitForIdle()
    rule.onNodeWithText("Japanese").performTouchInput { longClick() }
    val shown =
      nodes(unmerged = true).flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
    assertTrue("the menu is not on top: $shown", shown.any { it.text.startsWith("Remove") })
    sweep.walk("menu")
    assertNoProblems()
  }

  @Test
  fun `the settings`() {
    rule.runOnUiThread { rule.activity.pushScreen(WatchScreen.Settings) }
    rule.waitForIdle()
    val medium = nodes().first { it.spokenLabel()?.endsWith("Medium") == true }
    assertEquals(Role.RadioButton, medium.config.getOrNull(SemanticsProperties.Role))
    sweep.walk("settings")
    assertNoProblems()
  }

  @Test
  fun `the about screen`() {
    rule.runOnUiThread { rule.activity.pushScreen(WatchScreen.About) }
    sweep.walk("about")
    assertNoProblems()
  }

  @Test
  fun `signing in to a sync server`() {
    rule.runOnUiThread { rule.activity.pushScreen(WatchScreen.SyncServer) }
    sweep.walk("server-sign-in")
    assertNoProblems()
  }

  @Test
  fun `a signed-in sync server`() {
    showServer(ServerSyncState.Idle)
    sweep.walk("server")
    rule.onNodeWithText("Sign out").performTouchInput { click() }
    sweep.walk("server-sign-out")
    rule.onNodeWithContentDescription("Stay signed in").performClick()
    showServer(ServerSyncState.Problem(SyncOutcome.NeedsServerCopy))
    sweep.walk("server-conflict")
    assertNoProblems()
  }

  @Test
  fun `reviews that have waited for days`() {
    seedDecks()
    rule.runOnUiThread {
      rule.activity.outstandingAnswersCount = 12
      rule.activity.outstandingOldestSecs = 3 * 86_400L
    }
    sweep.walk("unsynced")
    assertNoProblems()
  }

  @Test
  fun `both sides of a card`() {
    seedDecks()
    rule.runOnUiThread { rule.activity.selectDeck(1) }
    rule.waitUntil(20_000) { rule.activity.vm.reviewSession != null }
    assertAnnounced("el perro")
    sweep.walk("question")
    rule.onRoot().performTouchInput { click(center) }
    assertAnnounced("A dog is")
    sweep.walk("answer")
    assertNoProblems()
  }

  @Test
  fun `pictures on both sides of a card`() {
    val pictures = rule.activity.pictures
    pictures.save("wide.png", pngOf(600, 300, PICTURE_COLOR))
    pictures.save("tall.png", pngOf(300, 900, PICTURE_COLOR))
    pictures.save("icon.png", pngOf(20, 20, PICTURE_COLOR))
    val (wide, tall, icon) = listOf("wide.png", "tall.png", "icon.png").map(PictureMarks::mark)
    val back = "An icon $icon in the text.<br>$tall<br>Finland, and one ${PictureMarks.mark("no")}"

    openReview(31) { seedDecks("Which country?<br>$wide", back, firstId = 31) }

    rule.waitUntil(20_000) { !pictureBounds().isEmpty }
    // 85% of the round screen's width is for text, and the picture is twice as wide as high.
    val shown = pictureBounds()
    assertTrue("$shown", shown.width() > rule.activity.resources.displayMetrics.widthPixels * 0.6)
    assertEquals(2f, shown.width().toFloat() / shown.height(), 0.1f)
    sweep.walk("picture-question")
    rule.onRoot().performTouchInput { click(center) }
    rule.waitUntil(20_000) { rule.activity.reviewSession?.isRevealed() == true }
    sweep.walk("picture-answer")
    assertTrue(nodes().any { "and one [picture]" in it.spokenLabel().orEmpty() })
    assertNoProblems()
    pictures.clear()
  }

  // Pictures made smaller are compressed, which changes the colour a little.
  private fun isPicture(pixel: Int): Boolean =
    listOf(Color::red, Color::green, Color::blue).all { channel ->
      abs(channel(pixel) - channel(PICTURE_COLOR)) < 8
    }

  private fun pictureBounds(): Rect {
    val image = rule.onRoot().captureToImage().asAndroidBitmap()
    val bounds = Rect()
    for (y in 0 until image.height) {
      for (x in 0 until image.width) {
        if (isPicture(image.getPixel(x, y))) bounds.union(Rect(x, y, x + 1, y + 1))
      }
    }
    return bounds
  }

  @Test
  fun `a long question ends above the hint`() {
    checkEndsAboveHint(deckId = 11, back = "A dog", hint = "Tap to show answer")
  }

  @Test
  fun `a long type-in question ends above the hint`() {
    val back = "<code id=typeans>dog</code>"
    checkEndsAboveHint(deckId = 21, back = back, hint = "Type, then tap to check")
  }

  @Test
  fun `no answer text shows between the grade buttons`() {
    // The grades are ordinary buttons below the answer at large sizes.
    if (fontScale > 1f) return
    openReview(1) { seedDecks() }
    rule.onRoot().performTouchInput { click(center) }
    repeat(4) {
      rule.waitForIdle()
      val image = rule.onRoot().captureToImage().asAndroidBitmap()
      val density = rule.density.density
      val pillTop =
        (image.height / 2 until image.height).first { y ->
          (0 until image.width / 3).any { x ->
            val pixel = image.getPixel(x, y)
            Color.red(pixel) > 35 && Color.green(pixel) < 30
          }
        }
      // One line may fade out below the top of the outer buttons, and nothing shows after it.
      val rows = (pillTop + 20 * density).toInt()..(pillTop + 28 * density).toInt()
      val columns =
        (image.width / 2 - 30 * density).toInt()..(image.width / 2 + 30 * density).toInt()
      val brightest = rows.maxOf { y -> columns.maxOf { x -> Color.red(image.getPixel(x, y)) } }
      assertTrue("text of brightness $brightest beside the buttons", brightest < 40)
      rule.onRoot().performTouchInput {
        swipe(Offset(centerX, height * 0.45f), Offset(centerX, height * 0.35f), 400)
      }
    }
  }

  @Test
  fun `the finished screen`() {
    rule.runOnUiThread {
      rule.activity.setContent {
        AnkiWearTheme {
          AppScaffold {
            FinishedScreenContent(
              summary = SessionSummary(128, 21, 14, 80, 13, 754_000L),
              reviewedToday = 128,
              outstandingCount = 128,
              transformSpec = rememberEdgeMorphSpec(),
              onBackToDecks = {},
              laterLine = "12 more at 14:35",
              next = PoolDeckSummary(1, LONG_NAME, 24, 0, null, totalCards = 50),
              onUndo = {},
              onLearnNewCards = {},
            )
          }
        }
      }
    }
    sweep.walk("finished")
    assertNoProblems()
  }

  private fun showServer(state: ServerSyncState) {
    val url = SyncServerUrl.parse("anki.example.org") as SyncServerUrl.Parsed.Valid
    rule.runOnUiThread {
      rule.activity.setContent {
        AnkiWearTheme {
          AppScaffold {
            SyncServerScreen(
              account = SyncAccount(url.url, "someone@example.org", "key"),
              syncState = state,
              lastSyncMillis = System.currentTimeMillis() - 300_000,
              signingIn = false,
              actions = SyncServerActions({ _, _, _ -> }, {}, {}, {}),
            )
          }
        }
      }
    }
    rule.waitForIdle()
  }

  /** TalkBack speaks a pane's title when the pane appears. */
  private fun assertAnnounced(start: String) {
    rule.waitForIdle()
    val panes = nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.PaneTitle) }
    assertTrue("announced: $panes", panes.any { it.startsWith(start) })
  }

  private fun openReview(deckId: Long, seed: () -> Unit) {
    seed()
    rule.runOnUiThread { rule.activity.selectDeck(deckId) }
    // The side is blank until the check for a phone-rendered image is done.
    rule.waitUntil(20_000) { rule.activity.vm.reviewSession != null && textNodes().isNotEmpty() }
  }

  private fun checkEndsAboveHint(deckId: Long, back: String, hint: String) {
    // The hint is an ordinary line of the card at large sizes.
    if (fontScale > 1f) return
    val front = "What is a domesticated descendant of the wolf called? ".repeat(5)
    openReview(deckId) { seedDecks(front, back, firstId = deckId) }
    sweep.walk("long-question-$deckId")
    val hintTop = nodes().first { it.spokenLabel() == hint }.boundsInRoot.top
    // Includes the type-in field below the question.
    val cardEnd = textNodes().maxOf { it.boundsInRoot.bottom }
    val gap = (hintTop - cardEnd) / rule.density.density
    assertTrue("the card ends ${gap}dp above the hint", gap >= SAFE_MARGIN.value)
    assertNoProblems()
  }

  private fun seedDecks(
    front: String = "el perro",
    back: String = "A dog is a domesticated descendant of the wolf. ".repeat(6),
    firstId: Long = 1,
  ) {
    val names =
      listOf("Japanese::$LONG_NAME", "Japanese::Kanji", "Note types", "Spanish", "Geography")
    names.forEachIndexed { index, name ->
      val deckId = firstId + index
      seededIds += deckId
      val card =
        WearosCard(
          id = deckId,
          noteId = deckId,
          ord = 0,
          front = front,
          back = back,
          buttonCount = 4,
          nextReviewTimes = listOf("1m", "6m", "1d", "4d"),
        )
      poolStoreBatch(
        WearosDueBatch(deckId, name, listOf(card), fetchedAtMs = System.currentTimeMillis()),
      )
    }
    rule.runOnUiThread { rule.activity.vm.loadDecks() }
    rule.waitUntil(20_000) { rule.activity.vm.cachedDecks.size >= names.size }
  }

  private fun nodes(unmerged: Boolean = false) =
    rule.topWindow(unmerged).fetchSemanticsNode().tree()

  private fun textNodes() =
    nodes(unmerged = true).filter { SemanticsActions.GetTextLayoutResult in it.config }

  private fun assertNoProblems() = assertEquals("", sweep.problems.joinToString("\n"))
}
