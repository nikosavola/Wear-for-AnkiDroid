package fi.nikosavola.wearforankidroid.wear

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import kotlin.math.hypot
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val LARGE_FONT_SCALE = 1.3f
private const val APP_TITLE = "Wear for AnkiDroid"

/**
 * The picker's title is the first line under the clock, where a round screen's chord is narrowest.
 * At the largest system font size it has to wrap inside the bezel rather than run past the edge.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WelcomeTitleLayoutTest {
  @get:Rule(order = 0)
  val environment: ExternalResource =
    object : ExternalResource() {
      override fun before() {
        RuntimeEnvironment.setFontScale(LARGE_FONT_SCALE)
        WorkManagerTestInitHelper.initializeTestWorkManager(
          ApplicationProvider.getApplicationContext(),
        )
      }
    }

  @get:Rule(order = 1) val rule = createAndroidComposeRule<MainActivity>()

  @Test
  @Config(qualifiers = "w192dp-h192dp-small-notlong-round-watch-xhdpi")
  fun `the title clears a small round screen at the largest system font`() =
    assertTitleInsideScreen()

  @Test
  @Config(qualifiers = "w227dp-h227dp-small-notlong-round-watch-xhdpi")
  fun `the title clears a large round screen at the largest system font`() =
    assertTitleInsideScreen()

  private fun assertTitleInsideScreen() {
    val node = rule.onNode(hasText(APP_TITLE)).fetchSemanticsNode()
    val layouts = mutableListOf<TextLayoutResult>()
    node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
    val layout = layouts.single()
    val density = node.layoutInfo.density.density
    val screen = RuntimeEnvironment.getApplication().resources.configuration.screenWidthDp
    val center = screen * density / 2
    val capHeight = layout.layoutInput.style.fontSize.value * density * 0.75f

    repeat(layout.lineCount) { line ->
      val y = node.positionInRoot.y + layout.getLineBaseline(line) - capHeight
      for (x in listOf(layout.getLineLeft(line), layout.getLineRight(line))) {
        val distance = hypot(node.positionInRoot.x + x - center, y - center)
        assertTrue(
          "line $line reaches $distance px, the screen ends at $center px",
          distance <= center,
        )
      }
    }
  }
}
