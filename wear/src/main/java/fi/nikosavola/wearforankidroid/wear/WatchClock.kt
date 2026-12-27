package fi.nikosavola.wearforankidroid.wear

import java.util.TimeZone
import uniffi.wearos_core.PoolDeckSummary
import uniffi.wearos_core.poolDeckSummaries

/**
 * Local UTC offset in seconds at [nowMs], which the core needs to place the 4am Anki day rollover.
 */
internal fun utcOffsetSecs(nowMs: Long): Int = TimeZone.getDefault().getOffset(nowMs) / 1000

/** Epoch seconds at the device's local midnight today (for the Rust "reviews today" count). */
internal fun localMidnightSecs(): Long =
  java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond()

/** The pool's per-deck summaries at the device's current time; the clock plumbing lives here. */
internal fun poolSummariesNow(): List<PoolDeckSummary> {
  val nowMs = System.currentTimeMillis()
  return poolDeckSummaries(nowMs, utcOffsetSecs(nowMs))
}
