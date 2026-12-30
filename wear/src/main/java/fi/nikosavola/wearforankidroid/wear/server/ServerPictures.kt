package fi.nikosavola.wearforankidroid.wear.server

import android.util.Log
import fi.nikosavola.wearforankidroid.collection.PictureDownload
import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.wear.PictureStore
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Gets files from an account's server by name, or null when one of them isn't there. */
internal typealias FetchFiles = (SyncAccount, List<String>) -> Map<String, ByteArray>?

/** Brings the pictures of the cards that come up next from the sync server into [store]. */
internal class ServerPictures(
  private val account: StateFlow<SyncAccount?>,
  private val store: PictureStore,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val fetchFiles: FetchFiles = { account, names -> PictureDownload(account).fetch(names) },
) {
  // Held for one request at a time, so that a review doesn't wait for everything after a sync.
  private val requesting = Mutex()

  @Volatile private var triesAgainMillis = 0L

  /** Gets [names] after a sync. False when some are still on the server. */
  suspend fun fetchUpcoming(names: Set<String>): Boolean {
    triesAgainMillis = 0
    val gotAll = fetch(names)
    withContext(ioDispatcher) { store.prune(names) }
    return gotAll
  }

  /** Gets those of [names] that aren't here yet. False when some are still on the server. */
  suspend fun fetch(names: Set<String>): Boolean =
    withContext(ioDispatcher) {
      val lacking = names.filter(store::lacks)
      val account = account.value
      when {
        lacking.isEmpty() || account == null -> true
        System.currentTimeMillis() < triesAgainMillis -> false
        else ->
          try {
            // Those that weren't there the last time could use up all the requests.
            val (missing, new) = lacking.partition(store::isMissing)
            download(account, (new + missing).chunked(PictureDownload.MAX_NAMES))
          } catch (e: IOException) {
            Log.i(TAG, "The pictures have to wait: ${e.message}")
            triesAgainMillis = System.currentTimeMillis() + PAUSE_MILLIS
            false
          }
      }
    }

  private suspend fun download(account: SyncAccount, wanted: List<List<String>>): Boolean {
    val batches = ArrayDeque(wanted)
    var refused = 0
    var bytes = 0
    while (batches.isNotEmpty() && refused < MAX_REFUSED && bytes < MAX_BYTES_AT_ONCE) {
      currentCoroutineContext().ensureActive()
      val batch = batches.removeFirst()
      val files = requesting.withLock { fetchFiles(account, batch) }?.filterKeys(batch::contains)
      when {
        files != null -> {
          if (files.isEmpty()) throw IOException("The server sent other files")
          if (!files.all { (name, picture) -> save(account, name, picture) }) return true
          bytes += files.values.sumOf { it.size }
          // The answer has room for some of them only.
          (batch - files.keys).takeIf { it.isNotEmpty() }?.let(batches::addFirst)
        }
        batch.size > 1 -> {
          // One of them isn't on the server.
          refused++
          batch.chunked((batch.size + 1) / 2).asReversed().forEach(batches::addFirst)
        }
        else -> {
          refused++
          if (!save(account, batch.single(), ByteArray(0))) return true
        }
      }
    }
    return batches.isEmpty()
  }

  /** False when the account was signed out in the meantime, which also clears the store. */
  private fun save(from: SyncAccount, name: String, picture: ByteArray): Boolean =
    synchronized(store) {
      (account.value == from).also { if (it) store.save(name, picture) }
    }

  private companion object {
    const val TAG = "ServerPictures"
    const val PAUSE_MILLIS = 10 * 60_000L
    // Finding one missing picture among 25 takes up to ten requests. A server without any media
    // would otherwise be asked for each one.
    const val MAX_REFUSED = 50

    // Over Bluetooth this already takes minutes.
    const val MAX_BYTES_AT_ONCE = 30 * 1024 * 1024
  }
}
