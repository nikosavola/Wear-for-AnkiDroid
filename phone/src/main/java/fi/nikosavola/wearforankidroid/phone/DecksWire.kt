package fi.nikosavola.wearforankidroid.phone

import uniffi.wearos_core.DeckInfo
import uniffi.wearos_core.serializeDecks

/**
 * DataMap key for the protobuf-encoded `/decks` payload. The legacy "id:name" text key
 * (`decks_bytes`) is not sent too: both together would roughly double the DataMap and risk
 * DATA_ITEM_TOO_LARGE (see the batch Asset comment in WearSyncService). A watch that has not been
 * updated keeps its last cached deck list. Only the watch's read side still accepts the legacy key.
 */
internal const val KEY_DECKS_PROTO_BYTES = "decks_proto_bytes"

/** Encode the filtered deck list into the shared protobuf wire format for `/decks`. */
internal fun encodeDecksProto(filteredDecks: List<Pair<DeckId, String>>): ByteArray =
  serializeDecks(filteredDecks.map { (id, name) -> DeckInfo(id.value, name) })
