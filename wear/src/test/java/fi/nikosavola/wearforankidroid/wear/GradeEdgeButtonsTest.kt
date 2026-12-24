package fi.nikosavola.wearforankidroid.wear

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.MaterialTheme
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.wearos_core.WearosCard

/**
 * Drives the real [GradeEdgeButtons] composable under Robolectric to lock the tap-to-ease mapping.
 * The buttons have no per-pill click targets. A single pointerInput maps a tap's angle to a pill,
 * so these tests click at known horizontal fractions along the arc and assert the ease that fires.
 * [GradeSpecTest] covers the pure ease mapping and this covers the touch wiring on top of it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w200dp-h200dp-small-notlong-round-watch-xhdpi")
class GradeEdgeButtonsTest {
  @get:Rule val composeRule = createComposeRule()

  private fun card(buttonCount: Int, labels: List<String> = emptyList()) =
    WearosCard(
      id = 1,
      noteId = 1,
      ord = 0,
      front = "Q",
      back = "A",
      buttonCount = buttonCount,
      nextReviewTimes = labels,
    )

  /**
   * Renders the buttons in a fixed 200dp square and returns the last ease tapped (via the holder).
   */
  private fun setButtons(
    buttonCount: Int,
    enabled: Boolean = true,
    labels: List<String> = emptyList(),
    onGrade: (Int) -> Unit,
  ) {
    RuntimeEnvironment.setFontScale(1f)
    composeRule.setContent {
      MaterialTheme {
        Box(Modifier.size(200.dp).testTag("host")) {
          GradeEdgeButtons(
            card(buttonCount, labels),
            enabled = enabled,
            colored = true,
            onGrade = onGrade,
          )
        }
      }
    }
  }

  /** Tap the bottom strip (where the arc lives) at horizontal fraction [fx] of the width. */
  private fun tapAtFraction(fx: Float) {
    composeRule.onNodeWithTag("host").performTouchInput {
      click(Offset(width * fx, height * 0.85f))
    }
    composeRule.waitForIdle()
  }

  @Test
  fun fourButtonCard_mapsLeftToRightToAgainHardGoodEasy() {
    var graded: Int? = null
    setButtons(4) { graded = it }

    tapAtFraction(0.1f)
    assertEquals("far left -> Again", 1, graded)
    tapAtFraction(0.4f)
    assertEquals("second quarter -> Hard", 2, graded)
    tapAtFraction(0.6f)
    assertEquals("third quarter -> Good", 3, graded)
    tapAtFraction(0.9f)
    assertEquals("far right -> Easy", 4, graded)
  }

  @Test
  fun threeButtonCard_skipsHard_mapsToAgainGoodEasy() {
    var graded: Int? = null
    setButtons(3) { graded = it }

    tapAtFraction(0.1f)
    assertEquals("far left -> Again", 1, graded)
    tapAtFraction(0.5f)
    assertEquals("middle -> Good (no Hard on a 3-button card)", 3, graded)
    tapAtFraction(0.9f)
    assertEquals("far right -> Easy", 4, graded)
  }

  @Test
  fun edgesClampIntoRange_neverThrows() {
    var graded: Int? = null
    setButtons(4) { graded = it }
    tapAtFraction(0.001f)
    assertEquals(1, graded)
    tapAtFraction(0.999f)
    assertEquals(4, graded)
  }

  @Test
  fun accessibility_eachGradeIsAFocusableActivatableElement() {
    var graded: Int? = null
    setButtons(4) { graded = it }
    // TalkBack sees one labelled element per grade (the pointerInput strip alone is invisible to
    // it).
    listOf("Again", "Hard", "Good", "Easy").forEach {
      composeRule.onNodeWithContentDescription(it).assertExists()
    }
    // Activating one via its semantics onClick (what TalkBack invokes) grades that ease.
    composeRule
      .onNodeWithContentDescription("Good")
      .performSemanticsAction(SemanticsActions.OnClick)
    assertEquals(3, graded)
  }

  @Test
  fun labelledCard_readsEachGradeWithItsInterval() {
    setButtons(4, labels = listOf("1m", "6m", "4d", "7d")) {}
    // The intervals live on the pills, which are invisible to TalkBack, so the overlay carries
    // them.
    composeRule.onNodeWithContentDescription("Again, 1m").assertExists()
    composeRule.onNodeWithContentDescription("Good, 4d").assertExists()
    composeRule.onNodeWithContentDescription("Easy, 7d").assertExists()
  }

  @Test
  fun unlabelledCard_readsTheGradeNameAlone() {
    setButtons(4) {}
    composeRule.onNodeWithContentDescription("Good").assertExists()
    composeRule.onNodeWithContentDescription("Good, 4d").assertDoesNotExist()
  }

  @Test
  fun labelCountMismatch_readsTheGradeNameAlone() {
    // Fewer labels than buttons would mislabel the rest, so none of them are used.
    setButtons(4, labels = listOf("1m", "6m")) {}
    composeRule.onNodeWithContentDescription("Good").assertExists()
    composeRule.onNodeWithContentDescription("Again, 1m").assertDoesNotExist()
  }

  @Test
  fun tapOnTheAnswerAboveThePills_doesNotGrade() {
    var graded: Int? = null
    setButtons(4) { graded = it }
    // Low on the screen, but still inside the ring of pills.
    for (fx in listOf(0.35f, 0.5f, 0.65f)) {
      composeRule.onNodeWithTag("host").performTouchInput {
        click(Offset(width * fx, height * 0.62f))
      }
    }
    composeRule.waitForIdle()
    assertNull("a tap on the answer is not a grade", graded)
  }

  @Test
  @Config(qualifiers = "w227dp-h227dp-small-notlong-round-watch-xhdpi")
  fun everyTapOnAPill_gradesThatPill() {
    RuntimeEnvironment.setFontScale(1f)
    var graded: Int? = null
    composeRule.setContent {
      MaterialTheme {
        GradeEdgeButtons(
          card(4),
          enabled = true,
          colored = true,
          onGrade = { graded = it },
          modifier = Modifier.testTag("host"),
        )
      }
    }
    composeRule.waitForIdle()
    val bitmap = composeRule.onRoot().captureToImage().asAndroidBitmap()
    val fills =
      gradeSpecs(card(4)).map { it.color.copy(alpha = PILL_FILL_ALPHA).compositeOver(Color.Black) }
    val center = bitmap.width / 2f
    var tapped = 0
    for (degrees in -80..80 step 2) {
      val radians = Math.toRadians(degrees.toDouble())
      // Between the bezel and the label, where the fill is a flat color.
      val x = center + center * 0.975f * sin(radians).toFloat()
      val y = center + center * 0.975f * cos(radians).toFloat()
      val pixel = Color(bitmap.getPixel(x.toInt(), y.toInt()))
      val pill = fills.indexOfFirst {
        maxOf(abs(it.red - pixel.red), abs(it.green - pixel.green), abs(it.blue - pixel.blue)) <
          0.02f
      }
      if (pill < 0) continue
      graded = null
      composeRule.onNodeWithTag("host").performTouchInput { click(Offset(x, y)) }
      composeRule.waitForIdle()
      assertEquals("tap at $degrees degrees", pill + 1, graded)
      tapped++
    }
    assertTrue("expected taps on every pill, got $tapped", tapped > 40)
  }

  @Test
  fun disabled_tapsAreIgnored() {
    var graded: Int? = null
    setButtons(4, enabled = false) { graded = it }
    tapAtFraction(0.1f)
    tapAtFraction(0.9f)
    assertNull("no grade should fire while answering is disabled", graded)
  }

  @Test
  @Config(qualifiers = "w192dp-h192dp-small-notlong-round-watch-xhdpi")
  fun pillsStayOnTheBottomArcOfASmallRoundScreen() = assertPillsWithinBottomArc()

  @Test
  @Config(qualifiers = "w227dp-h227dp-small-notlong-round-watch-xhdpi")
  fun pillsStayOnTheBottomArcOfALargeRoundScreen() = assertPillsWithinBottomArc()

  private fun assertPillsWithinBottomArc() {
    RuntimeEnvironment.setFontScale(1f)
    composeRule.setContent {
      MaterialTheme {
        Box(Modifier.fillMaxSize()) {
          GradeEdgeButtons(
            card(4, listOf("1m", "6m", "1d", "4d")),
            enabled = true,
            colored = true,
            onGrade = {},
          )
        }
      }
    }
    composeRule.waitForIdle()
    val bitmap = composeRule.onRoot().captureToImage().asAndroidBitmap()
    val centerX = bitmap.width / 2f
    val centerY = bitmap.height / 2f
    var colored = 0
    for (y in 0 until bitmap.height) {
      for (x in 0 until bitmap.width) {
        val pixel = bitmap.getPixel(x, y)
        val r = pixel shr 16 and 0xff
        val g = pixel shr 8 and 0xff
        val b = pixel and 0xff
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        if (max <= 30 || max - min <= 0.35f * max) continue
        colored++
        val dx = x + 0.5f - centerX
        val dy = y + 0.5f - centerY
        val distance = hypot(dx, dy)
        val angle = Math.toDegrees(atan2(dx, dy).toDouble())
        assertTrue("pill pixel at ($x, $y) is outside the screen", distance <= centerX + 0.5f)
        assertTrue("pill pixel at ($x, $y) is $angle deg from the bottom", abs(angle) <= 89.0)
      }
    }
    assertTrue("expected colored grade pills", colored > 0)
  }

  @Test
  fun swipeStartingOverTheStrip_scrollsTheCardUnderneathWithoutGrading() {
    var graded: Int? = null
    val scroll = ScrollState(0)
    composeRule.setContent {
      MaterialTheme {
        Box(Modifier.size(200.dp).testTag("host")) {
          Column(Modifier.fillMaxSize().verticalScroll(scroll)) { Spacer(Modifier.height(1000.dp)) }
          GradeEdgeButtons(card(4), enabled = true, colored = true, onGrade = { graded = it })
        }
      }
    }
    composeRule.onNodeWithTag("host").performTouchInput {
      swipeUp(startY = height * 0.85f, endY = height * 0.2f)
    }
    composeRule.waitForIdle()
    assertTrue("the answer scrolled", scroll.value > 0)
    assertNull("a drag is not a grade", graded)

    // A plain tap on the strip still grades with the scrollable sibling underneath.
    tapAtFraction(0.6f)
    assertEquals(3, graded)
  }
}
