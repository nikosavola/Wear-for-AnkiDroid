package fi.nikosavola.wearforankidroid.wear

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.random.Random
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
  private val store by lazy { PictureStore(directory, maxSize = 450) }

  private fun sizeOf(name: String): Pair<Int, Int>? =
    (PictureStore(directory, maxSize = 450).load(name) as? SideImage.Ready)?.bitmap?.let {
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

  private fun drawing(ink: Int): ByteArray {
    val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
    for (x in 20 until 80) for (y in 45 until 55) bitmap.setPixel(x, y, ink)
    return ByteArrayOutputStream()
      .also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
      .toByteArray()
  }

  private fun cornerOf(name: String): Int =
    (store.load(name) as SideImage.Ready)
      .bitmap
      .asAndroidBitmap()
      .copy(Bitmap.Config.ARGB_8888, false)
      .getPixel(2, 2)

  /** As it comes out of the text of a card. */
  private fun masked(masks: String): String =
    PictureMarks.names("a ${PictureMarks.mark("heart.png", masks)} b").single()

  private fun drawn(picture: String): Bitmap =
    (store.load(picture) as SideImage.Ready)
      .bitmap
      .asAndroidBitmap()
      .copy(
        Bitmap.Config.ARGB_8888,
        false,
      )

  @Test
  fun `masks cover their part of a picture`() {
    fun mask(classes: String, shape: String) =
      "<div class=\"$classes\" data-occludeInactive=\"1\" $shape>"
    val left =
      "data-shape=\"rect\" data-left=\".1\" data-top=\".1\" data-width=\".3\" data-height=\".8\""
    val right =
      "data-shape=\"ellipse\" data-left=\".5\" data-top=\".1\" data-rx=\".2\" data-ry=\".4\""
    store.save("heart.png", pngOf(200, 100))

    val question = drawn(masked(mask("cloze", left) + mask("cloze-inactive", right)))
    val answer = drawn(masked(mask("cloze-highlight", left)))

    assertEquals(0xFFFF8E8E.toInt(), question.getPixel(50, 50))
    assertEquals(0xFFFFEBA2.toInt(), question.getPixel(140, 50))
    // Between the two, and in the corner that the ellipse leaves free.
    assertEquals(Color.BLUE, question.getPixel(90, 50))
    assertEquals(Color.BLUE, question.getPixel(103, 13))
    assertEquals(Color.BLUE, answer.getPixel(50, 50))
    assertTrue("an edge around it", Color.red(answer.getPixel(20, 50)) > 150)
    assertEquals("the picture itself stays", Color.BLUE, drawn("heart.png").getPixel(50, 50))
  }

  @Test
  fun `turned and many-cornered masks and labels are where Anki has them`() {
    store.save("heart.png", pngOf(200, 200))
    val position = "data-left=\".5\" data-top=\".5\""
    val turned =
      "$position data-shape=\"rect\" data-width=\".4\" data-height=\".1\" data-angle=\"2500\""
    val triangle =
      "data-shape=\"polygon\" data-left=\".1\" data-top=\".1\" data-points=\"0,0 .3,0 0,.3\""
    val label =
      "data-shape=\"text\" data-left=\".6\" data-top=\".1\" data-text=\"MM\" data-font-size=\".1\""

    fun with(shape: String) = drawn(masked("<div class=\"cloze\" $shape>"))

    // A quarter turn around its top left corner puts it below and to the left of that.
    assertEquals(0xFFFF8E8E.toInt(), with(turned).getPixel(90, 150))
    assertEquals(Color.BLUE, with(turned).getPixel(150, 110))
    assertEquals(0xFFFF8E8E.toInt(), with(triangle).getPixel(35, 35))
    assertEquals(Color.BLUE, with(triangle).getPixel(75, 75))
    val pixels = (120 until 145).map { with(label).getPixel(it, 32) }
    assertTrue(Color.WHITE in pixels && Color.BLACK in pixels)
  }

  @Test
  fun `a picture that comes later replaces the gap with its masks too`() {
    val masked = masked("<div class=\"cloze\" data-shape=\"rect\">")
    assertEquals(SideImage.None, store.load(masked))

    store.save("heart.png", pngOf(200, 100))

    assertTrue(store.load(masked) is SideImage.Ready)
  }

  @Test
  fun `dark ink on nothing gets a white background, light ink doesn't`() {
    store.save("formula.png", drawing(Color.BLACK))
    store.save("for dark mode.png", drawing(Color.WHITE))

    assertEquals(Color.WHITE, cornerOf("formula.png"))
    assertEquals(0, Color.alpha(cornerOf("for dark mode.png")))
  }

  @Test
  fun `a small picture in a large file is kept in a small one`() {
    // Noise doesn't compress.
    val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
    val noise = Random(1)
    bitmap.setPixels(
      IntArray(160_000) { noise.nextInt() or 0xFF000000.toInt() },
      0,
      400,
      0,
      0,
      400,
      400,
    )
    val png = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)

    store.save("noise.png", png.toByteArray())

    assertEquals(400 to 400, sizeOf("noise.png"))
    val size = checkNotNull(store.find("noise.png")).length()
    assertTrue("$size of ${png.size()}", size < png.size() / 2)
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
  fun `a long picture is kept no larger than the screen either`() {
    store.save("long.png", pngOf(900, 9000))

    assertEquals(45 to 450, sizeOf("long.png"))
  }

  @Test
  fun `the oldest pictures go first, but none that is needed`() {
    val names = List(4) { "$it.png" }
    val now = System.currentTimeMillis()
    val oneSize = pngOf(100, 100).size
    val store = PictureStore(directory, maxSize = 450, maxBytes = oneSize * 2L)
    names.forEachIndexed { age, name ->
      store.save(name, pngOf(100, 100))
      directory.listFiles()?.maxBy { it.lastModified() }?.setLastModified(now - age * 60_000L - 1)
    }

    store.prune(needed = setOf("3.png"))

    assertEquals(listOf("0.png", "3.png"), names.filterNot(store::lacks))
  }

  @Test
  fun `of more than there is room for, the first are kept and the rest isn't asked for`() {
    val names = List(5) { "$it.png" }
    val store = PictureStore(directory, maxSize = 450, maxBytes = pngOf(100, 100).size * 2L + 1)
    assertEquals(names, store.fitting(names))
    names.forEach { store.save(it, pngOf(100, 100)) }

    store.prune(names)

    assertEquals(names.take(3), names.filterNot(store::lacks))
    assertEquals(names.take(3), store.fitting(names))
  }

  @Test
  fun `one that is no longer wanted isn't stored`() {
    assertFalse(store.save("photo.png", pngOf(5, 5)) { false })
    assertTrue(store.lacks("photo.png"))
  }
}
