package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.compose.setContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import androidx.wear.compose.material3.AppScaffold
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.File
import kotlin.math.hypot
import kotlin.math.roundToInt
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
import uniffi.wearos_core.SessionSummary
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.poolForgetDecks
import uniffi.wearos_core.poolStoreBatch

private const val MIN_TARGET_DP = 48f

// Rows outside the middle half may be on their way off the screen while a list is scrolled.
private const val EDGE_BAND = 0.25f
private const val MAX_SWIPES = 60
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

  private val problems = sortedSetOf<String>()
  private val seededIds = mutableListOf<Long>()

  // The other suites in this JVM share the pool.
  @After
  fun forgetDecks() {
    poolForgetDecks(seededIds)
  }

  @Test
  fun `the empty deck list`() {
    walk("empty")
    assertNoProblems()
  }

  @Test
  fun `the prompt to install the phone app`() {
    rule.runOnUiThread { rule.activity.phoneCompanionPresent = false }
    walk("no-companion")
    assertNoProblems()
  }

  @Test
  fun `the deck lists`() {
    seedDecks()
    walk("decks")
    rule.runOnUiThread { rule.activity.pushScreen(WatchScreen.Decks("Japanese")) }
    walk("folder")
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
    walk("menu")
    assertNoProblems()
  }

  @Test
  fun `the settings`() {
    rule.runOnUiThread { rule.activity.pushScreen(WatchScreen.Settings) }
    rule.waitForIdle()
    val medium = nodes().first { it.label() == "Medium" }
    assertEquals(Role.RadioButton, medium.config.getOrNull(SemanticsProperties.Role))
    walk("settings")
    assertNoProblems()
  }

  @Test
  fun `the deck screen`() {
    seedDecks()
    rule.runOnUiThread {
      rule.activity.selectDeck(1)
      rule.activity.outstandingAnswersCount = 12
      rule.activity.outstandingOldestSecs = 3 * 86_400L
      rule.activity.reviewedToday = 34
    }
    rule.waitUntil(5_000) { rule.activity.vm.reviewSession != null }
    walk("deck")
    assertNoProblems()
  }

  @Test
  fun `both sides of a card`() {
    seedDecks()
    rule.runOnUiThread { rule.activity.selectDeck(1) }
    rule.waitUntil(5_000) { rule.activity.vm.reviewSession != null }
    rule.runOnUiThread { rule.activity.pushScreen(WatchScreen.Review) }
    assertAnnounced("el perro")
    walk("question")
    rule.onRoot().performTouchInput { click(center) }
    assertAnnounced("A dog is")
    walk("answer")
    assertNoProblems()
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
              onSyncAndBack = {},
              learningLater = 12,
              learningDueInMinutes = 5,
            )
          }
        }
      }
    }
    walk("finished")
    assertNoProblems()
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
    rule.waitUntil(5_000) { rule.activity.vm.reviewSession != null }
    rule.runOnUiThread { rule.activity.pushScreen(WatchScreen.Review) }
    rule.waitForIdle()
  }

  private fun checkEndsAboveHint(deckId: Long, back: String, hint: String) {
    // The hint is an ordinary line of the card at large sizes.
    if (fontScale > 1f) return
    val front = "What is a domesticated descendant of the wolf called? ".repeat(5)
    openReview(deckId) { seedDecks(front, back, firstId = deckId) }
    walk("long-question-$deckId")
    val hintTop = nodes().first { it.label() == hint }.boundsInRoot.top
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
    rule.waitUntil(5_000) { rule.activity.vm.cachedDecks.size >= names.size }
  }

  /** Scrolls [screen] from top to bottom in small steps, checking and saving each one. */
  private fun walk(screen: String) {
    rule.waitForIdle()
    var previous: List<Offset>? = null
    for (step in 0..MAX_SWIPES) {
      val positions = textNodes().map { it.positionInRoot }
      val atEnd = positions == previous
      check(screen, atTop = step == 0, atEnd = atEnd)
      if (atEnd) return
      // For a dialog, Robolectric captures the app behind it.
      if (nodes().none { SemanticsProperties.IsDialog in it.config }) {
        save(topWindow().captureToImage().asAndroidBitmap(), "$screen-%02d".format(step))
      }
      previous = positions
      topWindow().performTouchInput {
        swipe(Offset(centerX, height * 0.6f), Offset(centerX, height * 0.35f), 400)
      }
      rule.waitForIdle()
    }
    problems += "$screen: still scrolling after $MAX_SWIPES swipes"
  }

  private fun SemanticsNode.tree(): List<SemanticsNode> =
    listOf(this) + children.flatMap { it.tree() }

  /** The window on top: an open dialog, or the app itself. */
  private fun topWindow(unmerged: Boolean = false): SemanticsNodeInteraction {
    val roots = rule.onAllNodes(isRoot(), unmerged)
    val dialog =
      roots.fetchSemanticsNodes().indexOfFirst { root ->
        root.tree().any { SemanticsProperties.IsDialog in it.config }
      }
    return roots[dialog.coerceAtLeast(0)]
  }

  private fun nodes(unmerged: Boolean = false) = topWindow(unmerged).fetchSemanticsNode().tree()

  private fun textNodes() =
    nodes(unmerged = true).filter { SemanticsActions.GetTextLayoutResult in it.config }

  private fun check(screen: String, atTop: Boolean, atEnd: Boolean) {
    for (node in textNodes()) checkMargins(screen, node, atTop, atEnd)
    val nodes = nodes()
    for (node in nodes) if (SemanticsActions.OnClick in node.config) checkControl(screen, node)
    checkCovered(screen, nodes)
  }

  private fun checkMargins(screen: String, node: SemanticsNode, atTop: Boolean, atEnd: Boolean) {
    val layouts = mutableListOf<TextLayoutResult>()
    node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
    val layout = layouts.singleOrNull() ?: return
    val coordinates = node.layoutInfo.coordinates
    val radius = coordinates.findRootCoordinates().size.width / 2f
    val density = node.layoutInfo.density.density
    val capHeight = layout.layoutInput.style.fontSize.value * density * fontScale * 0.72f
    val band =
      (if (atTop) 0f else EDGE_BAND) * 2 * radius..(1 - if (atEnd) 0f else EDGE_BAND) * 2 * radius

    repeat(layout.lineCount) { line ->
      val baseline = layout.getLineBaseline(line)
      val corners =
        listOf(layout.getLineLeft(line), layout.getLineRight(line)).flatMap { x ->
          listOf(baseline - capHeight, baseline).map { coordinates.localToRoot(Offset(x, it)) }
        }
      if (corners.any { it.y !in band }) return@repeat
      val clearance = radius - corners.maxOf { hypot(it.x - radius, it.y - radius) }
      if (clearance < SAFE_MARGIN.value * density) {
        val text = layout.layoutInput.text.text
        val shown = text.substring(layout.getLineStart(line), layout.getLineEnd(line)).trim()
        problems += "$screen: \"$shown\" is ${(clearance / density).roundToInt()}dp from the edge"
      }
    }
  }

  private fun checkControl(screen: String, node: SemanticsNode) {
    val label = node.label()
    if (label == null) problems += "$screen: a control has no spoken label"
    val density = node.layoutInfo.density.density
    val size = node.touchBoundsInRoot
    // A row leaving the screen is clipped, so only whole ones are measured.
    val bounds = node.layoutInfo.coordinates.boundsInRoot()
    val whole = bounds.height >= node.size.height - 1 && bounds.top > 0
    if (whole && minOf(size.width, size.height) / density < MIN_TARGET_DP - 1) {
      problems +=
        "$screen: \"$label\" is ${(size.width / density).roundToInt()}x" +
          "${(size.height / density).roundToInt()}dp"
    }
  }

  /** Android hides an element from screen readers when a later one with a label covers it. */
  private fun checkCovered(screen: String, nodes: List<SemanticsNode>) {
    val labelled = nodes.filter { it.label() != null && !it.boundsInRoot.isEmpty }
    labelled.forEachIndexed { index, node ->
      val own = node.tree().map { it.id }
      labelled
        .drop(index + 1)
        .filter { it.id !in own && it.boundsInRoot.covers(node.boundsInRoot) }
        .forEach { problems += "$screen: \"${it.label()}\" hides \"${node.label()}\"" }
    }
  }

  private fun Rect.covers(other: Rect) =
    left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom

  private fun SemanticsNode.label(): String? =
    (config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
        ?: config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text })
      ?.takeIf { it.isNotBlank() }

  private fun save(image: Bitmap, name: String) {
    val dir = File("build/screen-sweep/${screenDp}dp-font$fontScale").apply { mkdirs() }
    File(dir, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
  }

  private fun assertNoProblems() = assertEquals("", problems.joinToString("\n"))
}
