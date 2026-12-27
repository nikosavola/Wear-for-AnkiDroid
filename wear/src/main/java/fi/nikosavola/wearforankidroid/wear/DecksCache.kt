package fi.nikosavola.wearforankidroid.wear

import android.util.Log
import java.io.File
import uniffi.wearos_core.deserializeDecks

private const val DECKS_CACHE = "decks_cache.pb"

/** The decks the phone last listed, as (id, full name). Blocking. */
internal fun loadKnownDecks(filesDir: File): List<Pair<Long, String>> {
  val cache = File(filesDir, DECKS_CACHE)
  if (!cache.exists()) return emptyList()
  return try {
    deserializeDecks(cache.readBytes()).map { it.id to it.fullName }
  } catch (e: Exception) {
    Log.e("DecksCache", "Failed to load decks list: ${e.message}", e)
    emptyList()
  }
}

/**
 * Stores the serialized deck list. Returns false when that failed and the previous list is still in
 * place. The caller must then not prune or broadcast, because the new list was not persisted.
 */
internal fun writeDecksCache(filesDir: File, bytes: ByteArray): Boolean {
  val partial = File(filesDir, "$DECKS_CACHE.tmp")
  partial.writeBytes(bytes)
  if (partial.renameTo(File(filesDir, DECKS_CACHE))) return true
  partial.delete()
  return false
}
