package fi.nikosavola.wearforankidroid.wear

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.wearos_core.CoreException
import uniffi.wearos_core.poolNeedsReconcile

private const val TAG = "WatchMainActivity"
private const val DOWNLOAD_TIMEOUT_MS = 20_000L

/** A deck being fetched from the phone, which opens once its batch arrives. */
internal class Download(val deckId: Long, val newCards: Boolean)

/**
 * Send [payload] to [path] on every connected phone. Returns what to tell the user if it failed.
 */
internal suspend fun MainActivity.sendToPhone(
  path: String,
  payload: ByteArray = ByteArray(0),
): String? =
  try {
    val sent =
      withContext(Dispatchers.IO) { sendToConnectedPhones(this@sendToPhone, path, payload) }
    if (sent == 0) "Phone not connected" else null
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    Log.e(TAG, "Failed to send $path to phone: ${e.message}", e)
    "Couldn't reach phone"
  }

/**
 * Reconcile a deck's cached queue with AnkiDroid's real schedule: re-request its batch without
 * opening a session or showing the sync arc. The batch is fetched live from AnkiDroid, so it
 * reflects the answers just written back, and it refreshes the local cache. The next open then
 * shows the true next-due, not the in-session requeue approximation. Best-effort: on failure the
 * deck converges on the next manual open or refresh.
 */
internal fun MainActivity.reconcileIfStale(deckId: Long) {
  scope.launch {
    val stale =
      withContext(Dispatchers.IO) {
        try {
          poolNeedsReconcile(deckId, System.currentTimeMillis())
        } catch (e: CoreException) {
          Log.w(TAG, "Couldn't check deck $deckId's pool age: ${e.message}")
          false
        }
      }
    // Failures converge on the next open, so they are not shown.
    if (stale) sendToPhone(WearPaths.REQUEST_DECK, deckId.toString().toByteArray())
  }
}

internal fun MainActivity.requestDeckFromPhone(deckId: Long) =
  requestFromPhone(
    Download(deckId, newCards = false),
    WearPaths.REQUEST_DECK,
    deckId.toString(),
    "Syncing deck from phone...",
  )

/**
 * Ask the phone for a deck, with the sync arc showing until its batch lands. The arc stops and a
 * dialog says so when the request can't be sent or the phone never answers.
 */
private fun MainActivity.requestFromPhone(
  request: Download,
  path: String,
  payload: String,
  sentToast: String,
) {
  download = request
  scope.launch {
    val failure = sendToPhone(path, payload.toByteArray())
    if (failure == null) {
      toast(sentToast)
      delay(DOWNLOAD_TIMEOUT_MS)
    }
    if (download === request) {
      download = null
      phoneFailure = failure ?: "Phone didn't respond"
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
  scope.launch {
    deckIds.forEach { id -> sendToPhone(WearPaths.REQUEST_DECK, id.toString().toByteArray()) }
  }
  toast(if (deckIds.size == 1) "Refreshing 1 deck..." else "Refreshing ${deckIds.size} decks...")
}

/** Ask the phone for [count] new cards of [deckId] to study ahead; auto-loads when it arrives. */
internal fun MainActivity.requestNewCardsFromPhone(deckId: Long, count: Int) =
  requestFromPhone(
    Download(deckId, newCards = true),
    WearPaths.REQUEST_NEW,
    "$deckId:$count",
    "Fetching $count new cards...",
  )

/** The one Sync action: hands over buffered reviews and asks for the current deck list. */
internal fun MainActivity.syncWithPhone() {
  AnswerUploadWorker.scheduleNow(this)
  refreshPhoneCompanion()
  scope.launch {
    val failure = sendToPhone(WearPaths.REQUEST_DECKS)
    if (failure == null) toast("Syncing with your phone...") else phoneFailure = failure
  }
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
