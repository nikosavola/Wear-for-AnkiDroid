package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CardBitmapsTest {
  private val context = ApplicationProvider.getApplicationContext<Context>()

  @After fun clear() = CardBitmaps.clear()

  @Test
  fun `a side without an image is only looked up once`() {
    assertNull(CardBitmaps.cached(1, "back"))
    CardBitmaps.prefetch(context, listOf(1), 100)
    assertEquals(SideImage.None, CardBitmaps.cached(1, "back"))
  }

  @Test
  fun `an image that arrives later is looked up again`() {
    CardBitmaps.prefetch(context, listOf(1), 100)
    CardBitmaps.evict(1, "back")
    assertNull(CardBitmaps.cached(1, "back"))
  }
}
