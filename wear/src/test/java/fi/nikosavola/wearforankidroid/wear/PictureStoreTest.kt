package fi.nikosavola.wearforankidroid.wear

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

internal fun pngOf(width: Int, height: Int, color: Int = Color.BLUE): ByteArray =
  ByteArrayOutputStream()
    .also {
      val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
      bitmap.eraseColor(color)
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
    }
    .toByteArray()

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PictureStoreTest {
  @get:Rule val folder = TemporaryFolder()

  private val directory by lazy { File(folder.root, "pictures") }
  private val store by lazy { PictureStore(directory, maxWidth = 450) }

  private fun sizeOf(name: String): Pair<Int, Int>? =
    (PictureStore(directory, maxWidth = 450).load(name) as? SideImage.Ready)?.bitmap?.let {
      it.width to it.height
    }

  @Test
  fun `large pictures are kept at the size of the screen, small ones as they are`() {
    store.save("photo.png", pngOf(1800, 1200))
    store.save("../icon.png", pngOf(20, 30))

    assertEquals(450 to 300, sizeOf("photo.png"))
    assertEquals(20 to 30, sizeOf("../icon.png"))
    assertEquals(2, directory.list()?.size)
  }

  @Test
  fun `one that can't be shown is asked for again after a day`() {
    assertTrue(store.lacks("drawing.svg"))

    store.save("drawing.svg", "<svg/>".encodeToByteArray())
    store.save("gone.png", ByteArray(0))

    for (name in listOf("drawing.svg", "gone.png")) {
      assertEquals(SideImage.None, store.load(name))
      assertFalse(store.lacks(name))
    }
    val before = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(25)
    directory.listFiles()?.forEach { it.setLastModified(before) }
    assertTrue(store.lacks("gone.png"))
    store.save("gone.png", pngOf(5, 5))
    assertEquals(5 to 5, sizeOf("gone.png"))
    assertTrue(store.load("gone.png") is SideImage.Ready)
  }

  @Test
  fun `the oldest pictures go first, but none that is needed`() {
    val names = List(4) { "$it.png" }
    val now = System.currentTimeMillis()
    names.forEachIndexed { age, name ->
      store.save(name, pngOf(100, 100))
      directory.listFiles()?.maxBy { it.lastModified() }?.setLastModified(now - age * 60_000L - 1)
    }
    val oneSize = directory.listFiles().orEmpty().first().length()

    store.prune(needed = setOf("3.png"), maxBytes = oneSize * 2)

    assertEquals(listOf("0.png", "3.png"), names.filterNot(store::lacks))
  }
}
