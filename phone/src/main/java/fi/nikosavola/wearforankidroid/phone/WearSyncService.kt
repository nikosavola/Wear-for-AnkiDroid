package fi.nikosavola.wearforankidroid.phone

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.deserializeAnswers

class WearSyncService : WearableListenerService() {
  companion object {
    private const val TAG = "PhoneWearSyncService"
    private const val PATH_ANSWERS = "/answers"
    private const val KEY_ANSWERS_BYTES = "answers_bytes"
    private const val PATH_CLEAR_ANSWERS = "/clear_answers"
    private const val PATH_UNPLACED_ANSWERS = "/unplaced_answers"
    private const val PATH_REQUEST_DECK = "/request_deck"
    private const val PATH_REQUEST_DECKS = "/request_decks"
    private const val PATH_REQUEST_NEW = "/request_new"
    private const val TODAY_LIMIT = 20
    private const val DEFAULT_NEW_CARDS = 10
  }

  private lateinit var bridge: AnkiDroidBridge
  private lateinit var renderer: CardBitmapRenderer

  override fun onCreate() {
    super.onCreate()
    bridge = AnkiDroidBridge(applicationContext)
    renderer = CardBitmapRenderer(applicationContext)
    Log.d(TAG, "WearSyncService created on Phone Companion.")
  }

  override fun onDataChanged(dataEvents: DataEventBuffer) {
    Log.d(TAG, "onDataChanged received ${dataEvents.count} events.")

    for (event in dataEvents) {
      if (event.type == DataEvent.TYPE_CHANGED) {
        val uri = event.dataItem.uri
        val path = uri.path
        Log.d(TAG, "Data layer item changed: $path")

        if (path == PATH_ANSWERS) {
          val dataMapItem = DataMapItem.fromDataItem(event.dataItem)
          val bytes = dataMapItem.dataMap.getByteArray(KEY_ANSWERS_BYTES)

          if (bytes != null) {
            // Run synchronously (this callback is already on a background thread) so the service
            // stays alive through the whole write-back + clear_answers handshake. Launching on the
            // service scope let onDestroy cancel it mid-flight ("Job was cancelled") before the
            // clear was sent, so the watch never cleared its buffer and re-sent the same answers -
            // the phone then applied them twice.
            runBlocking {
              processAnswers(bytes)
              // Delete the processed item. Otherwise the Data Layer keeps it and redelivers it to a
              // reinstalled listener whose dedupe store (SharedPreferences) was wiped, so stale
              // answers would replay and re-apply. The watch keeps its own buffered copy until
              // clear_answers, so nothing is lost if write-back deferred them.
              try {
                Wearable.getDataClient(this@WearSyncService).deleteDataItems(uri).await()
              } catch (e: Exception) {
                Log.w(TAG, "Failed to delete processed /answers item: ${e.message}")
              }
            }
          }
        }
      }
    }
  }

  override fun onMessageReceived(messageEvent: MessageEvent) {
    Log.d(TAG, "onMessageReceived on phone: ${messageEvent.path}")

    // Run each handler synchronously: this callback is already on a background thread, and blocking
    // here keeps the service alive through the whole fetch + batch send + bitmap render. Launching
    // on a service-scoped job let onDestroy cancel it mid-flight ("Job was cancelled") right after
    // the fast batch send but before syncBitmapsForBatch finished, so card images never reached the
    // watch. Mirrors the /answers handshake fix in onDataChanged.
    when (messageEvent.path) {
      PATH_REQUEST_DECK -> runBlocking { handleRequestDeck(String(messageEvent.data)) }
      PATH_REQUEST_DECKS -> runBlocking { handleRequestDecks() }
      PATH_REQUEST_NEW -> runBlocking { handleRequestNew(String(messageEvent.data)) }
    }
  }

  /** A deck's cards for the next days. The payload is the deck id. */
  private suspend fun handleRequestDeck(payload: String) =
    sendDeck(payload) { bridge.fetchDuePool(it, todayLimit = TODAY_LIMIT) }

  /** A deck with more new cards than its daily limit allows. The payload is "deckId:count". */
  private suspend fun handleRequestNew(payload: String) {
    val count = payload.substringAfter(':', "").toIntOrNull() ?: DEFAULT_NEW_CARDS
    sendDeck(payload.substringBefore(':')) { bridge.fetchNewCards(it, limit = count) }
  }

  private suspend fun sendDeck(id: String, fetch: (DeckId) -> WearosDueBatch?) {
    val deckId = id.toLongOrNull()
    if (deckId == null) {
      Log.e(TAG, "The watch asked for a deck without an id")
      return
    }
    try {
      val batch = fetch(DeckId(deckId)) ?: return
      DeckSync.pushDeck(this, batch, bridge, renderer)
      Log.i(TAG, "Sent deck $deckId with ${batch.cards.size} cards to the watch.")
    } catch (e: Exception) {
      Log.e(TAG, "Failed to send deck $deckId: ${e.message}", e)
    }
  }

  /** The filtered deck list, for the watch's picker. */
  private suspend fun handleRequestDecks() {
    Log.i(TAG, "Smartwatch requested fresh decks list refresh.")
    try {
      val listed = bridge.fetchDeckList() ?: return
      val decks = listed.filter { DeckSync.isDeckSynced(this, it.first) }
      DeckSync.pushDecksList(this, decks)
      Log.i(TAG, "Successfully synced filtered decks list back to watch background!")
    } catch (e: Exception) {
      Log.e(TAG, "Failed to refresh and sync decks list to watch: ${e.message}")
    }
  }

  private suspend fun processAnswers(bytes: ByteArray) {
    try {
      Log.d(TAG, "Deserializing watch answers via Rust core...")
      val answers = deserializeAnswers(bytes)
      Log.i(TAG, "Received ${answers.size} answers from Wear OS watch.")

      // Read-only mode skips write-back (PhoneSettings owns the key).
      val readOnly =
        getSharedPreferences(PhoneSettings.PREFS, Context.MODE_PRIVATE)
          .getBoolean(PhoneSettings.KEY_READ_ONLY, false)
      val outcome = bridge.writeAnswersBack(answers, readOnly)

      if (outcome.settled.isNotEmpty()) {
        sendToConnectedNodes(PATH_CLEAR_ANSWERS, outcome.settled.joinToString(","))
      }
      if (outcome.unplaced.isNotEmpty()) {
        // Report the ids the phone examined but could not place, so the watch counts only these
        // against the orphan cap, not every push.
        sendToConnectedNodes(PATH_UNPLACED_ANSWERS, outcome.unplaced.joinToString(","))
      }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to process answers: ${e.message}", e)
    }
  }

  /** Send [payload] on [path] to every connected node, one failed node not stopping the rest. */
  private suspend fun sendToConnectedNodes(path: String, payload: String) {
    val nodeClient = Wearable.getNodeClient(this@WearSyncService)
    val messageClient = Wearable.getMessageClient(this@WearSyncService)

    val nodes = nodeClient.connectedNodes.await()
    Log.d(TAG, "Broadcasting $path to ${nodes.size} nodes.")
    for (node in nodes) {
      try {
        messageClient.sendMessage(node.id, path, payload.toByteArray()).await()
        Log.d(TAG, "Sent $path confirmation to node: ${redact(node.displayName)}")
      } catch (e: Exception) {
        Log.e(TAG, "Failed to send $path to node ${node.id}: ${e.message}")
      }
    }
  }
}
