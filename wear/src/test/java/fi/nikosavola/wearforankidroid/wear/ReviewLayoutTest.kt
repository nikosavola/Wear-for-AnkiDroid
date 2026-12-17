package fi.nikosavola.wearforankidroid.wear

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.wear.compose.foundation.CurvedTextStyle
import androidx.wear.compose.material3.MaterialTheme
import java.io.File
import kotlin.math.hypot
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

// Wear OS's largest system font size, the one Play's reviewer checks.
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
  fun `a long question clears a small round screen at the largest system font`() {
    RuntimeEnvironment.setFontScale(LARGE_FONT_SCALE)
    assertQuestionInsideRing()
  }

  @Test
  @Config(qualifiers = "w227dp-h227dp-small-notlong-round-watch-xhdpi")
  fun `a long question clears a large round screen at the largest system font`() {
    RuntimeEnvironment.setFontScale(LARGE_FONT_SCALE)
    assertQuestionInsideRing()
  }

  private fun assertQuestionInsideRing() {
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
            displayFront = QUESTION,
            displayBack = "Scroll.",
            spokenFront = QUESTION,
            spokenBack = "Scroll.",
            scrollState = ScrollState(0),
            cardStartTime = 0L,
            gradeEnabled = true,
            fontScale = 1f,
            cardFont = WatchSettings.CardFont.DEFAULT,
            curvedStyle = CurvedTextStyle(MaterialTheme.typography.labelSmall),
            suppressBackImage = false,
            coloredButtons = true,
            showProgress = true,
            progressTrigger = 0,
            onGrade = { _, _ -> },
          )
        }
      }
    }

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
