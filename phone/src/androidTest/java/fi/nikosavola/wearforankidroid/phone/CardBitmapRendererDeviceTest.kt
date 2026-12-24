package fi.nikosavola.wearforankidroid.phone

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Needs a real WebView, so it runs on a device. It touches neither AnkiDroid nor the Data Layer.
 */
@RunWith(AndroidJUnit4::class)
class CardBitmapRendererDeviceTest {
  private val renderer =
    CardBitmapRenderer(InstrumentationRegistry.getInstrumentation().targetContext)

  private fun render(textZoom: Int): Bitmap = runBlocking {
    val html = """<div style="border-top: 1px solid red">Lyon is the third largest city</div>"""
    val png = requireNotNull(renderer.render(html, textZoom = textZoom))
    BitmapFactory.decodeByteArray(png, 0, png.size)
  }

  private fun Bitmap.litPixels(): Int {
    val pixels = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }
    return pixels.count { Color.alpha(it) > 128 }
  }

  @Test
  fun aLargerTextSizeDrawsLargerTextInTheSameWidth() {
    val normal = render(textZoom = 100)
    val large = render(textZoom = 160)
    assertTrue("nothing was drawn", normal.litPixels() > 100)
    assertTrue("width changed", normal.width == large.width)
    assertTrue("text did not wrap onto more lines", large.height > normal.height)
    assertTrue("text did not grow", large.litPixels() > normal.litPixels() * 1.5)
  }
}
