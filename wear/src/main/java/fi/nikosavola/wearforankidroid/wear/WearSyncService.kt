package fi.nikosavola.wearforankidroid.wear

import android.content.Intent
import android.util.Log
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import uniffi.wearos_core.deserializeDecks
import uniffi.wearos_core.deserializeDueBatch
import uniffi.wearos_core.poolCardIds
import uniffi.wearos_core.poolForgetDecks
import uniffi.wearos_core.poolStoreBatch
import uniffi.wearos_core.recordUnplacedAnswers
import uniffi.wearos_core.removeBufferedAnswers

class WearSyncService : WearableListenerService() {
  companion object {
    private const val TAG = "WatchWearSyncService"
    private const val PATH_DUE_BATCH = "/due_batch"
    private const val KEY_BATCH_ASSET = "batch_asset"
    private const val PATH_CLEAR_ANSWERS = "/clear_answers"
    private const val PATH_UNPLACED_ANSWERS = "/unplaced_answers"
    private const val PATH_DECKS = "/decks"
    private const val PATH_CARD_IMAGE = "/card_image/"
    private const val KEY_DECKS_PROTO_BYTES = "decks_proto_bytes"

    const val ACTION_BATCH_UPDATED = "fi.nikosavola.wearforankidroid.ACTION_BATCH_UPDATED"
    const val ACTION_ANSWERS_CLEARED = "fi.nikosavola.wearforankidroid.ACTION_ANSWERS_CLEARED"
    const val ACTION_DECKS_UPDATED = "fi.nikosavola.wearforankidroid.ACTION_DECKS_UPDATED"
    const val EXTRA_DECK_ID = "deck_id"
  }

  override fun onDataChanged(dataEvents: DataEventBuffer) {
    Log.d(TAG, "onDataChanged received on watch: ${dataEvents.count} events.")

    for (event in dataEvents) {
      when (event.type) {
        DataEvent.TYPE_CHANGED -> onItemChanged(event.dataItem)
        DataEvent.TYPE_DELETED -> onItemDeleted(event.dataItem.uri.path)
      }
    }
  }

  private fun onItemChanged(item: DataItem) {
    val path = item.uri.path ?: return
    Log.d(TAG, "Data changed on path: $path")
    if (serverDecks.isActive) return
    when {
      path.startsWith(PATH_DUE_BATCH) -> onDueBatch(item)
      path == PATH_DECKS -> onDecks(item)
      path.startsWith(PATH_CARD_IMAGE) -> onCardImage(item, path)
    }
  }

  private fun onDueBatch(item: DataItem) {
    val asset = DataMapItem.fromDataItem(item).dataMap.getAsset(KEY_BATCH_ASSET) ?: return
    // Run synchronously (this callback is already on a background thread) so the service survives
    // long enough to finish the read and cache. A service scope let onDestroy cancel it mid-flight
    // and drop the batch. The phone /answers handler follows the same rule.
    runBlocking { readAssetBytes(asset)?.let { saveBatchCache(it) } }
  }

  private fun onDecks(item: DataItem) {
    val bytes = DataMapItem.fromDataItem(item).dataMap.getByteArray(KEY_DECKS_PROTO_BYTES)
    bytes?.let(::saveDecks)
  }

  private fun onCardImage(item: DataItem, path: String) {
    val (cardId, side) = cardImageTarget(path) ?: return
    val asset = DataMapItem.fromDataItem(item).dataMap.getAsset("image_asset") ?: return
    Log.d(TAG, "Received image asset for card $cardId ($side) on path: $path")
    runBlocking { CardImageCache.saveImage(this@WearSyncService, cardId, side, asset) }
  }

  // The phone withdraws a side's image once it stops needing rich rendering. Dropping the cached
  // PNG makes the card fall back to the native text path instead of showing a stale bitmap.
  private fun onItemDeleted(path: String?) {
    val (cardId, side) = cardImageTarget(path) ?: return
    Log.d(TAG, "Card image withdrawn by the phone: $path")
    CardImageCache.deleteImage(this, cardId, side)
  }

  /** Parses a "/card_image/<cardId>/<side>" path; null for any other path or a malformed one. */
  private fun cardImageTarget(path: String?): Pair<Long, String>? {
    if (path == null || !path.startsWith(PATH_CARD_IMAGE)) {
      return null
    }
    val parts = path.split("/")
    val cardId = parts.getOrNull(2)?.toLongOrNull() ?: return null
    val side = parts.getOrNull(3) ?: return null
    return cardId to side
  }

  override fun onMessageReceived(messageEvent: MessageEvent) {
    Log.d(TAG, "onMessageReceived on watch: ${messageEvent.path}")
    val ids = String(messageEvent.data).split(",").filter { it.isNotEmpty() }
    if (ids.isEmpty()) return
    try {
      when (messageEvent.path) {
        PATH_CLEAR_ANSWERS -> {
          removeBufferedAnswers(ids)
          Log.i(TAG, "The phone applied ${ids.size} answers.")
        }
        // Count one failed placement against exactly these ids. The phone reports only answers it
        // examined and could not place, so a watch pushing while the phone is away does not count
        // against the orphan cap.
        PATH_UNPLACED_ANSWERS -> {
          val discarded = recordUnplacedAnswers(ids)
          Log.w(TAG, "The phone couldn't place ${ids.size} answers, dropped $discarded for good.")
        }
        else -> {
          return
        }
      }
      sendBroadcast(Intent(ACTION_ANSWERS_CLEARED).setPackage(packageName))
    } catch (e: Exception) {
      Log.e(TAG, "Failed to update the answers waiting for the phone: ${e.message}", e)
    }
  }

  /** Pull an Asset's bytes over the data-layer side channel. Returns null on failure. */
  private suspend fun readAssetBytes(asset: Asset): ByteArray? {
    return try {
      val fd = Wearable.getDataClient(this).getFdForAsset(asset).await()
      fd.inputStream.use { it.readBytes() }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to read batch asset: ${e.message}", e)
      null
    }
  }

  private suspend fun saveBatchCache(bytes: ByteArray) {
    try {
      Log.d(TAG, "Validating received batch bytes via Rust FFI...")
      val batch = deserializeDueBatch(bytes)
      Log.i(
        TAG,
        "Successfully validated batch: '${batch.deckName}' with ${batch.cards.size} cards.",
      )

      poolStoreBatch(batch)
      Log.i(TAG, "Stored deck ${batch.deckId} ('${batch.deckName}') into the pool.")

      // Drop cached bitmaps for cards that left the pool. The phone does not re-send unchanged
      // images, so pull back the image of any still-pooled card that was pruned or lost. Runs after
      // storing so the new cards count as valid.
      val ids = poolCardIds().toSet()
      CardImageCache.pruneImages(this, ids)
      CardImageCache.restoreMissingImages(this, ids)

      val intent =
        Intent(ACTION_BATCH_UPDATED).apply {
          setPackage(packageName)
          putExtra(EXTRA_DECK_ID, batch.deckId)
        }
      sendBroadcast(intent)
      Log.d(TAG, "Broadcast sent: ACTION_BATCH_UPDATED for deck ${batch.deckId}")
      WearSurfaceUpdater.refresh(this)
    } catch (e: Exception) {
      Log.e(TAG, "Failed to cache received batch: ${e.message}", e)
    }
  }

  private fun saveDecks(bytes: ByteArray) {
    try {
      val decks = deserializeDecks(bytes)
      if (!writeDecksCache(filesDir, bytes)) {
        // Rename failed; the previous cache (still valid) was deliberately left in place.
        return
      }
      Log.i(TAG, "Saved decks list cache locally (${decks.size} decks).")

      pruneOrphanDecks(decks.map { it.id }.toSet())
      broadcastDecksUpdated()
    } catch (e: Exception) {
      Log.e(TAG, "Failed to save decks list: ${e.message}", e)
    }
  }

  /** Drop pooled decks, and their card images, that are not in [validIds]. */
  private fun pruneOrphanDecks(validIds: Set<Long>) {
    poolForgetDecks(validIds.toList())
    val ids = poolCardIds().toSet()
    CardImageCache.pruneImages(this, ids)
    runBlocking { CardImageCache.restoreMissingImages(this@WearSyncService, ids) }
  }

  private fun broadcastDecksUpdated() {
    val intent = Intent(ACTION_DECKS_UPDATED).apply { setPackage(packageName) }
    sendBroadcast(intent)
    Log.d(TAG, "Broadcast sent: ACTION_DECKS_UPDATED")
    // Pruning can change the total due count summed across cached decks.
    runBlocking { WearSurfaceUpdater.refresh(this@WearSyncService) }
  }
}
