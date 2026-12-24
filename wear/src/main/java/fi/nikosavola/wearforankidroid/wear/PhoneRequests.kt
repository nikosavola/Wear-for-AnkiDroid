package fi.nikosavola.wearforankidroid.wear

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.wearos_core.CoreException
import uniffi.wearos_core.poolNeedsReconcile

private const val TAG = "WatchMainActivity"
private const val DOWNLOAD_TIMEOUT_MS = 20_000L

/**
 * Send [payload] to [path] on every connected phone node, off the main thread. Callbacks run on the
 * main thread: [onNotConnected] when no node is reachable, [onSent] after a successful broadcast,
 * [onError] on failure (all default to no-ops for fire-and-forget sends).
 */
private fun MainActivity.sendToPhone(
  path: String,
  payload: ByteArray = ByteArray(0),
  onNotConnected: () -> Unit = {},
  onSent: () -> Unit = {},
  onError: (Exception) -> Unit = {},
) {
  scope.launch(Dispatchers.IO) {
    try {
      val sent = sendToConnectedPhones(this@sendToPhone, path, payload)
      launch(Dispatchers.Main) { if (sent == 0) onNotConnected() else onSent() }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to send $path to phone: ${e.message}", e)
      launch(Dispatchers.Main) { onError(e) }
    }
  }
}

/**
 * Reconcile a deck's cached queue with AnkiDroid's real schedule: re-request its batch without
 * opening a session or showing the sync arc (no pendingDeckId). The batch is fetched live from
 * AnkiDroid, so it reflects the answers just written back, and it refreshes the local cache. The
 * next open then shows the true next-due, not the in-session requeue approximation. Best-effort: on
 * failure the deck converges on the next manual open or refresh.
 */
internal fun MainActivity.reconcileIfStale(deckId: Long) {
  scope.launch {
    val stale =
      withContext(Dispatchers.IO) {
        try {
          poolNeedsReconcile(deckId, systemWatchClock.nowMs())
        } catch (e: CoreException) {
          Log.w(TAG, "Couldn't check deck $deckId's pool age: ${e.message}")
          false
        }
      }
    if (stale) silentlyRefreshDeck(deckId)
  }
}

/** Silent reconcile refresh after write-back; failures converge on the next open, so no toasts. */
private fun MainActivity.silentlyRefreshDeck(deckId: Long) {
  sendToPhone(WearPaths.REQUEST_DECK, deckId.toString().toByteArray())
}

internal fun MainActivity.requestDeckFromPhone(deckId: Long) =
  requestFromPhone(
    deckId,
    WearPaths.REQUEST_DECK,
    deckId.toString().toByteArray(),
    isNew = false,
  ) {
    "Syncing deck from phone..."
  }

/**
 * One on-demand request to the phone with the shared pending/timeout plumbing: the deck goes into
 * [pendingDeckId] so the sync arc shows until its batch lands, and [startDownloadTimeout] clears it
 * if the phone never answers. Failures clear the arc and surface as the failure dialog.
 */
private fun MainActivity.requestFromPhone(
  deckId: Long,
  path: String,
  payload: ByteArray,
  isNew: Boolean,
  sentToast: () -> String,
) {
  pendingDeckId = deckId
  pendingIsNew = isNew
  sendToPhone(
    path,
    payload,
    onNotConnected = {
      pendingDeckId = null // stop the sync arc; nothing is coming
      phoneFailure = "Phone not connected"
    },
    onSent = {
      toast(sentToast())
      startDownloadTimeout(deckId)
    },
    onError = {
      pendingDeckId = null
      phoneFailure = "Couldn't reach phone"
    },
  )
}

/** Stop the sync-progress arc if the phone never sends the batch, so it does not spin forever. */
private fun MainActivity.startDownloadTimeout(deckId: Long) {
  scope.launch {
    kotlinx.coroutines.delay(DOWNLOAD_TIMEOUT_MS)
    if (pendingDeckId == deckId) {
      pendingDeckId = null
      pendingIsNew = false
      phoneFailure = "Phone didn't respond"
    }
  }
}

/**
 * Refresh several decks' pools from the phone without opening sessions or the one-deck sync arc (a
 * folder refresh). Each arriving batch lands in the pool on its own; failures surface on the next
 * single-deck refresh.
 */
internal fun MainActivity.refreshDecksSilently(deckIds: List<Long>) {
  if (deckIds.isEmpty()) return
  deckIds.forEach { id -> sendToPhone(WearPaths.REQUEST_DECK, id.toString().toByteArray()) }
  toast("Refreshing ${deckIds.size} decks...")
}

/** Ask the phone for [count] new cards of [deckId] to study ahead; auto-loads when it arrives. */
internal fun MainActivity.requestNewCardsFromPhone(deckId: Long, count: Int) =
  requestFromPhone(deckId, WearPaths.REQUEST_NEW, "$deckId:$count".toByteArray(), isNew = true) {
    "Fetching $count new cards..."
  }

/** The one Sync action: hands over buffered reviews and asks for the current deck list. */
internal fun MainActivity.syncWithPhone() {
  triggerAnswersSync(quiet = true)
  refreshPhoneCompanion()
  sendToPhone(
    WearPaths.REQUEST_DECKS,
    onNotConnected = { phoneFailure = "Phone not connected" },
    onSent = { toast("Syncing with your phone...") },
    onError = { phoneFailure = "Couldn't reach phone" },
  )
}

/**
 * Re-check the connected phone for the companion app, so the deck list can prompt to install it.
 */
internal fun MainActivity.refreshPhoneCompanion() {
  scope.launch(Dispatchers.IO) {
    val installed = phoneCompanionInstalled(this@refreshPhoneCompanion)
    launch(Dispatchers.Main) { phoneCompanionPresent = installed }
  }
}

/** Open this app's Play Store page on the phone; the watch cannot install it itself. */
internal fun MainActivity.installPhoneCompanion() {
  toast("Opening on your phone...")
  scope.launch {
    if (openOnPhone(this@installPhoneCompanion, playStoreUrl(this@installPhoneCompanion))) {
      toast("Opened Play Store on your phone")
    } else {
      toast("Open the Play Store on your phone to install it")
    }
  }
}

/** [onUnreachable] should show the address, so it can be typed in by hand. */
internal fun MainActivity.openPrivacyPolicy(onUnreachable: () -> Unit) {
  toast("Opening on your phone...")
  scope.launch {
    if (openOnPhone(this@openPrivacyPolicy, "https://$PRIVACY_POLICY_ADDRESS")) {
      toast("Opened on your phone")
    } else {
      onUnreachable()
    }
  }
}
