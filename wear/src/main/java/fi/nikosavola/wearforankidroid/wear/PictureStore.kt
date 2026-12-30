package fi.nikosavola.wearforankidroid.wear

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.util.Log
import android.util.LruCache
import androidx.annotation.WorkerThread
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.createBitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.roundToInt
import uniffi.wearos_core.occlusionMasks

/**
 * The pictures of a sync server's cards, made to fit a screen of [maxSize] pixels and to be seen on
 * black. One that can't be shown is kept as an empty file.
 */
internal class PictureStore(
  directory: File,
  private val maxSize: Int,
  maxBytes: Long = MAX_BYTES,
) : MediaFiles(directory, maxBytes) {
  private val decoded = LruCache<String, SideImage>(MAX_DECODED)

  /** [picture] is what [PictureMarks] marks, so it can have masks. */
  fun cached(picture: String): SideImage? = decoded.get(picture)

  @Synchronized
  @WorkerThread
  fun load(picture: String): SideImage =
    cached(picture)
      ?: decode(find(PictureMarks.nameIn(picture)), PictureMarks.masksIn(picture)).also {
        decoded.put(picture, it)
      }

  private fun decode(file: File?, masks: String): SideImage {
    if (file == null) return SideImage.None
    return try {
      val bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, _, _ ->
          decoder.isMutableRequired = masks.isNotEmpty()
        }
      if (masks.isNotEmpty()) Canvas(bitmap).drawMasks(occlusionMasks(masks))
      // On the GPU before the frame that shows it, as the decoder has the others.
      val ready = if (masks.isEmpty()) bitmap else bitmap.copy(Bitmap.Config.HARDWARE, false)
      SideImage.Ready((ready ?: bitmap).asImageBitmap())
    } catch (e: IOException) {
      Log.w(TAG, "Couldn't decode a picture: ${e.message}")
      SideImage.None
    }
  }

  // Fitting takes a while, and mustn't keep a card from loading its pictures.
  @WorkerThread
  override fun save(name: String, content: ByteArray, isWanted: () -> Boolean): Boolean =
    super.save(name, if (content.isEmpty()) content else fitted(content), isWanted).also {
      decoded.snapshot().keys.filter { PictureMarks.nameIn(it) == name }.forEach(decoded::remove)
    }

  /** The picture at the size of the screen, unchanged when it is fine as it is. */
  private fun fitted(picture: ByteArray): ByteArray =
    try {
      changed(picture)?.let { small ->
        ByteArrayOutputStream()
          .also { small.compress(Bitmap.CompressFormat.WEBP_LOSSY, QUALITY, it) }
          .toByteArray()
      } ?: picture
    } catch (e: ImageDecoder.DecodeException) {
      Log.i(TAG, "A picture can't be shown: ${e.message}")
      ByteArray(0)
    }

  private fun changed(picture: ByteArray): Bitmap? {
    // Such as an animation, of which only the first picture is shown.
    var shrinks = picture.size > MAX_UNCHANGED_BYTES
    val source = ImageDecoder.createSource(ByteBuffer.wrap(picture))
    val bitmap =
      ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val (width, height) = info.size.width to info.size.height
        val scale = maxSize.toFloat() / maxOf(width, height)
        shrinks = shrinks || scale < 1
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        if (scale < 1) {
          decoder.setTargetSize(
            (width * scale).roundToInt().coerceAtLeast(1),
            (height * scale).roundToInt().coerceAtLeast(1),
          )
        }
      }
    return if (bitmap.isDarkOnNothing()) bitmap.onWhite() else bitmap.takeIf { shrinks }
  }

  /** Whether it is something dark with a transparent background, such as a formula. */
  private fun Bitmap.isDarkOnNothing(): Boolean {
    if (!hasAlpha()) return false
    val pixels =
      List(SAMPLES * SAMPLES) {
        getPixel(it % SAMPLES * width / SAMPLES, it / SAMPLES * height / SAMPLES)
      }
    val (drawn, nothing) = pixels.partition { Color.alpha(it) > OPAQUE_ENOUGH }
    return drawn.isNotEmpty() &&
      nothing.size > pixels.size / 10 &&
      drawn.map { Color.luminance(it) }.average() < DARK_LUMINANCE
  }

  private fun Bitmap.onWhite(): Bitmap =
    createBitmap(width, height).also {
      Canvas(it).run {
        drawColor(Color.WHITE)
        drawBitmap(this@onWhite, 0f, 0f, null)
      }
    }

  @Synchronized
  override fun clear() {
    decoded.evictAll()
    super.clear()
  }

  private companion object {
    const val TAG = "PictureStore"
    // Both sides of the current card and the next couple of cards.
    const val MAX_DECODED = 16
    const val QUALITY = 85
    const val MAX_UNCHANGED_BYTES = 256 * 1024
    const val SAMPLES = 64
    const val OPAQUE_ENOUGH = 128
    const val DARK_LUMINANCE = 0.2
  }
}
