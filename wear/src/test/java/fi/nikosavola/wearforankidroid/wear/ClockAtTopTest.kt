package fi.nikosavola.wearforankidroid.wear

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The list screens' clock is there at rest and gone, for good, once the list has scrolled. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ClockAtTopTest {
  @get:Rule val composeRule = createComposeRule()

  @Test
  @Config(qualifiers = "w192dp-h192dp-small-notlong-round-watch-xhdpi")
  fun `the clock leaves a scrolled list on a small screen`() = assertClockLeavesWithTheTop()

  @Test
  @Config(qualifiers = "w227dp-h227dp-small-notlong-round-watch-xhdpi")
  fun `the clock leaves a scrolled list on a large screen`() = assertClockLeavesWithTheTop()

  private fun assertClockLeavesWithTheTop() {
    lateinit var state: TransformingLazyColumnState
    composeRule.setContent {
      MaterialTheme {
        AppScaffold {
          state = rememberTransformingLazyColumnState()
          ScreenScaffold(scrollState = state, timeText = clockAtTop(state)) { padding ->
            TransformingLazyColumn(
              state = state,
              contentPadding = padding,
              modifier = Modifier.fillMaxSize().testTag("list"),
            ) {
              items(20) { Spacer(Modifier.height(40.dp)) }
            }
          }
        }
      }
    }
    assertTrue("no clock at rest", clockShown())
    composeRule.onNodeWithTag("list").performTouchInput { swipeUp() }
    // Past the delay after which the scaffold brings its own clock back.
    composeRule.mainClock.advanceTimeBy(5_000)
    composeRule.waitForIdle()
    assertTrue("the list did not scroll", state.canScrollBackward)
    assertFalse("the clock came back over the list", clockShown())
  }

  /** The rows are blank, so anything lit at the top is the clock. */
  private fun clockShown(): Boolean {
    composeRule.waitForIdle()
    val image = composeRule.onRoot().captureToImage().asAndroidBitmap()
    val center = image.width / 2
    return (0 until image.height / 8).any { y ->
      (center - center / 4 until center + center / 4).any { x ->
        Color(image.getPixel(x, y)).luminance() > 0.3f
      }
    }
  }
}
