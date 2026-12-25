package fi.nikosavola.wearforankidroid.phone

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.TimeZone
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.initDatabase
import uniffi.wearos_core.poolStoreBatch
import uniffi.wearos_core.poolTodayBatch
import uniffi.wearos_core.serializeDueBatch

/**
 * Fetches each top-level deck's pool from the installed collection and compares AnkiDroid's own
 * interval labels with the ones the watch works out for the same cards. It only reads, so unlike
 * [AnkiDroidProviderLiveTest] it is safe against a real collection, which is where FSRS decks with
 * real weights and odd card states live. Fetching a deck's schedule makes AnkiDroid select it
 * briefly and then reselect the previous deck.
 *
 * `adb shell am instrument -w -e class
 * fi.nikosavola.wearforankidroid.phone.RealDeckPreviewAuditTest \
 * fi.nikosavola.wearforankidroid.test/androidx.test.runner.AndroidJUnitRunner`
 *
 * With `-e save true` the pools are also written to the app's `files/pools/<deck id>.batch`, which
 * the core's oracle test can replay.
 */
@RunWith(AndroidJUnit4::class)
class RealDeckPreviewAuditTest {
  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val bridge = AnkiDroidBridge(context)

  @Test
  fun labelsAgreeWithAnkiDroidForEveryQueuedCard() {
    assumeTrue("AnkiDroid not installed/reachable", bridge.isAnkiDroidAvailable())
    val database = context.getDatabasePath("preview-audit.db").apply { parentFile?.mkdirs() }
    database.delete()
    initDatabase(database.path)
    var compared = 0
    val mismatches = mutableListOf<String>()

    for ((deckId, name) in bridge.fetchDeckList().orEmpty().filter { !it.second.contains("::") }) {
      val batch = checkNotNull(bridge.fetchDuePool(deckId = deckId, todayLimit = POOL_TODAY_LIMIT))
      if (InstrumentationRegistry.getArguments().getString("save") == "true") save(batch)
      val shown = labelsOnTheWatch(batch)
      val ours = labelsOnTheWatch(batch.withoutLabels())
      for (card in batch.cards.filter { it.nextReviewTimes.isNotEmpty() }) {
        compared++
        // Only the digits: the units are in AnkiDroid's language.
        if (shown[card.id]?.map(::digits) != ours[card.id]?.map(::digits)) {
          mismatches +=
            "deck '$name' card ${card.id}: AnkiDroid ${card.nextReviewTimes}, ours " +
              "${ours[card.id]}, balancer ${batch.dueCounts.isNotEmpty()}, ${card.state}"
        }
      }
    }

    mismatches.forEach { Log.w(TAG, it) }
    Log.i(TAG, "compared $compared cards: ${mismatches.size} with other labels")
    assertTrue(
      "${mismatches.size} of $compared cards disagree; first: ${mismatches.firstOrNull()}",
      mismatches.isEmpty(),
    )
  }

  /** The interval labels per card once the watch has stored the batch. */
  private fun labelsOnTheWatch(batch: WearosDueBatch): Map<Long, List<String>> {
    poolStoreBatch(batch)
    val offset = TimeZone.getDefault().getOffset(batch.fetchedAtMs) / 1000
    val today = poolTodayBatch(batch.deckId, batch.fetchedAtMs, offset)
    return today.cards.associate { it.id to it.nextReviewTimes }
  }

  private fun WearosDueBatch.withoutLabels() =
    copy(cards = cards.map { it.copy(nextReviewTimes = emptyList()) })

  private fun digits(label: String) = label.filter { it.isDigit() }

  private fun save(batch: WearosDueBatch) {
    val folder = File(context.filesDir, "pools").apply { mkdirs() }
    File(folder, "${batch.deckId}.batch").writeBytes(serializeDueBatch(batch))
  }

  @Test
  fun poolFetchCoversEveryTopLevelDeckWithoutDuplicates() {
    assumeTrue("AnkiDroid not installed/reachable", bridge.isAnkiDroidAvailable())
    val today = bridge.todayDayIndex()
    val problems = mutableListOf<String>()

    for ((deckId, name) in bridge.fetchDeckList().orEmpty().filter { !it.second.contains("::") }) {
      val started = System.currentTimeMillis()
      val batch = checkNotNull(bridge.fetchDuePool(deckId = deckId, todayLimit = POOL_TODAY_LIMIT))
      val tookMs = System.currentTimeMillis() - started
      val pool = batch.cards
      val dupes = pool.groupingBy { it.id }.eachCount().filter { it.value > 1 }.keys
      if (dupes.isNotEmpty()) problems += "deck '$name' ships duplicate cards $dupes"
      pool
        .filter { it.state?.queue == 1 && it.nextReviewTimes.isEmpty() && it.dueAtSecs == null }
        .forEach { problems += "deck '$name' learning card ${it.id} has no due time" }
      val byDay = pool.mapNotNull { it.dueDay }.groupingBy { it - today }.eachCount().toSortedMap()
      Log.i(
        TAG,
        "pool '$name' in ${tookMs}ms: ${pool.size} cards, queued ${pool.count { it.queuedDay == today }}" +
          " (day complete: ${batch.queueDay == today}), new/day ${batch.scheduleConfig?.newPerDay}, " +
          "today ${pool.count { it.nextReviewTimes.isNotEmpty() }}, " +
          "learning ${pool.count { it.dueAtSecs != null }}, new " +
          "${pool.count { it.state?.queue == 0 && it.nextReviewTimes.isEmpty() }}, by day $byDay",
      )
    }

    problems.forEach { Log.w(TAG, it) }
    assertTrue(
      "${problems.size} pool problems; first: ${problems.firstOrNull()}",
      problems.isEmpty(),
    )
  }

  private companion object {
    const val TAG = "PreviewAudit"
    // What DeckSync asks for, so the pool is the one the watch would get.
    const val POOL_TODAY_LIMIT = 20
  }
}
