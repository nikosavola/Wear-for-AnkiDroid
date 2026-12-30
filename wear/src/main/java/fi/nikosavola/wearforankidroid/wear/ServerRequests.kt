package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import fi.nikosavola.wearforankidroid.collection.SignInOutcome
import fi.nikosavola.wearforankidroid.collection.SyncOutcome
import fi.nikosavola.wearforankidroid.collection.SyncServerUrl
import fi.nikosavola.wearforankidroid.wear.server.CollectionSession
import fi.nikosavola.wearforankidroid.wear.server.LossDialog
import fi.nikosavola.wearforankidroid.wear.server.ServerDecks
import fi.nikosavola.wearforankidroid.wear.server.ServerMedia
import fi.nikosavola.wearforankidroid.wear.server.ServerMediaWorker
import fi.nikosavola.wearforankidroid.wear.server.ServerSyncWorker
import fi.nikosavola.wearforankidroid.wear.server.SyncServerActions
import fi.nikosavola.wearforankidroid.wear.server.SyncServerScreen
import fi.nikosavola.wearforankidroid.wear.server.message
import fi.nikosavola.wearforankidroid.wear.server.serverUnreachableText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.wearos_core.CoreException
import uniffi.wearos_core.PoolDeckSummary
import uniffi.wearos_core.getBufferedAnswers
import uniffi.wearos_core.poolCardIds
import uniffi.wearos_core.poolForgetDecks
import uniffi.wearos_core.removeBufferedAnswers
import uniffi.wearos_core.reviewsSince

/** The decks for using the watch without a phone. One per process. */
internal val Context.serverDecks: ServerDecks
  get() = (applicationContext as WearApp).serverDecks

internal val Context.pictures: PictureStore
  get() = (applicationContext as WearApp).pictures

internal val Context.sounds: MediaFiles
  get() = (applicationContext as WearApp).sounds

internal val Context.serverPictures: ServerMedia
  get() = (applicationContext as WearApp).serverPictures

internal val Context.serverSounds: ServerMedia
  get() = (applicationContext as WearApp).serverSounds

/** Every deck on the watch with its cards due now, from the phone or the sync server. */
internal fun Context.deckSummariesNow(): List<PoolDeckSummary> =
  if (serverDecks.isActive) serverDecks.counts() else poolSummariesNow()

/** How much was reviewed today, on the watch or, with a sync server, on any device. */
internal fun Context.reviewedTodayNow(): Int =
  if (serverDecks.isActive) serverDecks.reviewedToday else reviewsSince(localMidnightSecs())

@Composable
internal fun MainActivity.SyncServer() {
  val server = serverDecks
  val account by server.account.collectAsStateWithLifecycle()
  val syncState by server.state.collectAsStateWithLifecycle()
  // A quick sync can be over before the state above is seen to change.
  val syncs by server.syncs.collectAsStateWithLifecycle()
  SyncServerScreen(
    account = account,
    syncState = syncState,
    lastSyncMillis = remember(syncs, account) { server.lastSyncMillis },
    signingIn = signingIn,
    blocker = remember(syncState, syncs, account) { server.blocker },
    actions =
      SyncServerActions(
        signIn = { url, username, password -> signInToServer(url, username, password) },
        sync = { syncWithServer() },
        useServerCopy = { syncWithServer(replaceLocal = true) },
        signOut = {
          vm.viewModelScope.launch {
            clearSession()
            withContext(NonCancellable) {
              ServerSyncWorker.stop(applicationContext)
              server.signOut()
              vm.refreshDecks()
              sendToPhone(WearPaths.REQUEST_DECKS)
              WearSurfaceUpdater.refresh(applicationContext)
            }
          }
        },
      ),
  )
  val unsent = unsentReviews
  LossDialog(
    visible = unsent != null,
    question =
      pluralStringResource(R.plurals.lose_reviews_question, unsent?.count ?: 0, unsent?.count ?: 0),
    warning = stringResource(R.string.lose_reviews_warning),
    yes = R.string.sign_in_anyway,
    no = R.string.keep_waiting,
    onDismiss = { unsentReviews = null },
    onConfirm = { unsent?.signInAnyway() },
  )
}

/** Reviews that can't reach the phone any more once the watch is signed in to a server. */
internal class UnsentReviews(val count: Int, val signInAnyway: () -> Unit)

private fun answersForPhone() = getBufferedAnswers().filter { it.deckId != DEMO_DECK_ID }

private fun MainActivity.signInToServer(
  url: SyncServerUrl,
  username: String,
  password: String,
  mayLose: Set<String> = emptySet(),
) {
  signingIn = true
  vm.viewModelScope.launch {
    val losesNoOthers = { answersForPhone().all { it.id in mayLose } }
    // Also when the user leaves, or the account would be there without its syncs.
    val outcome =
      withContext(NonCancellable) {
        // Asked once more after a slow login, which leaves time for other reviews.
        val signedIn = serverDecks.signIn(url, username, password, mayReplacePhone = losesNoOthers)
        if (signedIn is SignInOutcome.SignedIn) startWithServer()
        signedIn
      }
    signingIn = false
    if (outcome == null) {
      val unsent = withContext(Dispatchers.IO) { answersForPhone().map { it.id }.toSet() }
      unsentReviews =
        UnsentReviews(unsent.size) { signInToServer(url, username, password, mayLose = unsent) }
      return@launch
    }
    val problem = textFor(outcome)
    if (problem == null) {
      clearSession()
      updateOutstandingCount()
      syncWithServer()
    } else {
      serverFailure = getString(problem)
    }
  }
}

/** Everything that goes with being signed in. Does no harm when it is done already. */
internal suspend fun Context.startWithServer() {
  forgetPhonesCards()
  ServerSyncWorker.startRegular(applicationContext)
}

/** After signing out they would come back as they were, due again although reviewed since. */
private suspend fun Context.forgetPhonesCards() =
  withContext(Dispatchers.IO) {
    try {
      removeBufferedAnswers(answersForPhone().map { it.id })
      withdrawAnswers(this@forgetPhonesCards)
      poolForgetDecks(listOf(DEMO_DECK_ID))
      CardImageCache.pruneImages(this@forgetPhonesCards, poolCardIds().toSet())
    } catch (e: CoreException) {
      Log.w("ServerRequests", "The phone's cards are still stored: ${e.message}")
    }
  }

/** What to tell the user about it, if it failed. */
@StringRes
private fun Context.textFor(outcome: SignInOutcome): Int? =
  when (outcome) {
    is SignInOutcome.SignedIn -> null
    SignInOutcome.WrongPassword -> R.string.wrong_password
    is SignInOutcome.Failed -> textFor(outcome)
  }

@StringRes
private fun Context.textFor(failure: SignInOutcome.Failed): Int {
  Log.w("ServerRequests", "Sign-in failed: ${failure.detail}")
  val offline = failure.reason == SyncOutcome.Reason.NETWORK
  return if (offline) serverUnreachableText() else R.string.sign_in_failed
}

internal fun MainActivity.syncWithServer(replaceLocal: Boolean = false) {
  if (replaceLocal) clearSession()
  vm.viewModelScope.launch {
    val outcome = serverDecks.sync(replaceLocal)
    WearSurfaceUpdater.refresh(applicationContext)
    if (outcome is SyncOutcome.Synced) {
      ServerMediaWorker.start(applicationContext)
    } else if (outcome != null) {
      toast(getString(outcome.message()))
    }
  }
}

/** Follows the syncs, also those in the background, with the counts and the review on screen. */
internal suspend fun MainActivity.followServerSyncs() {
  serverDecks.syncs.drop(1).collect {
    val session = reviewSession as? CollectionSession
    val sameCard = session == null || serverDecks.reload(session)
    if (!sameCard) cardCompletedTrigger++
    sessionReloads++
    vm.refreshDecks()
  }
}
