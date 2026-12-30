package fi.nikosavola.wearforankidroid.wear.server

import android.content.Context
import android.util.Log
import fi.nikosavola.wearforankidroid.collection.AnkiCollection
import fi.nikosavola.wearforankidroid.collection.CardMedia
import fi.nikosavola.wearforankidroid.collection.SignInOutcome
import fi.nikosavola.wearforankidroid.collection.SyncAccount
import fi.nikosavola.wearforankidroid.collection.SyncOutcome
import fi.nikosavola.wearforankidroid.collection.SyncServerUrl
import fi.nikosavola.wearforankidroid.collection.usingCollection
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
  when {
    this is SyncOutcome.Synced -> ServerSyncState.Idle
    this is SyncOutcome.Failed && reason == SyncOutcome.Reason.INTERRUPTED -> ServerSyncState.Idle
    else -> ServerSyncState.Problem(this)
  }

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
  private val clearMedia: () -> Unit = {},
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
  private val directory = File(context.noBackupFilesDir, "collection")
  private val countsFile = File(context.noBackupFilesDir, "deck_counts.json")
  private val store = ServerAccountStore(context)

  // Taken on [ioDispatcher], so letting go of it never waits for the main thread.
  private val syncing = Mutex()
  private var collection: AnkiCollection? = null

  @Volatile private var yieldsToReviews = false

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

  /** What keeps every sync from working until the user does something about it. */
  val blocker: SyncOutcome?
    get() = store.blocker

  /** Whether reviews stay on the watch because syncing has stopped working. */
  fun needsUser(nowMillis: Long = System.currentTimeMillis()): Boolean =
    blocker != null || store.unsyncedSinceMillis in 1..nowMillis - TimeUnit.DAYS.toMillis(1)

  @Synchronized
  private fun open(): AnkiCollection =
    collection ?: AnkiCollection.open(directory).also { collection = it }

  /**
   * Also for the account that is signed in, when the server wants its password again. Null when
   * [mayReplacePhone] is false right before the phone's decks would go.
   */
  suspend fun signIn(
    server: SyncServerUrl,
    username: String,
    password: String,
    mayReplacePhone: () -> Boolean = { true },
  ): SignInOutcome? = exclusively {
    if (!mayReplacePhone()) return@exclusively null
    val outcome =
      usingCollection({ SignInOutcome.Failed(SyncOutcome.Reason.OTHER, it.message) }) {
        open().signIn(server, username, password)
      }
    if (outcome is SignInOutcome.SignedIn) {
      if (!mayReplacePhone()) return@exclusively null
      store.save(outcome.account)
      store.blocker = null
      mutableState.value = ServerSyncState.Idle
      mutableAccount.value = outcome.account
    }
    outcome
  }

  /** Null when nobody is signed in. Waits for a sync that is already running. */
  suspend fun sync(replaceLocal: Boolean = false): SyncOutcome? = exclusively {
    val account = account.value ?: return@exclusively null
    mutableState.value = ServerSyncState.Syncing
    yieldsToReviews = !replaceLocal
    val outcome =
      try {
        val failed = { e: RuntimeException ->
          unreadable(e, SyncOutcome.Failed(SyncOutcome.Reason.OTHER, e.message))
        }
        usingCollection(failed) { syncOpened(account, replaceLocal) }
      } catch (e: IOException) {
        Log.e(TAG, "The counts can't be written", e)
        SyncOutcome.Failed(SyncOutcome.Reason.OTHER, e.message)
      } finally {
        yieldsToReviews = false
      }
    mutableState.value = outcome.toState()
    mutableSyncs.update { it + 1 }
    outcome
  }

  /**
   * Runs [block], which uses the collection. The engine keeps it locked during a sync, and one with
   * a server that doesn't answer goes on for a minute, so it is stopped when it takes long.
   */
  suspend fun <T> aheadOfSync(block: () -> T): T =
    withContext(ioDispatcher) {
      val patience = launch {
        delay(SYNC_PATIENCE_MILLIS)
        if (yieldsToReviews) collection?.abortSync()
      }
      try {
        block()
      } finally {
        patience.cancel()
      }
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

  /**
   * Removes the account with its collection and media. Reviews that weren't synced are lost. The
   * stored account goes last: if the app is killed before, it only downloads its cards again.
   */
  suspend fun signOut() {
    mutableAccount.value = null
    withContext(ioDispatcher) { synchronized(this@ServerDecks) { collection?.abortSync() } }
    exclusively {
      synchronized(this) {
        usingCollection({ unreadable(it, Unit) }) { collection?.close() }
        collection = null
        directory.deleteRecursively()
        countsFile.delete()
      }
      clearMedia()
      store.clear()
      mutableState.value = ServerSyncState.Idle
    }
  }

  suspend fun session(deckId: Long): CollectionSession = aheadOfSync {
    val name = counts().firstOrNull { it.deckId == deckId }?.name.orEmpty()
    CollectionSession(open(), deckId, name)
  }

  /** [CollectionSession.reload], taking turns with [signOut], which closes the collection. */
  suspend fun reload(session: CollectionSession): Boolean = exclusively {
    !isActive || usingCollection({ unreadable(it, true) }) { session.reload() }
  }

  /** The files of the cards for the next [days], those needed first in front. */
  suspend fun upcomingMedia(days: Int, withSounds: Boolean): CardMedia {
    val cards = reading { it.cardsWithMedia(days, withSounds) }.orEmpty()
    // In parts, because a sync has to wait for each.
    return cards.take(MAX_CARDS_WITH_MEDIA).chunked(CARDS_AT_ONCE).fold(CardMedia()) { media, part
      ->
      reading { collection -> part.map(collection::mediaOf) }.orEmpty().fold(media, CardMedia::plus)
    }
  }

  private suspend fun <T> reading(block: (AnkiCollection) -> T): T? = exclusively {
    usingCollection({ unreadable(it, null) }) { if (isActive) block(open()) else null }
  }

  private fun <T> unreadable(e: RuntimeException, result: T): T {
    Log.e(TAG, "The collection can't be read", e)
    return result
  }

  /** False when the collection can't take the change. */
  suspend fun allowMoreNewCards(deckId: Long, count: Int): Boolean = aheadOfSync {
    usingCollection({ unreadable(it, false) }) {
      open().allowMoreNewCards(deckId, count)
      true
    }
  }

  /** Follows a review, or taking one back, into the counts. Blocks. */
  fun reviewed() {
    if (!isActive) return
    if (store.unsyncedSinceMillis == 0L) store.unsyncedSinceMillis = System.currentTimeMillis()
    tryToRefreshCounts()
  }

  /** [refreshCounts] for when cards may have come due, taking turns with a sync. */
  suspend fun updateCounts() = exclusively { tryToRefreshCounts() }

  private fun tryToRefreshCounts() {
    try {
      usingCollection({ unreadable(it, Unit) }) { refreshCounts() }
    } catch (e: IOException) {
      Log.e(TAG, "The counts can't be written", e)
    }
  }

  /** Reads the counts from the collection, for [counts] to give to everything that shows them. */
  @Synchronized // Reviews and syncs write them from different threads.
  fun refreshCounts() {
    if (!isActive) return
    val collection = open()
    val now = System.currentTimeMillis() / MILLIS_PER_SECOND
    val all = collection.decks(now)
    val comingUp = collection.comingUp(now)
    val names = all.associate { it.id to it.name }
    val decks = JSONArray()
    all
      // Anki hides its default deck while it is empty.
      .filterNot { it.id == DEFAULT_DECK && it.totalCards == 0 }
      .forEach { deck ->
        val later = comingUp.learning.filter { names[it.deckId].isIn(deck.name) }
        decks.put(
          JSONObject()
            .put("id", deck.id)
            .put("name", deck.name)
            .put("due", deck.due)
            .put("total", deck.totalCards)
            .put(KEY_LATER, later.size)
            .put(KEY_LATER_AT, later.minOfOrNull { it.dueSeconds }),
        )
      }
    val json =
      JSONObject()
        .put(KEY_DECKS, decks)
        .put(KEY_REVIEWED, collection.reviewedToday())
        .put(KEY_NEXT_CHANGE, comingUp.countsChangeSeconds * MILLIS_PER_SECOND)
    val written = File(countsFile.path + ".tmp")
    written.writeText(json.toString())
    written.renameTo(countsFile)
  }

  private fun String?.isIn(deck: String): Boolean =
    this != null && (this == deck || startsWith("$deck::"))

  private fun readCounts(): JSONObject? =
    try {
      if (countsFile.exists()) JSONObject(countsFile.readText()) else null
    } catch (e: JSONException) {
      Log.w(TAG, "Unreadable deck counts: ${e.message}")
      null
    }

  /** The decks as of [refreshCounts]. Cheap, so the tile needn't open the collection. */
  fun counts(): List<PoolDeckSummary> {
    val decks = readCounts()?.optJSONArray(KEY_DECKS) ?: return emptyList()
    return List(decks.length()) { decks.getJSONObject(it) }
      .map {
        PoolDeckSummary(
          deckId = it.getLong("id"),
          name = it.getString("name"),
          dueNow = it.getInt("due"),
          learningLater = it.optInt(KEY_LATER),
          nextLearningDueSecs = it.optLong(KEY_LATER_AT).takeIf { at -> at > 0 },
          totalCards = it.getInt("total"),
        )
      }
  }

  val reviewedToday: Int
    get() = readCounts()?.optInt(KEY_REVIEWED) ?: 0

  /** When [counts] will be out of date, or 0. */
  val nextChangeMillis: Long
    get() = readCounts()?.optLong(KEY_NEXT_CHANGE) ?: 0L

  val countsAreOld: Boolean
    get() = isActive && nextChangeMillis in 1..System.currentTimeMillis()

  private companion object {
    const val TAG = "ServerDecks"
    const val KEY_DECKS = "decks"
    const val KEY_REVIEWED = "reviewed"
    const val KEY_NEXT_CHANGE = "next_change"
    const val KEY_LATER = "later"
    const val KEY_LATER_AT = "later_at"
    const val DEFAULT_DECK = 1L
    const val MILLIS_PER_SECOND = 1000
    const val MAX_CARDS_WITH_MEDIA = 500
    const val CARDS_AT_ONCE = 20
    const val SYNC_PATIENCE_MILLIS = 2_000L
  }
}
