package fi.nikosavola.wearforankidroid.wear

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import androidx.wear.compose.foundation.padding
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.navigation3.rememberSwipeDismissableSceneStrategy
import fi.nikosavola.wearforankidroid.wear.server.CollectionSession
import fi.nikosavola.wearforankidroid.wear.server.ServerCountsWorker
import fi.nikosavola.wearforankidroid.wear.server.ServerMediaWorker
import fi.nikosavola.wearforankidroid.wear.server.ServerSyncWorker
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.wearos_core.*

/**
 * A screen on the wear back stack. [Decks] carries the `::` folder being browsed, so descending
 * into a folder pushes another [Decks] and the back gesture pops it.
 */
internal sealed interface WatchScreen {
  data class Decks(val folderPath: String) : WatchScreen

  data object Settings : WatchScreen

  data object About : WatchScreen

  data object SyncServer : WatchScreen

  /** The card in front of the user; falls back to the finished recap if the queue empties. */
  data object Review : WatchScreen
}

class MainActivity : ComponentActivity() {
  companion object {
    private const val TAG = "WatchMainActivity"
    private val MAX_WAIT_FOR_SOUND = 3.seconds
    /** Deck to open on launch, set by the AppFunctions "startReview" intent. */
    internal const val EXTRA_OPEN_DECK_ID = "open_deck_id"
  }

  // Deck-list, screen-stack and live-session state lives in the ViewModel so it survives
  // recreation; this Activity stays the review/sync controller (TTS, Data Layer, receiver).
  internal val vm: WatchViewModel by viewModels()

  internal val reviewSession: ReviewSessionInterface?
    get() = vm.reviewSession

  /** Counts how often a sync had the review on screen look at its collection again. */
  internal var sessionReloads by mutableIntStateOf(0)

  internal var cardCompletedTrigger: Int
    get() = vm.cardCompletedTrigger
    set(value) {
      vm.cardCompletedTrigger = value
    }

  internal var outstandingAnswersCount by mutableIntStateOf(0)
  // Age (seconds) of the oldest un-synced review, to nudge the user when reviews go stale.
  internal var outstandingOldestSecs by mutableLongStateOf(0L)
  // Reviews completed since local midnight (motivational counter).
  internal var reviewedToday by mutableIntStateOf(0)
  internal val settings by lazy { WatchSettings(this) }
  // True while the review's type-in field is focused (the IME is up); see WearAppScreen.
  internal var typeAnswerFocused by mutableStateOf(false)

  // The back stack of screens, rooted at the deck picker; descending into folders, opening
  // settings, entering a review and its card screen each push an entry.
  internal val backStack: MutableList<WatchScreen>
    get() = vm.backStack

  // The deck the user is waiting for. Opening another one ends the wait, so a late batch can't
  // replace the review on screen.
  internal var download: Download? by mutableStateOf(null)
  // The deck currently open in a review session (for requesting more new cards of it).
  internal val activeDeckId: Long?
    get() = vm.activeDeckId

  internal var signingIn by mutableStateOf(false)

  // Failures to surface as a transient M3 dialog; null means none is showing.
  internal var phoneFailure by mutableStateOf<String?>(null)
  internal var serverFailure by mutableStateOf<String?>(null)
  internal var unsentReviews by mutableStateOf<UnsentReviews?>(null)
  // Whether a connected phone has the companion app; null while no phone is connected or unknown.
  internal var phoneCompanionPresent by mutableStateOf<Boolean?>(null)

  internal lateinit var readAloud: ReadAloud
    private set

  internal val scope
    get() = lifecycleScope

  // Lint sees fragment 1.1.0 on the compile classpath (via the complications library), but this is
  // a ComponentActivity, not a FragmentActivity, so the old-fragment bug cannot occur.
  @SuppressLint("InvalidFragmentVersionForActivityResult")
  private val notificationPermission =
    registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
      if (granted) refreshOngoing()
    }

  internal val syncReceiver =
    object : BroadcastReceiver() {
      override fun onReceive(context: Context?, intent: Intent?) {
        Log.d(TAG, "Sync broadcast received: ${intent?.action}")
        when (intent?.action) {
          WearSyncService.ACTION_BATCH_UPDATED -> {
            vm.loadDecks()
            val arrived = intent.getLongExtra(WearSyncService.EXTRA_DECK_ID, -1L)
            vm.dropLeftSession(arrived)
            val wanted = download?.takeIf { it.deckId == arrived }
            if (wanted != null) loadDeckSession(arrived, toastIfEmptyNew = wanted.newCards)
          }
          WearSyncService.ACTION_ANSWERS_CLEARED -> {
            updateOutstandingCount()
            // The phone just applied our answers to AnkiDroid; reconcile the last-reviewed deck
            // with AnkiDroid's real schedule, but only once its pool has aged (see the core).
            activeDeckId?.let { reconcileIfStale(it) }
          }
          WearSyncService.ACTION_DECKS_UPDATED -> {
            vm.loadDecks()
          }
        }
      }
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    installSplashScreen().setKeepOnScreenCondition { !vm.decksLoaded }
    super.onCreate(savedInstanceState)

    // The Rust core database is initialised by WearApp.onCreate.

    readAloud = ReadAloud(this, settings, sounds)

    updateOutstandingCount()
    refreshPhoneCompanion()
    scope.launch { sendTextScale(this@MainActivity) }
    scope.launch { followServerSyncs() }
    // The app may have been killed right after signing in.
    if (serverDecks.isActive) scope.launch { startWithServer() }

    // Catch-up flush for grades from an earlier session that never got an explicit sync (backed out
    // of a review, or the send failed out of range). They would otherwise sit buffered until the
    // user notices the nudge. The worker does nothing when the buffer is empty, and once
    // putDataItem succeeds the Data Layer guarantees delivery to the phone.
    AnswerUploadWorker.scheduleNow(this)

    val filter =
      IntentFilter().apply {
        addAction(WearSyncService.ACTION_BATCH_UPDATED)
        addAction(WearSyncService.ACTION_ANSWERS_CLEARED)
        addAction(WearSyncService.ACTION_DECKS_UPDATED)
      }
    // Context.RECEIVER_NOT_EXPORTED itself is API 33+; ContextCompat.registerReceiver handles the
    // pre-33 case, so the flag is not passed straight to the platform (minSdk is 30).
    androidx.core.content.ContextCompat.registerReceiver(
      this,
      syncReceiver,
      filter,
      androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
    )

    setContent { WearAppScreen() }
    // AppScaffold paints the background; the window's own would be a second full-screen fill under
    // it on every frame. The starting window still uses the theme background.
    window.setBackgroundDrawable(null)
    // After process death the relaunch intent still carries the deck extra; the ViewModel has
    // already restored that session, so only a fresh launch opens the deck from it.
    if (savedInstanceState == null) openDeckFrom(intent)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    openDeckFrom(intent)
  }

  /** Open the deck an assistant asked for (the AppFunctions "startReview" intent). */
  private fun openDeckFrom(intent: Intent) {
    // The demo deck's id is negative, so no id can stand for "none".
    if (!intent.hasExtra(EXTRA_OPEN_DECK_ID)) return
    val deckId = intent.getLongExtra(EXTRA_OPEN_DECK_ID, 0L)
    intent.removeExtra(EXTRA_OPEN_DECK_ID)
    // The ongoing-activity chip carries the deck too; tapping it must not restart a live session.
    if (vm.resumeReview(deckId)) download = null else loadDeckSession(deckId)
  }

  override fun onDestroy() {
    super.onDestroy()
    unregisterReceiver(syncReceiver)
    readAloud.close()
    // The ViewModel frees the native session; recreation must keep it.
    if (isFinishing && !isChangingConfigurations) ReviewOngoing.hide(this)
  }

  override fun onStart() {
    super.onStart()
    // Cards come due while the app is away.
    vm.loadDecks()
    if (serverDecks.isActive) {
      vm.viewModelScope.launch {
        serverDecks.updateCounts()
        vm.refreshDecks()
        updateOutstandingCount()
      }
    }
  }

  override fun onStop() {
    super.onStop()
    // The screen going dark is no reason to cut a card off.
    if (isScreenOn()) readAloud.stop()
    if (serverDecks.isActive) {
      ServerSyncWorker.now(this)
      ServerCountsWorker.schedule(this)
    }
    // Leaving mid-session hands the buffered grades over without waiting for the next launch.
    AnswerUploadWorker.scheduleNow(this)
    // Grades change the due counts the tile, complication and widget show, so refresh them once on
    // the way out, not after every card.
    WearSurfaceUpdater.requestRefresh(this)
  }

  /** Push a screen onto the back stack (folders, settings, session, review). */
  internal fun pushScreen(screen: WatchScreen) {
    backStack.add(screen)
  }

  /** What a system back does. */
  internal fun goBack() {
    if (backStack.size <= 1) return
    if (backStack.last() == WatchScreen.Review) {
      vm.leaveReview()
    } else {
      backStack.removeAt(backStack.lastIndex)
    }
  }

  /** Free the native [ReviewSession] and drop its [WatchScreen.Review] entry. */
  internal fun clearSession() {
    vm.replaceSession(null, null)
    backStack.removeAll { it == WatchScreen.Review }
    ReviewOngoing.hide(this)
  }

  /** Mirror the review on screen into the ongoing activity; hidden once the queue is done. */
  internal fun refreshOngoing() {
    val session = reviewSession?.takeIf { it.getCurrentCard() != null }
    val deckId = activeDeckId.takeIf { backStack.lastOrNull() == WatchScreen.Review }
    if (session == null || deckId == null) {
      ReviewOngoing.hide(this)
    } else {
      ReviewOngoing.show(this, deckId, session.getDeckName(), session.getProgressString())
    }
  }

  /** Ask for notifications in context (starting a review), which the ongoing activity needs. */
  internal fun requestReviewNotificationsIfNeeded() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !ReviewOngoing.canPost(this)) {
      notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }
  }

  /**
   * Build a review session from the deck's pooled cards, entirely offline. When [toastIfEmptyNew]
   * is set (a "learn new cards" request), warn if nothing studyable came back once the session is
   * loaded.
   */
  private fun loadDeckSession(deckId: Long, toastIfEmptyNew: Boolean = false) {
    download = null
    val app = applicationContext
    // viewModelScope: a load in flight across a recreation still lands in the kept session.
    vm.viewModelScope.launch {
      try {
        // Building today's queue from the pool is blocking SQLite work; keep it off the main
        // thread.
        val session = withContext(Dispatchers.IO) { openSession(app, deckId) }
        vm.replaceSession(session, deckId)
        // Already on top when a learn-new-cards request reloads the deck.
        if (backStack.lastOrNull() != WatchScreen.Review) backStack.add(WatchScreen.Review)
        if (session.getCurrentCard() != null) requestReviewNotificationsIfNeeded()
        Log.i(
          TAG,
          "Loaded deck '${session.getDeckName()}' with ${session.getTotalCards()} cards from pool.",
        )
        if (toastIfEmptyNew && session.getTotalCards() == 0) {
          Toast.makeText(
              app,
              "No more new cards in this deck.",
              Toast.LENGTH_LONG,
            )
            .show()
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Failed to load pooled deck $deckId: ${e.message}", e)
        Toast.makeText(app, "Could not open deck.", Toast.LENGTH_SHORT).show()
      }
    }
  }

  /** Study [count] new cards of [deckId] beyond today's limit. */
  internal fun learnNewCards(deckId: Long, count: Int) {
    if (!serverDecks.isActive) return requestNewCardsFromPhone(deckId, count)
    // Stopping a sync can take a moment, and another tap would allow twice as many.
    if (download?.deckId == deckId) return
    val wait = Download(deckId, newCards = true).also { download = it }
    vm.viewModelScope.launch {
      val isAllowed = serverDecks.allowMoreNewCards(deckId, count)
      // Another deck was opened meanwhile.
      if (download !== wait) return@launch
      download = null
      if (isAllowed) {
        loadDeckSession(deckId, toastIfEmptyNew = true)
      } else {
        toast("Could not open deck.")
      }
    }
  }

  /** Pick a deck: open it offline if it is pooled, otherwise download it from the phone. */
  internal fun selectDeck(deckId: Long) {
    download = null
    if (vm.resumeReview(deckId)) return
    scope.launch {
      try {
        val pooled = serverDecks.isActive || withContext(Dispatchers.IO) { poolHasDeck(deckId) }
        if (pooled) {
          loadDeckSession(deckId)
        } else {
          requestDeckFromPhone(deckId)
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Failed to check pooled deck $deckId: ${e.message}", e)
        requestDeckFromPhone(deckId)
      }
    }
  }

  /** Show a short toast; [length] defaults to short like most call sites want. */
  internal fun toast(message: String, length: Int = Toast.LENGTH_SHORT) {
    Toast.makeText(this, message, length).show()
  }

  /** Pool the built-in demo deck, for trying the app on a watch with no paired phone. */
  internal fun loadDemoDeck() {
    scope.launch {
      try {
        withContext(Dispatchers.IO) { installDemoDeck(filesDir) }
        vm.loadDecks()
        WearSurfaceUpdater.refresh(this@MainActivity)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Couldn't load the demo deck: ${e.message}", e)
        toast("Couldn't load the demo deck")
      }
    }
  }

  /**
   * Drop the decks' pooled copies from the watch. They stay in the known list as "Tap to download",
   * so this frees the pool's storage without hiding the decks; a deck with its session open has
   * that session closed too.
   */
  internal fun removeDecksFromWatch(deckIds: List<Long>) {
    if (deckIds.isEmpty()) return
    scope.launch {
      try {
        // The keep list is read fresh from the pool: a stale cached list could forget a deck the
        // user never asked to remove.
        val keep =
          withContext(Dispatchers.IO) {
            poolSummariesNow().map { it.deckId }.filterNot { it in deckIds }
          }
        withContext(Dispatchers.IO) { poolForgetDecks(keep) }
        val active = activeDeckId
        if (active != null && deckIds.contains(active)) clearSession()
        vm.loadDecks()
        toast(if (deckIds.size == 1) "Removed from watch" else "Removed ${deckIds.size} decks")
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Couldn't remove decks $deckIds: ${e.message}", e)
        toast("Couldn't remove")
      }
    }
  }

  internal fun updateOutstandingCount() {
    scope.launch(Dispatchers.IO) {
      try {
        val stats = bufferedAnswerStats()
        outstandingAnswersCount = stats.count
        outstandingOldestSecs = stats.oldestAgeSecs
        reviewedToday = reviewedTodayNow()
        Log.d(TAG, "Outstanding buffered reviews: ${stats.count}, oldest ${stats.oldestAgeSecs}s")
      } catch (e: Exception) {
        Log.e(TAG, "Failed to query buffered answers: ${e.message}")
      }
    }
  }

  internal fun answerCardSafely(
    session: ReviewSessionInterface,
    card: WearosCard,
    ease: Int,
    duration: Long,
    onDone: () -> Unit = {},
  ) {
    val app = applicationContext
    // viewModelScope so a grade in flight across a recreation still moves the kept session on.
    vm.viewModelScope.launch {
      try {
        Log.d(TAG, "Answering card with ease: $ease, duration: $duration")
        if (session is CollectionSession) {
          serverDecks.aheadOfSync {
            session.answerCard(card.id, ease, duration)
            serverDecks.reviewed()
          }
        } else {
          withContext(Dispatchers.IO) { session.answerCard(ease, duration) }
        }
        updateOutstandingCount()
        // The grade moved the card in the pool, so the picker's due counts are stale.
        vm.loadDecks()
        // Hand the grade over soon without putting on every single answer (each put triggers a full
        // write-back pass on the phone).
        if (serverDecks.isActive) {
          ServerSyncWorker.afterGrade(app)
        } else {
          AnswerUploadWorker.scheduleDebounced(app)
        }
        cardCompletedTrigger++ // Increment to force recomposition of the review screen!
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        // The core restores the card on a failed buffer write (loud-failure contract) so the user
        // can re-grade. Tell them, or the screen sits on the same card and looks dead.
        Log.e(TAG, "Failed to answer card securely via Rust FFI: ${e.message}", e)
        if (serverDecks.isActive) cardCompletedTrigger++
        Toast.makeText(app, "Couldn't save review, try again", Toast.LENGTH_SHORT).show()
      } finally {
        onDone()
      }
    }
  }

  private var undoing: Job? = null

  /**
   * Undo the last grade: Rust steps the queue back and drops the buffered answer; refresh the UI.
   */
  internal fun undoLastAnswer(session: ReviewSessionInterface) {
    // A second tap would take back another one.
    if (undoing?.isActive == true) return
    undoing =
      vm.viewModelScope.launch {
        try {
          if (session is CollectionSession) {
            val undone = serverDecks.aheadOfSync {
              session.undoLastAnswer().also { serverDecks.reviewed() }
            }
            if (undone == null) toast(getString(R.string.undo_too_late))
          } else {
            withContext(Dispatchers.IO) { session.undoLastAnswer() }
          }
          updateOutstandingCount()
          // On its own, because Play services can take its time and the next undo doesn't wait for
          // it.
          if (!serverDecks.isActive) {
            vm.viewModelScope.launch { withdrawUndoneAnswer(applicationContext) }
          }
          // Undo reverted the card in the pool, so the picker's due counts are stale.
          vm.loadDecks()
          cardCompletedTrigger++ // recompose the review screen onto the restored card
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.e(TAG, "Undo failed: ${e.message}", e)
        }
      }
  }

  internal fun setReadAloud(on: Boolean) {
    settings.ttsEnabled = on
    if (!on) readAloud.stop()
    // The sounds of the next days are only kept while they are played.
    if (on && serverDecks.isActive) ServerMediaWorker.start(applicationContext)
  }

  // The download that a side waits for, and since when.
  private var awaited: Pair<Job, TimeMark>? = null

  /** Reads one side of a card, after waiting a moment for recordings that aren't here yet. */
  internal suspend fun readSide(text: String, soundNames: Set<String>) {
    readAloud.stop()
    if (settings.ttsEnabled && soundNames.isNotEmpty()) {
      // In its own job, because a request can't be broken off.
      val download = scope.launch { serverSounds.fetch(soundNames) }
      // Away from the server it runs into a timeout, and not every card has to wait for that.
      val since =
        awaited?.takeIf { (request) -> request.isActive }?.second
          ?: TimeSource.Monotonic.markNow().also { awaited = download to it }
      withTimeoutOrNull(MAX_WAIT_FOR_SOUND - since.elapsedNow()) { download.join() }
    }
    // Not when the user has left meanwhile. The screen going dark is no reason to be silent.
    val isHere = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) || !isScreenOn()
    if (isHere) readAloud.read(text, soundNames)
  }

  private fun isScreenOn() = getSystemService(PowerManager::class.java).isInteractive

  @Composable
  internal fun WearAppScreen() {
    AnkiWearTheme {
      Box(modifier = Modifier.fillMaxSize()) {
        AppScaffold {
          // Swipe-right-to-dismiss + predictive back come from the Wear scene strategy; hardware
          // and gesture back both route through onBack. At the root entry back is disabled and the
          // system exits. While the type-in field is focused the gesture is off: an edge swipe
          // mid-typing would pop the review and throw away the typed text. The Wear flag cannot
          // separate swipe from back, so back goes with it; in practice BACK closes the IME first,
          // which unfocuses the field and re-enables both before the pop lands, so back still
          // leaves.
          NavDisplay(
            backStack = backStack,
            onBack = { goBack() },
            sceneStrategies =
              listOf(
                rememberSwipeDismissableSceneStrategy(
                  isUserSwipeEnabled =
                    backStack.lastOrNull() != WatchScreen.Review || !typeAnswerFocused,
                ),
              ),
            entryProvider =
              entryProvider<WatchScreen> {
                entry<WatchScreen.Decks> { WelcomeScreen(it.folderPath) }
                entry<WatchScreen.Settings> { SettingsScreen() }
                entry<WatchScreen.About> { AboutScreen() }
                entry<WatchScreen.SyncServer> { SyncServer() }
                entry<WatchScreen.Review> { ReviewScreen() }
              },
          )
          // Drawn after the navigation host so a phone-communication failure overlays whichever
          // screen is on top.
          FailureDialog(
            message = phoneFailure ?: serverFailure,
            isPhone = phoneFailure != null,
          ) {
            phoneFailure = null
            serverFailure = null
          }
        }
        LaunchedEffect(reviewSession, cardCompletedTrigger, backStack.lastOrNull()) {
          refreshOngoing()
        }
        // While a deck/new-card batch is downloading from the phone, sweep an indeterminate arc
        // around the round edge (the Data Layer transfer exposes no fraction). Cleared when the
        // batch arrives or the request times out.
        if (download != null) {
          androidx.wear.compose.material3.CircularProgressIndicator(
            modifier = Modifier.fillMaxSize().padding(2.dp),
          )
        }
      }
    }
  }

  /** The card in front of the user; falls back to the finished recap if the queue empties. */
  @Composable
  private fun ReviewScreen() {
    val session = reviewSession ?: return
    val currentCard = remember(session, cardCompletedTrigger) { session.getCurrentCard() }
    if (currentCard == null) {
      FinishedScreen(session)
    } else {
      // Every presentation starts fresh (unrevealed, scrolled to the top, timer reset), even when
      // a requeued card comes straight back with the same id.
      key(session, cardCompletedTrigger) { ReviewCardScreen(session, currentCard) }
    }
  }
}
