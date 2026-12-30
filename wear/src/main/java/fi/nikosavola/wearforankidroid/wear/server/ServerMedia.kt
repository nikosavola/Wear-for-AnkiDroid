package fi.nikosavola.wearforankidroid.wear.server

import android.util.Log
import fi.nikosavola.wearforankidroid.collection.MediaDownload
import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.wear.MediaFiles
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Gets files from an account's server by name, without a content when they are too large. Null when
 * one of them isn't there.
 */
internal typealias FetchFiles = (SyncAccount, List<String>) -> Map<String, ByteArray?>?

/** Brings files of the cards that come up next from the sync server into [store]. */
internal class ServerMedia(
  private val account: StateFlow<SyncAccount?>,
  private val store: MediaFiles,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val fetchFiles: FetchFiles = { account, names -> MediaDownload(account).fetch(names) },
) {
  // Held for one request at a time, so that a review doesn't wait for everything after a sync.
  private val requesting = Mutex()

  @Volatile private var triesAgainMillis = 0L

  /** Gets as many of [names] as fit, after a sync. False when it should be tried again soon. */
  suspend fun fetchUpcoming(names: Set<String>): Boolean {
    triesAgainMillis = 0
    val gotAll = fetch(withContext(ioDispatcher) { store.fitting(names) })
    withContext(ioDispatcher) { store.prune(names) }
    return gotAll
  }

  /** Gets those of [names] that aren't here yet. False when it should be tried again soon. */
  suspend fun fetch(names: Collection<String>): Boolean =
    withContext(ioDispatcher) {
      val lacking = names.filter(store::lacks)
      val account = account.value
      when {
        lacking.isEmpty() || account == null -> true
        isWaiting() -> false
        else ->
          try {
            // Those that weren't there the last time could use up all the requests.
            val (missing, new) = lacking.partition(store::isMissing)
            download(account, (new + missing).chunked(MediaDownload.MAX_NAMES))
          } catch (e: IOException) {
            Log.i(TAG, "The files have to wait: ${e.message}")
            pause()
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
      val answer = request(account, batches.removeFirst())
      // Signed out in the meantime, which also clears the store.
      if (this.account.value != account) return true
      val batch = answer.asked
      val stored = answer.stored
      when {
        batch.isEmpty() -> {
          // Another request brought them.
        }
        stored != null -> {
          if (stored.isEmpty()) throw IOException("The server sent other files")
          bytes += stored.values.sum()
          // The answer has room for some of them only.
          (batch - stored.keys).takeIf { it.isNotEmpty() }?.let(batches::addFirst)
        }
        batch.size > 1 -> {
          // One of them isn't on the server.
          refused++
          batch.chunked((batch.size + 1) / 2).asReversed().forEach(batches::addFirst)
        }
        else -> {
          refused++
          save(account, batch.single(), ByteArray(0))
        }
      }
    }
    // With that many, the rest can wait for the next pass.
    return batches.isEmpty() || bytes >= MAX_BYTES_AT_ONCE
  }

  /**
   * The files that were [asked] for, and the sizes of those that are [stored] now. That is null
   * when the server lacks one of them.
   */
  private class Answer(val asked: List<String>, val stored: Map<String, Int>?)

  private suspend fun request(account: SyncAccount, names: List<String>): Answer =
    requesting.withLock {
      // Some may have come with the request that it waited for.
      val lacking = names.filter(store::lacks)
      if (lacking.isEmpty()) return Answer(lacking, emptyMap())
      // It would run into the same timeout as that one.
      if (isWaiting()) throw IOException("Another request failed")
      try {
        val files = fetchFiles(account, lacking)?.filterKeys(lacking::contains)
        files?.forEach { (name, content) -> save(account, name, content) }
        Answer(
          lacking,
          files?.mapValues { (_, content) -> content?.size ?: MediaDownload.MAX_BYTES },
        )
      } catch (e: IOException) {
        // Before the next one gets its turn.
        pause()
        throw e
      }
    }

  private fun pause() {
    triesAgainMillis = System.currentTimeMillis() + PAUSE_MILLIS
  }

  private fun isWaiting() = System.currentTimeMillis() < triesAgainMillis

  private fun save(from: SyncAccount, name: String, content: ByteArray?) {
    if (content == null) {
      store.saveUseless(name) { account.value == from }
    } else {
      store.save(name, content) { account.value == from }
    }
  }

  private companion object {
    const val TAG = "ServerMedia"
    const val PAUSE_MILLIS = 10 * 60_000L
    // Finding one missing file among 25 takes up to ten requests. A server without any media
    // would otherwise be asked for each one.
    const val MAX_REFUSED = 50

    // Over Bluetooth this already takes minutes.
    const val MAX_BYTES_AT_ONCE = 30 * 1024 * 1024
  }
}
