package fi.nikosavola.wearforankidroid.wear.server

import android.content.Context
import android.database.SQLException
import android.util.Log
import fi.nikosavola.wearforankidroid.collection.AnkiCollection
import fi.nikosavola.wearforankidroid.collection.SignInOutcome
import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.collection.SyncOutcome
import fi.nikosavola.wearforankidroid.collection.SyncServerUrl
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uniffi.wearos_core.PoolDeckSummary

/** What the last sync with the server came to. */
internal sealed interface ServerSyncState {
  data object Idle : ServerSyncState

  data object Syncing : ServerSyncState

  data class Problem(val outcome: SyncOutcome) : ServerSyncState
}

private fun SyncOutcome.toState(): ServerSyncState =
  if (this is SyncOutcome.Synced) ServerSyncState.Idle else ServerSyncState.Problem(this)

/** Whether trying again can't help. */
private val SyncOutcome.isBlocker: Boolean
  get() =
    when (this) {
      SyncOutcome.NeedsServerCopy,
      SyncOutcome.ServerEmpty -> true
      is SyncOutcome.Failed -> reason == SyncOutcome.Reason.SIGNED_OUT
      is SyncOutcome.Synced -> false
    }

/**
 * The decks when the watch works on its own with a sync server. While an account is signed in, the
 * collection here is the only source of cards and the phone is ignored, or one review could reach
 * the server twice.
 */
internal class ServerDecks(
  context: Context,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
  private val directory = File(context.noBackupFilesDir, "collection")
  private val countsFile = File(context.noBackupFilesDir, "deck_counts.json")
  private val store = ServerAccountStore(context)

  // Taken on [ioDispatcher], so letting go of it never waits for the main thread.
  private val syncing = Mutex()
  private var collection: AnkiCollection? = null

  private val mutableAccount = MutableStateFlow(store.load())
  val account: StateFlow<SyncAccount?> = mutableAccount.asStateFlow()

  private val mutableState = MutableStateFlow(store.blocker?.toState() ?: ServerSyncState.Idle)
  val state: StateFlow<ServerSyncState> = mutableState.asStateFlow()

  private val mutableSyncs = MutableStateFlow(0)

  /** Counts the finished syncs. Each may have changed the queue of an open review. */
  val syncs: StateFlow<Int> = mutableSyncs.asStateFlow()

  val isActive: Boolean
    get() = account.value != null

  val lastSyncMillis: Long
    get() = store.lastSyncMillis

  /** Whether reviews stay on the watch because syncing has stopped working. */
  fun needsUser(nowMillis: Long = System.currentTimeMillis()): Boolean =
    store.blocker != null ||
      store.unsyncedSinceMillis in 1..nowMillis - TimeUnit.DAYS.toMillis(1)

  @Synchronized
  private fun open(): AnkiCollection =
    collection ?: AnkiCollection.open(directory).also { collection = it }

  suspend fun signIn(server: SyncServerUrl, username: String, password: String): SignInOutcome =
    withContext(ioDispatcher) {
      val outcome =
        try {
          open().signIn(server, username, password)
        } catch (e: SQLException) {
          SignInOutcome.Failed(SyncOutcome.Reason.OTHER, e.message)
        }
      if (outcome is SignInOutcome.SignedIn) {
        store.save(outcome.account)
        mutableAccount.value = outcome.account
      }
      outcome
    }

  /** Null when nobody is signed in. Waits for a sync that is already running. */
  suspend fun sync(replaceLocal: Boolean = false): SyncOutcome? = exclusively {
    val account = account.value ?: return@exclusively null
    mutableState.value = ServerSyncState.Syncing
    val outcome =
      try {
        syncOpened(account, replaceLocal)
      } catch (e: SQLException) {
        Log.e(TAG, "The collection can't be read", e)
        SyncOutcome.Failed(SyncOutcome.Reason.OTHER, e.message)
      } catch (e: IOException) {
        Log.e(TAG, "The counts can't be written", e)
        SyncOutcome.Failed(SyncOutcome.Reason.OTHER, e.message)
      }
    mutableState.value = outcome.toState()
    mutableSyncs.update { it + 1 }
    outcome
  }

  private suspend fun <T> exclusively(block: () -> T): T =
    withContext(ioDispatcher) { syncing.withLock { block() } }

  private fun syncOpened(account: SyncAccount, replaceLocal: Boolean): SyncOutcome {
    val collection = open()
    val outcome =
      if (replaceLocal) collection.replaceWithServerCopy(account) else collection.sync(account)
    if (outcome is SyncOutcome.Synced) {
      store.lastSyncMillis = System.currentTimeMillis()
      store.unsyncedSinceMillis = 0
      store.blocker = null
    } else if (outcome.isBlocker) {
      store.blocker = outcome
    }
    refreshCounts()
    return outcome
  }

  /** Removes the account and the collection. Reviews that weren't synced are lost. */
  suspend fun signOut() = exclusively {
    synchronized(this) {
      collection?.close()
      collection = null
    }
    store.clear()
    mutableAccount.value = null
    mutableState.value = ServerSyncState.Idle
    directory.deleteRecursively()
    countsFile.delete()
  }

  suspend fun session(deckId: Long): CollectionSession =
    withContext(ioDispatcher) {
      val name = counts().firstOrNull { it.deckId == deckId }?.name.orEmpty()
      CollectionSession(open(), deckId, name)
    }

  /** [CollectionSession.reload], taking turns with [signOut], which closes the collection. */
  suspend fun reload(session: CollectionSession): Boolean = exclusively {
    !isActive || session.reload()
  }

  suspend fun allowMoreNewCards(deckId: Long, count: Int) =
    withContext(ioDispatcher) { open().allowMoreNewCards(deckId, count) }

  /** Follows a review into the counts. Blocks. */
  fun reviewed() {
    if (store.unsyncedSinceMillis == 0L) store.unsyncedSinceMillis = System.currentTimeMillis()
    refreshCounts()
  }

  /** Reads the counts from the collection, for [counts] to give to everything that shows them. */
  fun refreshCounts() {
    val decks =
      open()
        .decks(System.currentTimeMillis() / MILLIS_PER_SECOND)
        // Anki hides its default deck while it is empty.
        .filterNot { it.id == DEFAULT_DECK && it.totalCards == 0 }
    val json = JSONArray()
    decks.forEach {
      json.put(
        JSONObject()
          .put("id", it.id)
          .put("name", it.name)
          .put("due", it.due)
          .put(
            "total",
            it.totalCards,
          ),
      )
    }
    val written = File(countsFile.path + ".tmp")
    written.writeText(json.toString())
    written.renameTo(countsFile)
  }

  /** The decks as of the last sync or review. Cheap, so the tile needn't open the collection. */
  fun counts(): List<PoolDeckSummary> =
    try {
      if (!countsFile.exists()) return emptyList()
      val json = JSONArray(countsFile.readText())
      List(json.length()) { json.getJSONObject(it) }
        .map {
          PoolDeckSummary(
            deckId = it.getLong("id"),
            name = it.getString("name"),
            dueNow = it.getInt("due"),
            learningLater = 0,
            nextLearningDueSecs = null,
            totalCards = it.getInt("total"),
          )
        }
    } catch (e: JSONException) {
      Log.w(TAG, "Unreadable deck counts: ${e.message}")
      emptyList()
    }

  private companion object {
    const val TAG = "ServerDecks"
    const val DEFAULT_DECK = 1L
    const val MILLIS_PER_SECOND = 1000
  }
}
