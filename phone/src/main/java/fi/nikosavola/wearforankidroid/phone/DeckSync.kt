package fi.nikosavola.wearforankidroid.phone

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import uniffi.wearos_core.DeckInfo
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.serializeDecks
import uniffi.wearos_core.serializeDueBatch

internal fun count(number: Int, noun: String) = "$number $noun" + if (number == 1) "" else "s"

/** Outcome of a deck sync run, used to build the final progress/notification summary. */
data class SyncSummary(val decksPushed: Int, val cardsPushed: Int, val decksRemaining: Int) {
  /** [isWaiting] when no watch was in reach, so Play services holds the decks back for it. */
  fun message(isWaiting: Boolean = false): String {
    val sent = "${count(decksPushed, "deck")}, ${count(cardsPushed, "card")}."
    return when {
      isWaiting -> "Ready for the watch: $sent It gets them once it's in reach."
      decksRemaining > 0 -> "Done: $sent The watch gets the other decks when you open them."
      else -> "Done: $sent"
    }
  }
}

/**
 * The shared "push due decks to the watch" routine, used by both the user-initiated [SyncService]
 * (foreground, with a progress notification) and the background [AutoSyncWorker] (WorkManager),
 * plus the wire-push helpers the watch's on-demand requests go through.
 *
 * It reads the deck selection + settings, pushes the filtered deck list and each non-empty due
 * batch to the watch as a zstd-compressed Asset (compression lives in the Rust
 * `serializeDueBatch`), renders rich card bitmaps, and reports intermediate steps through
 * [onProgress] (text, percent 0..100).
 *
 * Returns `null` (a no-op) when AnkiDroid can't list its decks.
 */
object DeckSync {
  private const val TAG = "DeckSync"
  private const val PATH_DECKS = "/decks"

  private const val PATH_DUE_BATCH = "/due_batch"

  private const val KEY_BATCH_ASSET = "batch_asset"
  private const val KEY_DECKS_PROTO_BYTES = "decks_proto_bytes"

  /** Epoch-millis of the last completed sync (foreground or background); 0 if never. */
  const val KEY_LAST_SYNC_MS = "last_sync_ms"

  private const val DECK_PREFS = "deck_sync_prefs"
  private const val MAX_SCAN_DECKS = 60
  private const val CARDS_PER_DECK = 20

  /**
   * Whether the user keeps [deckId] synced to the watch (the deck list's checkbox; on by default).
   */
  fun isDeckSynced(context: Context, deckId: DeckId): Boolean =
    deckPrefs(context).getBoolean(deckKey(deckId), true)

  fun setDeckSynced(context: Context, deckId: DeckId, synced: Boolean) {
    deckPrefs(context).edit().putBoolean(deckKey(deckId), synced).apply()
  }

  // Key is the raw long ("deck_<id>"), matching DeckId.value, not the wrapper toString.
  fun deckKey(deckId: DeckId): String = "deck_${deckId.value}"

  internal fun deckPrefs(context: Context) =
    context.getSharedPreferences(DECK_PREFS, Context.MODE_PRIVATE)

  /**
   * Send [batch] to the watch, then the pictures of the cards that need one.
   *
   * Each deck has a path of its own, because the Data Layer only delivers the latest state of a
   * path. The batch is an Asset and not a DataMap byte array, which counts against the 100 KB limit
   * of a DataItem that dense decks overflow. Pictures are the expensive part over Bluetooth, so
   * only those of the next days go along, not of the whole week.
   */
  internal suspend fun pushDeck(
    context: Context,
    batch: WearosDueBatch,
    bridge: AnkiDroidBridge,
    renderer: CardBitmapRenderer,
  ) {
    val bytes = serializeDueBatch(AnkiDroidBridge.stripBase64Batch(batch))
    val request =
      PutDataMapRequest.create("$PATH_DUE_BATCH/${batch.deckId}").apply {
        dataMap.putAsset(KEY_BATCH_ASSET, Asset.createFromBytes(bytes))
        // Vary the item so an identical re-request still propagates to the watch.
        dataMap.putLong("synced_at", System.currentTimeMillis())
        setUrgent()
      }
    Wearable.getDataClient(context).putDataItem(request.asPutDataRequest()).await()
    renderer.syncBitmapsForBatch(
      bitmapHorizonBatch(batch, bridge.todayDayIndex()),
      bridge::noteTypeCss,
    )
  }

  /** Send the decks the watch may show. */
  internal suspend fun pushDecksList(context: Context, decks: List<Pair<DeckId, String>>) {
    val bytes = serializeDecks(decks.map { (id, name) -> DeckInfo(id.value, name) })
    val request =
      PutDataMapRequest.create(PATH_DECKS).apply {
        dataMap.putByteArray(KEY_DECKS_PROTO_BYTES, bytes)
        // A watch that asks again has lost the list, which arrives only when the item changes.
        dataMap.putLong("synced_at", System.currentTimeMillis())
        setUrgent()
      }
    Wearable.getDataClient(context).putDataItem(request.asPutDataRequest()).await()
  }

  // A sync-now request and the periodic auto-sync can start together (both fire after an app
  // update); run one after the other so each deck is fetched and rendered once at a time.
  private val running = Mutex()

  suspend fun run(context: Context, onProgress: (String, Int) -> Unit = { _, _ -> }): SyncSummary? =
    running.withLock {
      runExclusive(context, onProgress)
    }

  private suspend fun runExclusive(
    context: Context,
    onProgress: (String, Int) -> Unit,
  ): SyncSummary? {
    val bridge = AnkiDroidBridge(context)
    val renderer = CardBitmapRenderer(context)

    onProgress("Syncing deck list…", 5)

    val decks = bridge.fetchDeckList() ?: return null
    val prePushCap = PhoneSettings.load(context).prePushCap
    val filteredDecks = decks.filter { isDeckSynced(context, it.first) }
    pushDecksList(context, filteredDecks)

    onProgress("Fetching due cards…", 15)

    var pushed = 0
    var totalCards = 0
    var scanned = 0
    for ((deckId, deckName) in filteredDecks) {
      if (pushed >= prePushCap || scanned >= MAX_SCAN_DECKS) break
      scanned++
      val batch =
        bridge.fetchDuePool(
          deckId = deckId,
          todayLimit = CARDS_PER_DECK,
        )
      if (batch == null || batch.cards.isEmpty()) continue

      pushDeck(context, batch, bridge, renderer)
      pushed++
      totalCards += batch.cards.size
      onProgress(
        "Copying $deckName… (${count(pushed, "deck")}, ${count(totalCards, "card")})",
        SyncService.syncProgressPercent(pushed, prePushCap),
      )
      Log.d(TAG, "Pushed deck $deckId ('${redact(deckName)}') with ${batch.cards.size} cards.")
    }

    context
      .getSharedPreferences(PhoneSettings.PREFS, Context.MODE_PRIVATE)
      .edit()
      .putLong(KEY_LAST_SYNC_MS, System.currentTimeMillis())
      .apply()
    val summary = SyncSummary(pushed, totalCards, filteredDecks.size - scanned)
    Log.i(TAG, "Sync complete: ${summary.message()}")
    return summary
  }
}
