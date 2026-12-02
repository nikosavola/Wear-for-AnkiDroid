package fi.nikosavola.wearforankidroid.phone

import android.content.Context
import fi.nikosavola.ankidroid.provider.AppliedAnswerStore

/**
 * SharedPreferences-backed [AppliedAnswerStore]: ids of answers already applied to the collection,
 * so a re-send after a missed clear_answers can never double-apply (e.g. a relearn card
 * re-presented in the same session). Persisted (re-sends span separate syncs / process restarts)
 * and capped to the most recent [MAX_APPLIED_IDS]. One instance per write-back pass.
 */
internal class PrefsAppliedAnswerStore(private val context: Context) : AppliedAnswerStore {
  private val ids: LinkedHashSet<String> by lazy {
    val raw = prefs().getString(KEY_APPLIED_IDS, "").orEmpty()
    LinkedHashSet(raw.split(",").filter { it.isNotEmpty() })
  }

  private fun prefs() = context.getSharedPreferences(DEDUPE_PREFS, Context.MODE_PRIVATE)

  override fun appliedIds(): Set<String> = ids

  override fun markApplied(id: String) {
    ids.add(id)
    val trimmed = if (ids.size > MAX_APPLIED_IDS) ids.toList().takeLast(MAX_APPLIED_IDS) else ids
    prefs()
      .edit()
      .putString(KEY_APPLIED_IDS, trimmed.joinToString(","))
      // commit() (not apply()): the id must be durably recorded before the next scheduler update.
      // An async apply() could lose the record if the service is killed between the update and the
      // flush, reopening the double-apply window this store exists to close.
      .commit()
  }

  private companion object {
    const val DEDUPE_PREFS = "writeback_applied"
    const val KEY_APPLIED_IDS = "applied_ids"
    const val MAX_APPLIED_IDS = 500
  }
}
