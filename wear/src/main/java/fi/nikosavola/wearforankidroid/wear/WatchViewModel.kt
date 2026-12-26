package fi.nikosavola.wearforankidroid.wear

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.wearos_core.PoolDeckSummary
import uniffi.wearos_core.ReviewSession
import uniffi.wearos_core.ReviewSessionInterface

/**
 * UI state that has to outlive the Activity: the deck list (pooled + known decks), the screen stack
 * and the live [ReviewSession]. A configuration change keeps all of it as is; after process death
 * the stack and the open deck come back from [SavedStateHandle] and the session is rebuilt from the
 * pool (grades are already in SQLite, so nothing buffered is lost). TTS, the Data Layer and the
 * sync receiver stay in the Activity, which forwards events in (e.g. [loadDecks]).
 */
class WatchViewModel(app: Application, private val savedState: SavedStateHandle) :
  AndroidViewModel(app) {
  companion object {
    private const val TAG = "WatchViewModel"
    private const val KEY_NAV = "nav"
    private const val KEY_SCREENS = "screens"
    private const val KEY_DECK = "active_deck"
    // Later than this, learning cards have come due that the open session doesn't know about.
    private const val RESUME_WINDOW_MS = 10 * 60_000L
  }

  internal val backStack = mutableStateListOf<WatchScreen>()

  var reviewSession by mutableStateOf<ReviewSessionInterface?>(null)
  var activeDeckId by mutableStateOf<Long?>(null)
  // Bumped after each grade/undo so screens reading the session recompose onto the next card.
  var cardCompletedTrigger by mutableIntStateOf(0)
  private var leftReviewAtMs = 0L
  // Deck whose session is being rebuilt after process death, until it lands.
  private var restoringDeckId: Long? = null

  init {
    val saved = savedState.get<Bundle>(KEY_NAV)
    val screens = saved?.getStringArrayList(KEY_SCREENS)?.mapNotNull(::decodeScreen).orEmpty()
    // The review is only pushed back once its session has been rebuilt, so it never renders empty.
    backStack.addAll(screens.filter { it != WatchScreen.Review })
    if (backStack.firstOrNull() != WatchScreen.Decks("")) backStack.add(0, WatchScreen.Decks(""))
    val deckId = saved?.takeIf { it.containsKey(KEY_DECK) }?.getLong(KEY_DECK)
    if (deckId != null && WatchScreen.Review in screens) restoreSession(deckId)
    savedState.setSavedStateProvider(KEY_NAV) {
      Bundle().apply {
        putStringArrayList(KEY_SCREENS, ArrayList(backStack.map(::encodeScreen)))
        if (reviewSession != null) activeDeckId?.let { putLong(KEY_DECK, it) }
      }
    }
  }

  /**
   * Take the review off the screen. With cards left its session stays open for a while, so a stray
   * back swipe loses neither the progress nor the undo history.
   */
  fun leaveReview() {
    backStack.removeAll { it == WatchScreen.Review }
    if (reviewSession?.getCurrentCard() == null) replaceSession(null, null)
    leftReviewAtMs = SystemClock.elapsedRealtime()
  }

  /** Show [deckId]'s open session again. False when it has none that is still current. */
  fun resumeReview(deckId: Long): Boolean {
    if (restoringDeckId == deckId) return true
    if (reviewSession?.getCurrentCard() == null || activeDeckId != deckId) return false
    if (backStack.lastOrNull() == WatchScreen.Review) return true
    if (SystemClock.elapsedRealtime() - leftReviewAtMs > RESUME_WINDOW_MS) return false
    backStack.add(WatchScreen.Review)
    return true
  }

  /** A new batch for [deckId] supersedes its session, unless the user is in it. */
  fun dropLeftSession(deckId: Long) {
    if (activeDeckId == deckId && WatchScreen.Review !in backStack) replaceSession(null, null)
  }

  private fun restoreSession(deckId: Long) {
    restoringDeckId = deckId
    viewModelScope.launch {
      try {
        val nowMs = systemWatchClock.nowMs()
        val session = withContext(Dispatchers.IO) { openSession(getApplication(), deckId, nowMs) }
        replaceSession(session, deckId)
        backStack.removeAll { it == WatchScreen.Settings || it == WatchScreen.About }
        if (WatchScreen.Review !in backStack) backStack.add(WatchScreen.Review)
      } catch (e: Exception) {
        Log.w(TAG, "Couldn't restore deck $deckId's session: ${e.message}")
      } finally {
        restoringDeckId = null
      }
    }
  }

  /** Swap in [session], freeing the previous native one. */
  fun replaceSession(session: ReviewSessionInterface?, deckId: Long?) {
    (reviewSession as? AutoCloseable)?.close()
    reviewSession = session
    if (deckId != null) activeDeckId = deckId
  }

  override fun onCleared() {
    // ReviewSession is backed by a Rust handle the JVM GC can't size; free it explicitly.
    (reviewSession as? AutoCloseable)?.close()
    reviewSession = null
  }

  // Decks pooled on the watch (switchable offline) and the full list known from the phone.
  var cachedDecks by mutableStateOf<List<PoolDeckSummary>>(emptyList())
    private set

  var knownDecks by mutableStateOf<List<Pair<Long, String>>>(emptyList())
    private set

  // Holds the splash screen until the first load, so a cold start doesn't flash the empty state.
  var decksLoaded by mutableStateOf(false)
    private set

  fun loadDecks() {
    viewModelScope.launch { refreshDecks() }
  }

  /** [loadDecks] for callers that need the new counts. */
  suspend fun refreshDecks() {
    val app = getApplication<Application>()
    try {
      val cached = withContext(Dispatchers.IO) { app.deckSummariesNow() }
      val known =
        if (app.serverDecks.isActive) {
          emptyList()
        } else {
          withContext(Dispatchers.IO) { loadKnownDecks(app.filesDir) }
        }
      cachedDecks = cached
      knownDecks = known
      Log.d(TAG, "Loaded ${cached.size} pooled decks, ${known.size} known decks.")
    } finally {
      decksLoaded = true
    }
  }

  /** The picker list: every known deck plus any pooled deck, annotated with what is due now. */
  internal fun deckEntries(): List<DeckEntry> {
    val pooledById = cachedDecks.associateBy { it.deckId }
    val byId = LinkedHashMap<Long, DeckEntry>()
    for ((id, name) in knownDecks) {
      byId[id] = DeckEntry(id, name, pooledById[id]?.dueNow)
    }
    for (deck in cachedDecks) {
      if (!byId.containsKey(deck.deckId)) {
        byId[deck.deckId] = DeckEntry(deck.deckId, deck.name, deck.dueNow)
      }
    }
    return byId.values.toList()
  }
}

/** Today's review of [deckId], from the sync server's collection or the phone's pool. Blocks. */
internal suspend fun openSession(
  context: Context,
  deckId: Long,
  nowMs: Long,
): ReviewSessionInterface =
  if (context.serverDecks.isActive) {
    context.serverDecks.session(deckId)
  } else {
    ReviewSession.fromPool(deckId, nowMs, utcOffsetSecs(nowMs))
  }

internal fun encodeScreen(screen: WatchScreen): String =
  when (screen) {
    is WatchScreen.Decks -> "decks:${screen.folderPath}"
    WatchScreen.Settings -> "settings"
    WatchScreen.About -> "about"
    WatchScreen.SyncServer -> "sync_server"
    WatchScreen.Review -> "review"
  }

internal fun decodeScreen(encoded: String): WatchScreen? =
  when {
    encoded.startsWith("decks:") -> WatchScreen.Decks(encoded.removePrefix("decks:"))
    encoded == "settings" -> WatchScreen.Settings
    encoded == "about" -> WatchScreen.About
    encoded == "sync_server" -> WatchScreen.SyncServer
    encoded == "review" -> WatchScreen.Review
    else -> null
  }
