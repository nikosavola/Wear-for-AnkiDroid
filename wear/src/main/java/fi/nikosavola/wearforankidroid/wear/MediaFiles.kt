package fi.nikosavola.wearforankidroid.wear

import androidx.annotation.WorkerThread
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Files of a sync server's cards in [directory], by their name in Anki's media. An empty one stands
 * for a file that the server doesn't have or that is of no use here.
 */
internal open class MediaFiles(private val directory: File) {
  // Names can be longer than a file's may be, and could lead out of the folder.
  private fun fileOf(name: String): File {
    val hash = MessageDigest.getInstance("SHA-256").digest(name.encodeToByteArray())
    return File(directory, hash.toHexString())
  }

  /** The file with the content, or null when there is none. */
  fun find(name: String): File? = fileOf(name).takeIf { it.length() > 0 }

  /** Whether to ask the server for it, which happens once a day for one that isn't there. */
  fun lacks(name: String): Boolean {
    val file = fileOf(name)
    val age = System.currentTimeMillis() - file.lastModified()
    return !file.exists() || isMissing(name) && age > TimeUnit.DAYS.toMillis(1)
  }

  /** Whether the server didn't have it, or it was of no use. */
  fun isMissing(name: String): Boolean = fileOf(name).let { it.exists() && it.length() == 0L }

  @Synchronized
  @WorkerThread
  open fun save(name: String, content: ByteArray) {
    directory.mkdirs()
    val partial = File(directory, "partial")
    partial.writeBytes(content)
    if (!partial.renameTo(fileOf(name))) throw IOException("Couldn't store a file")
  }

  /** Deletes the oldest files beyond [maxBytes], but none of those in [needed]. */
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
  open fun clear() {
    directory.deleteRecursively()
  }

  private companion object {
    const val MAX_BYTES = 40L * 1024 * 1024
  }
}
