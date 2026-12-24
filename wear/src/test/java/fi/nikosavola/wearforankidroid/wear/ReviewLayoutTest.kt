package fi.nikosavola.wearforankidroid.wear

import android.graphics.Bitmap
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.wear.compose.foundation.CurvedTextStyle
import androidx.wear.compose.material3.MaterialTheme
import java.io.File
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.wearos_core.ReviewSession
import uniffi.wearos_core.initDatabase

private const val QUESTION = "How do you read a long answer on a round watch face?"

// Progress ring inset plus stroke.
private const val RING_DP = 6f

// Luminance that tells the ring's dark track from the black background.
private const val RING_VISIBLE = 0.01f

// Matches the font size in the screenshot of a Play rejection.
private const val LARGE_FONT_SCALE = 1.3f

/** Play rejects a Wear app whose text is cut off by the round screen edge. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReviewLayoutTest {
  @get:Rule val composeRule = createComposeRule()

  @get:Rule val tempFolder = TemporaryFolder()

  @Test
  @Config(qualifiers = "w192dp-h192dp-small-notlong-round-watch-xhdpi")
  fun `the question clears a small round screen`() {
    RuntimeEnvironment.setFontScale(1f)
    assertQuestionInsideRing()
  }

  @Test
  @Config(qualifiers = "w227dp-h227dp-small-notlong-round-watch-xhdpi")
  fun `the question clears a large round screen`() {
    RuntimeEnvironment.setFontScale(1f)
    assertQuestionInsideRing()
  }

  @Test
  @Config(qualifiers = "w192dp-h192dp-small-notlong-round-watch-xhdpi")
  fun `a long question clears a small round screen at a large system font`() {
    RuntimeEnvironment.setFontScale(LARGE_FONT_SCALE)
    assertQuestionInsideRing()
  }

  @Test
  @Config(qualifiers = "w227dp-h227dp-small-notlong-round-watch-xhdpi")
  fun `a long question clears a large round screen at a large system font`() {
    RuntimeEnvironment.setFontScale(LARGE_FONT_SCALE)
    assertQuestionInsideRing()
  }

  @Test
  @Config(qualifiers = "w227dp-h227dp-small-notlong-round-watch-xhdpi")
  fun `the ring leaves the top free for the clock`() {
    RuntimeEnvironment.setFontScale(1f)
    showAnswer(clockShown = true)
    val image = screenshot()
    for (degrees in -12..12 step 4) {
      assertTrue(
        "ring drawn $degrees degrees from the top",
        image.brightnessAt(degrees, 4f) < RING_VISIBLE,
      )
    }
    assertTrue("the ring is gone at the side", image.brightnessAt(-90, 4f) > RING_VISIBLE)
  }

  @Test
  @Config(qualifiers = "w192dp-h192dp-small-notlong-round-watch-xhdpi")
  fun `the ring is whole beside the clock on a small screen`() {
    RuntimeEnvironment.setFontScale(1f)
    showAnswer(clockShown = true)
    val image = screenshot()
    for (degrees in listOf(-80, -60, -45, -30, 30, 45, 60, 80)) {
      assertTrue("no ring at $degrees degrees", image.brightnessAt(degrees, 4f) > RING_VISIBLE)
    }
  }

  @Test
  @Config(qualifiers = "w227dp-h227dp-small-notlong-round-watch-xhdpi")
  fun `the ring is closed when the clock is hidden`() {
    RuntimeEnvironment.setFontScale(1f)
    showAnswer(clockShown = false)
    assertTrue(screenshot().brightnessAt(4, 4f) > RING_VISIBLE)
  }

  @Test
  @Config(qualifiers = "w227dp-h227dp-small-notlong-round-watch-xhdpi")
  fun `scrolled text fades out before the ring`() {
    RuntimeEnvironment.setFontScale(1f)
    val scroll = ScrollState(0)
    showAnswer(clockShown = true, back = "MMMM ".repeat(200), scrollState = scroll)
    composeRule.runOnIdle { runBlocking { scroll.scrollTo(400) } }
    val image = screenshot()
    for (degrees in -90..90) {
      val brightness = image.brightnessAt(degrees, RING_DP + 1.5f)
      assertTrue("text at $degrees degrees: $brightness", brightness < 0.15f)
    }
    val center = image.width / 2
    val lit = (0 until image.width).count { Color(image.getPixel(it, center)).luminance() > 0.5f }
    assertTrue("the text itself is still readable", lit > 20)
  }

  @Test
  @Config(qualifiers = "w192dp-h192dp-small-notlong-round-watch-xhdpi")
  fun `an answer too long for the screen starts where the question did`() {
    RuntimeEnvironment.setFontScale(1f)
    val scroll = ScrollState(0)
    val back = "MMMM ".repeat(60)
    showAnswer(clockShown = true, back = back, scrollState = scroll)
    val questionRest = topOf(QUESTION) + scroll.value
    assertEquals(questionRest, topOf(back), 1f)
  }

  @Test
  @Config(qualifiers = "w192dp-h192dp-small-notlong-round-watch-xhdpi")
  fun `an answer of a few lines is whole above the grades`() {
    RuntimeEnvironment.setFontScale(1f)
    val back = "It takes a line or two."
    showAnswer(clockShown = true, back = back)
    val node = composeRule.onNode(hasText(back)).fetchSemanticsNode()
    val pillTop = 96 * node.layoutInfo.density.density
    assertTrue(node.positionInRoot.y + node.size.height <= pillTop + 1)
  }

  @Test
  @Config(qualifiers = "w192dp-h192dp-small-notlong-round-watch-xhdpi")
  fun `a card that fits stays where it is`() {
    RuntimeEnvironment.setFontScale(1f)
    val scroll = ScrollState(0)
    showAnswer(clockShown = true, front = "Dog", back = "Koira", scrollState = scroll)
    composeRule.waitForIdle()
    assertEquals(0, scroll.value)
  }

  private fun topOf(text: String): Float =
    composeRule.onNode(hasText(text)).fetchSemanticsNode().positionInRoot.y

  private fun screenshot(): Bitmap {
    composeRule.waitForIdle()
    return composeRule.onRoot().captureToImage().asAndroidBitmap()
  }

  /** Luminance [degrees] clockwise from the top, [insetDp] in from the bezel. */
  private fun Bitmap.brightnessAt(degrees: Int, insetDp: Float): Float {
    val density = RuntimeEnvironment.getApplication().resources.displayMetrics.density
    val radius = width / 2f - insetDp * density
    val radians = Math.toRadians(degrees.toDouble())
    val x = width / 2f + radius * sin(radians).toFloat()
    val y = height / 2f - radius * cos(radians).toFloat()
    return Color(getPixel(x.toInt(), y.toInt())).luminance()
  }

  private fun showAnswer(
    clockShown: Boolean,
    front: String = QUESTION,
    back: String = "Scroll.",
    scrollState: ScrollState = ScrollState(0),
  ) {
    val dir = tempFolder.newFolder()
    initDatabase(File(dir, BUFFER_DB_NAME).absolutePath)
    installDemoDeck(dir)
    val session =
      requireNotNull(ReviewSession.fromPool(DEMO_DECK_ID, System.currentTimeMillis(), 0))
    val card = requireNotNull(session.getCurrentCard())
    composeRule.setContent {
      MaterialTheme {
        Box(Modifier.fillMaxSize()) {
          ReviewAnswer(
            session,
            card,
            displayFront = front,
            displayBack = back,
            spokenFront = front,
            spokenBack = back,
            scrollState = scrollState,
            cardStartTime = 0L,
            gradeEnabled = true,
            fontScale = 1f,
            cardFont = WatchSettings.CardFont.DEFAULT,
            curvedStyle = CurvedTextStyle(MaterialTheme.typography.labelSmall),
            suppressBackImage = false,
            coloredButtons = true,
            showProgress = true,
            clockShown = clockShown,
            progressTrigger = 0,
            onGrade = { _, _ -> },
          )
        }
      }
    }
  }

  private fun assertQuestionInsideRing() {
    val scroll = ScrollState(0)
    showAnswer(clockShown = true, scrollState = scroll)
    composeRule.runOnIdle { runBlocking { scroll.scrollTo(0) } }
    val node = composeRule.onNode(hasText(QUESTION)).fetchSemanticsNode()
    val layouts = mutableListOf<TextLayoutResult>()
    node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
    val layout = layouts.single()
    val density = node.layoutInfo.density.density
    val screen = RuntimeEnvironment.getApplication().resources.configuration.screenWidthDp
    val center = screen * density / 2
    val limit = center - RING_DP * density
    val capHeight = layout.layoutInput.style.fontSize.value * density * 0.75f

    repeat(layout.lineCount) { line ->
      val y = node.positionInRoot.y + layout.getLineBaseline(line) - capHeight
      for (x in listOf(layout.getLineLeft(line), layout.getLineRight(line))) {
        val distance = hypot(node.positionInRoot.x + x - center, y - center)
        assertTrue("line $line reaches $distance px, the ring starts at $limit", distance <= limit)
      }
    }
  }
}
