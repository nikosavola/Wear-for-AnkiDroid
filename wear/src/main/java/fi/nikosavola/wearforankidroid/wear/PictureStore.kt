package fi.nikosavola.wearforankidroid.wear

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.Log
import android.util.LruCache
import androidx.annotation.WorkerThread
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * The pictures of a sync server's cards, made to fit a screen of [maxSize] pixels. One that can't
 * be shown is kept as an empty file.
 */
internal class PictureStore(
  directory: File,
  private val maxSize: Int,
  maxBytes: Long = MAX_BYTES,
) : MediaFiles(directory, maxBytes) {
  private val decoded = LruCache<String, SideImage>(MAX_DECODED)

  fun cached(name: String): SideImage? = decoded.get(name)

  @Synchronized
  @WorkerThread
  fun load(name: String): SideImage =
    cached(name) ?: decode(find(name)).also { decoded.put(name, it) }

  private fun decode(file: File?): SideImage {
    if (file == null) return SideImage.None
    return try {
      SideImage.Ready(ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)).asImageBitmap())
    } catch (e: IOException) {
      Log.w(TAG, "Couldn't decode a picture: ${e.message}")
      SideImage.None
    }
  }

  // Fitting takes a while, and mustn't keep a card from loading its pictures.
  @WorkerThread
  override fun save(name: String, content: ByteArray, isWanted: () -> Boolean): Boolean =
    super.save(name, if (content.isEmpty()) content else fitted(content), isWanted).also {
      decoded.remove(name)
    }

  /** The picture at the size of the screen, unchanged when it isn't larger. */
  private fun fitted(picture: ByteArray): ByteArray =
    try {
      shrunk(picture)?.let { small ->
        ByteArrayOutputStream()
          .also { small.compress(Bitmap.CompressFormat.WEBP_LOSSY, QUALITY, it) }
          .toByteArray()
      } ?: picture
    } catch (e: ImageDecoder.DecodeException) {
      Log.i(TAG, "A picture can't be shown: ${e.message}")
      ByteArray(0)
    }

  private fun shrunk(picture: ByteArray): Bitmap? {
    var shrinks = false
    val source = ImageDecoder.createSource(ByteBuffer.wrap(picture))
    val bitmap =
      ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val (width, height) = info.size.width to info.size.height
        val scale = maxSize.toFloat() / maxOf(width, height)
        shrinks = scale < 1
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        if (shrinks) {
          decoder.setTargetSize(
            (width * scale).roundToInt().coerceAtLeast(1),
            (height * scale).roundToInt().coerceAtLeast(1),
          )
        }
      }
    return bitmap.takeIf { shrinks }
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
  }
}
