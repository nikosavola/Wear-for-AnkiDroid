package fi.nikosavola.wearforankidroid.wear

import androidx.compose.ui.graphics.Color

private const val EASE_HARD = 2
internal const val EASE_GOOD = 3

/** A grade button: its label, color, and the Anki ease it answers with. */
data class GradeSpec(val text: String, val color: Color, val ease: Int)

private val GRADES =
  listOf(
    GradeSpec("Again", Color(0xFFEF5350), 1),
    GradeSpec("Hard", Color(0xFFFFA726), EASE_HARD),
    GradeSpec("Good", Color(0xFF66BB6A), EASE_GOOD),
    GradeSpec("Easy", Color(0xFF42A5F5), 4),
  )

/** The grades of a card. One with three buttons, new or in learning, has no Hard. */
fun gradeSpecs(buttonCount: Int): List<GradeSpec> =
  if (buttonCount == 3) GRADES.filter { it.ease != EASE_HARD } else GRADES
