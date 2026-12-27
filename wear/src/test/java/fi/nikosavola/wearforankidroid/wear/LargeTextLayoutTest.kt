package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

private const val ANSWER = "This is a demo deck."

// Antialiasing and rounding at item edges.
private const val TOLERANCE_PX = 3f

/** Text and controls must not overlap at any system font size or in-app text size (WO-V1). */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LargeTextLayoutTest(
  private val screenDp: Int,
  private val systemScale: Float,
  private val cardScale: Float,
) {
  companion object {
    @JvmStatic
    @ParameterizedRobolectricTestRunner.Parameters(name = "{0}dp, system {1}, card {2}")
    fun sizes(): List<Array<Any>> =
      listOf(192, 227).flatMap { screen ->
        listOf(
          arrayOf(screen, 1f, 1f),
          arrayOf(screen, 1.15f, 1f),
          arrayOf(screen, 1.3f, 1f),
          arrayOf(screen, 1.5f, 1f),
          arrayOf(screen, 1f, 1.8f),
        )
      }
  }

  @get:Rule(order = 0)
  val environment: ExternalResource =
    object : ExternalResource() {
      override fun before() {
        RuntimeEnvironment.setQualifiers(
          "w${screenDp}dp-h${screenDp}dp-small-notlong-round-watch-xhdpi",
        )
        RuntimeEnvironment.setFontScale(systemScale)
        val context = ApplicationProvider.getApplicationContext<Context>()
        WatchSettings.setFontScale(context, cardScale)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
      }
    }

  @get:Rule(order = 1) val rule = createAndroidComposeRule<MainActivity>()

  @Test
  fun `settings rows never overlap while scrolling`() {
    rule.runOnUiThread { rule.activity.pushScreen(WatchScreen.Settings) }
    repeat(12) {
      rule.waitForIdle()
      assertNoOverlap()
      rule.onRoot().performTouchInput { swipeUp(height * 0.75f, height * 0.4f, 600) }
    }
  }

  @Test
  fun `large text puts the grades below the answer`() {
    rule.runOnUiThread { rule.activity.loadDemoDeck() }
    rule.waitUntil(20_000) { rule.activity.vm.cachedDecks.isNotEmpty() }
    rule.runOnUiThread { rule.activity.selectDeck(DEMO_DECK_ID) }
    rule.waitUntil(20_000) { rule.activity.reviewSession != null }
    rule.runOnUiThread { rule.activity.pushScreen(WatchScreen.Review) }
    rule.waitUntil(20_000) {
      rule.onAllNodesWithText("Welcome!").fetchSemanticsNodes().isNotEmpty()
    }
    rule.onRoot().performTouchInput { click(center) }
    rule.waitUntil(20_000) { rule.onAllNodesWithText(ANSWER).fetchSemanticsNodes().isNotEmpty() }

    val again = rule.onAllNodes(hasText("Again") and hasClickAction()).fetchSemanticsNodes()
    if (systemScale == 1f && cardScale == 1f) {
      assertTrue("the default size keeps the curved buttons", again.isEmpty())
      return
    }
    val answer = rule.onNodeWithText(ANSWER).fetchSemanticsNode()
    assertTrue(again.single().positionInRoot.y >= answer.positionInRoot.y + answer.size.height)

    rule
      .onNode(hasText("Good") and hasClickAction())
      .performScrollTo()
      .performSemanticsAction(
        SemanticsActions.OnClick,
      )
    rule.waitUntil(20_000) { rule.activity.reviewSession?.getProgressString() == "1/5" }
  }

  @Test
  fun `the phone failure message shows in full`() {
    rule.mainClock.autoAdvance = false
    rule.runOnUiThread { rule.activity.phoneFailure = "Phone not connected" }
    rule.mainClock.advanceTimeBy(800)
    val layouts = mutableListOf<TextLayoutResult>()
    rule
      .onNodeWithText("Phone not connected")
      .fetchSemanticsNode()
      .config[SemanticsActions.GetTextLayoutResult]
      .action
      ?.invoke(layouts)
    assertFalse(layouts.single().hasVisualOverflow)
  }

  private fun assertNoOverlap() {
    val height = rule.onRoot().fetchSemanticsNode().size.height
    val edge = height * 0.08f
    val texts =
      rule
        .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
        .fetchSemanticsNodes()
        .map { it.config.getOrNull(SemanticsProperties.Text).toString() to it.boundsInRoot }
        .filter { (_, bounds) -> bounds.height > 0f }
        // A row at the very edge has faded out and shrinks into the one after it.
        .filter { (_, bounds) -> bounds.center.y in edge..height - edge }
    for (i in texts.indices) {
      for (j in i + 1 until texts.size) {
        val shared: Rect = texts[i].second.intersect(texts[j].second)
        assertTrue(
          "${texts[i]} overlaps ${texts[j]}",
          shared.width <= TOLERANCE_PX || shared.height <= TOLERANCE_PX,
        )
      }
    }
  }
}
