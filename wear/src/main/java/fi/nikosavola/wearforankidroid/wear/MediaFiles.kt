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
internal open class MediaFiles(
  private val directory: File,
  private val maxBytes: Long = MAX_BYTES,
) {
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

  /** Stores [content], unless [isWanted] says that it no longer is. Returns whether it did. */
  @WorkerThread
  open fun save(name: String, content: ByteArray, isWanted: () -> Boolean = { true }): Boolean =
    synchronized(this) {
      isWanted().also { if (it) write(name, content) }
    }

  /** Notes that the server's file is of no use here, so that it isn't asked for again soon. */
  @WorkerThread
  fun saveUseless(name: String, isWanted: () -> Boolean = { true }): Boolean =
    save(name, ByteArray(0), isWanted).also {
      if (it) fileOf(name).setLastModified(System.currentTimeMillis() + USELESS_MILLIS)
    }

  private fun write(name: String, content: ByteArray) {
    directory.mkdirs()
    val partial = File(directory, "partial")
    partial.writeBytes(content)
    if (!partial.renameTo(fileOf(name))) throw IOException("Couldn't store a file")
  }

  /** The first of [names] that there is room for, as far as their sizes are known. */
  @WorkerThread
  fun fitting(names: Collection<String>): List<String> {
    var bytes = 0L
    return names.takeWhile { name -> (bytes < maxBytes).also { bytes += fileOf(name).length() } }
  }

  /** Makes room by deleting the files that aren't in [needed], oldest first, and then its last. */
  @Synchronized
  @WorkerThread
  fun prune(needed: Collection<String>) {
    val first = needed.map(::fileOf)
    val others = directory.listFiles().orEmpty().toSet() - first.toSet()
    var bytes = 0L
    (first + others.sortedByDescending { it.lastModified() }).forEach {
      if (bytes >= maxBytes) it.delete() else bytes += it.length()
    }
  }

  @Synchronized
  open fun clear() {
    directory.deleteRecursively()
  }

  protected companion object {
    const val MAX_BYTES = 40L * 1024 * 1024
    private val USELESS_MILLIS = TimeUnit.DAYS.toMillis(30)
  }
}
