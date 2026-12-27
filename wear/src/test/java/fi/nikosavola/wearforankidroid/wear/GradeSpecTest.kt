package fi.nikosavola.wearforankidroid.wear

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure checks of the Anki 3-vs-4-button ease mapping, with no Compose or Android. */
class GradeSpecTest {
  @Test
  fun threeButtonCard_dropsHard_usesEases1_3_4() {
    val specs = gradeSpecs(3)
    assertEquals(listOf("Again", "Good", "Easy"), specs.map { it.text })
    assertEquals(listOf(1, 3, 4), specs.map { it.ease })
  }

  @Test
  fun fourButtonCard_includesHard_usesEases1_2_3_4() {
    val specs = gradeSpecs(4)
    assertEquals(listOf("Again", "Hard", "Good", "Easy"), specs.map { it.text })
    assertEquals(listOf(1, 2, 3, 4), specs.map { it.ease })
  }
}
