package fi.nikosavola.wearforankidroid.wear

import android.content.Context
import android.util.Log
import fi.nikosavola.wearforankidroid.wear.server.ServerCountsWorker
import uniffi.wearos_core.PoolDeckSummary
import uniffi.wearos_core.averageAnswerTimeMs
import uniffi.wearos_core.formatQueueEta

/** A deck with cards due, by its short name. */
internal data class DueDeck(val id: Long, val name: String, val dueNow: Int)

/** What the tile, the complication and the widget say about the decks on the watch. */
internal data class DueSnapshot(
  val hasDecks: Boolean,
  val dueNow: Int,
  val learningLater: Int,
  /** Earliest learning card due later today, epoch ms, if any. */
  val nextLearningDueMs: Long?,
  /** Decks with cards due now, most due first. */
  val topDecks: List<DueDeck>,
  /** Whether the decks come from a sync server and not from the phone. */
  val usesServer: Boolean = false,
) {
  companion object {
    val NoDecks = DueSnapshot(false, 0, 0, null, emptyList())
  }
}

internal const val WIDGET_MAX_DECKS = 3

/** What is due now. Blocks. */
internal fun Context.dueSnapshotNow(): DueSnapshot =
  try {
      ServerCountsWorker.catchUp(this)
      dueSnapshot(deckSummariesNow())
    } catch (e: Exception) {
      Log.w("DueSnapshot", "Couldn't read what is due: ${e.message}")
      DueSnapshot.NoDecks
    }
    .copy(usesServer = serverDecks.isActive)

/** How long [count] cards take at the user's usual pace. Blocks. */
internal fun queueEta(count: Int): String =
  formatQueueEta(count, runCatching { averageAnswerTimeMs() }.getOrNull())

/** The decks with cards due. The tile, the widget and the finished screen suggest the first one. */
internal fun List<PoolDeckSummary>.mostDueFirst(): List<PoolDeckSummary> = filter {
  it.dueNow > 0
}
  .sortedWith(compareByDescending<PoolDeckSummary> { it.dueNow }.thenBy { it.name.lowercase() })

/** The decks without those below another one, whose cards the upper deck already has. */
internal fun List<PoolDeckSummary>.topmost(): List<PoolDeckSummary> = filter { deck ->
  none { deck.name.startsWith("${it.name}::") }
}

internal fun dueSnapshot(summaries: List<PoolDeckSummary>): DueSnapshot =
  DueSnapshot(
    hasDecks = summaries.isNotEmpty(),
    dueNow = summaries.topmost().sumOf { it.dueNow },
    learningLater = summaries.topmost().sumOf { it.learningLater },
    nextLearningDueMs = summaries.mapNotNull { it.nextLearningDueSecs }.minOrNull()?.times(1000),
    topDecks =
      summaries.mostDueFirst().take(WIDGET_MAX_DECKS).map {
        DueDeck(it.deckId, deckLeafName(it.name), it.dueNow)
      },
  )

// "Japanese::Core 2k" is too long for a widget row; the leaf is what people recognise.
internal fun deckLeafName(name: String): String = name.substringAfterLast("::").ifBlank { name }

internal fun dueLabel(count: Int): String = if (count == 1) "card due" else "cards due"

/** Headline for the no-cards-due state. */
internal fun emptyTitle(snapshot: DueSnapshot): String =
  if (snapshot.hasDecks) "All caught up" else "No decks yet"

/** Secondary line: learning cards still to come today, or a nudge to sync an empty watch. */
internal fun laterLine(snapshot: DueSnapshot, formatTime: (Long) -> String): String? =
  if (snapshot.hasDecks) {
    moreLater(snapshot.learningLater, snapshot.nextLearningDueMs, formatTime)
  } else {
    if (snapshot.usesServer) "Open to sync" else "Sync from phone"
  }

/** Absolute, because neither the widget nor the finished screen keeps a countdown current. */
internal fun moreLater(count: Int, nextDueMs: Long?, formatTime: (Long) -> String): String? =
  when {
    count <= 0 -> null
    nextDueMs == null -> "$count more later today"
    else -> "$count more at ${formatTime(nextDueMs)}"
  }
