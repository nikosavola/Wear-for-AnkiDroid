package fi.nikosavola.wearforankidroid.wear

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

/** The grade pill text (13sp names, 12sp intervals) must clear WCAG 4.5:1 on its own fill. */
class GradeContrastTest {
  private fun contrast(a: Color, b: Color): Double {
    val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
    return (hi + 0.05) / (lo + 0.05)
  }

  @Test
  fun everyGradeColorIsLegibleOnItsPill() {
    for (spec in gradeSpecs(4)) {
      val fill = spec.color.copy(alpha = PILL_FILL_ALPHA).compositeOver(Color.Black)
      val ratio = contrast(spec.color, fill)
      assertTrue("${spec.text} is ${"%.2f".format(ratio)}:1", ratio >= 4.5)
    }
  }
}
