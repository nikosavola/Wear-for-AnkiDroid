package fi.nikosavola.wearforankidroid.wear

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class TextScaleTest {
  @Test
  fun `the phone is told the system and app text sizes combined`() {
    val context = RuntimeEnvironment.getApplication()
    RuntimeEnvironment.setFontScale(1f)
    assertEquals(100, textScalePercent(context))
    RuntimeEnvironment.setFontScale(1.24f)
    WatchSettings.setFontScale(context, 1.6f)
    assertEquals(198, textScalePercent(context))
  }
}
