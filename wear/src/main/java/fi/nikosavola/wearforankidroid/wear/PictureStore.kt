package fi.nikosavola.wearforankidroid.wear

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.Log
import android.util.LruCache
import androidx.annotation.WorkerThread
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * The pictures of a sync server's cards in [directory], by their name in Anki's media. They are
 * made to fit a screen [maxWidth] pixels wide. An empty file stands for one that the server doesn't
 * have or that can't be shown.
 */
internal class PictureStore(private val directory: File, private val maxWidth: Int) {
  private val decoded = LruCache<String, SideImage>(MAX_DECODED)

  // Names can be longer than a file's may be, and could lead out of the folder.
  private fun fileOf(name: String): File {
    val hash = MessageDigest.getInstance("SHA-256").digest(name.encodeToByteArray())
    return File(directory, hash.toHexString())
  }

  fun cached(name: String): SideImage? = decoded.get(name)

  @Synchronized
  @WorkerThread
  fun load(name: String): SideImage =
    cached(name) ?: decode(fileOf(name)).also { decoded.put(name, it) }

  private fun decode(file: File): SideImage {
    if (file.length() == 0L) return SideImage.None
    return try {
      SideImage.Ready(ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)).asImageBitmap())
    } catch (e: IOException) {
      Log.w(TAG, "Couldn't decode a picture: ${e.message}")
      SideImage.None
    }
  }

  /** Whether to ask the server for it, which happens once a day for one that isn't there. */
  fun lacks(name: String): Boolean {
    val file = fileOf(name)
    val age = System.currentTimeMillis() - file.lastModified()
    return !file.exists() || isMissing(name) && age > TimeUnit.DAYS.toMillis(1)
  }

  /** Whether the server didn't have it, or it couldn't be shown. */
  fun isMissing(name: String): Boolean = fileOf(name).let { it.exists() && it.length() == 0L }

  @Synchronized
  @WorkerThread
  fun save(name: String, picture: ByteArray) {
    directory.mkdirs()
    val partial = File(directory, "partial")
    try {
      partial.outputStream().use { it.write(picture) }
      shrunk(picture)?.let { small ->
        partial.outputStream().use { small.compress(Bitmap.CompressFormat.WEBP_LOSSY, QUALITY, it) }
      }
    } catch (e: ImageDecoder.DecodeException) {
      Log.i(TAG, "A picture can't be shown: ${e.message}")
      partial.writeBytes(ByteArray(0))
    }
    if (!partial.renameTo(fileOf(name))) throw IOException("Couldn't store a picture")
    decoded.remove(name)
  }

  /** The picture at the size of the screen, or null when it isn't larger. */
  private fun shrunk(picture: ByteArray): Bitmap? {
    if (picture.isEmpty()) return null
    var shrinks = false
    val source = ImageDecoder.createSource(ByteBuffer.wrap(picture))
    val bitmap =
      ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val (width, height) = info.size.width to info.size.height
        val scale = minOf(maxWidth.toFloat() / width, MAX_HEIGHT.toFloat() / height)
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

  /** Deletes the oldest pictures beyond [maxBytes], but none of those in [needed]. */
  @Synchronized
  @WorkerThread
  fun prune(needed: Set<String>, maxBytes: Long = MAX_BYTES) {
    val kept = needed.map(::fileOf).toSet()
    var bytes = 0L
    directory
      .listFiles()
      .orEmpty()
      .sortedWith(compareByDescending<File> { it in kept }.thenByDescending { it.lastModified() })
      .forEach {
        bytes += it.length()
        if (it !in kept && bytes > maxBytes) it.delete()
      }
  }

  @Synchronized
  fun clear() {
    decoded.evictAll()
    directory.deleteRecursively()
  }

  private companion object {
    const val TAG = "PictureStore"
    // Both sides of the current card and the next couple of cards.
    const val MAX_DECODED = 16
    // The smallest limit for a texture among the GPUs in use.
    const val MAX_HEIGHT = 4096
    const val QUALITY = 85
    const val MAX_BYTES = 40L * 1024 * 1024
  }
}
